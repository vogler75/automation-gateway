package at.rocworks.gateway.core.service

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.logger.LoggerBase
import at.rocworks.gateway.logger.MqttLogger
import io.vertx.core.AbstractVerticle
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.mqtt.MqttServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger

/** Started as a process of its own. */
object GatewayProcess {
    @JvmStatic
    fun main(args: Array<String>) {
        System.setProperty("java.util.logging.manager", GatewayLogManager.CLASS_NAME)
        val vertx = Common.createVertx()
        if (args[0] == "closed") {
            repeat(3) { Vertx.vertx().also { GatewayShutdown(it).register() }.close().toCompletionStage().toCompletableFuture().get() }
            vertx.close()
            Logger.getLogger("test").info("closed")
        } else Common.initGateway(args, vertx, factory = Component::defaultFactory)
    }
}

class GatewayShutdownTest {
    private companion object {
        const val PROCESS_START_TIME = 60L // seconds, a busy computer needs much longer than usual
    }

    @TempDir
    lateinit var directory: File

    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val events = CopyOnWriteArrayList<String>()
    private val topic = Topic.parseTopic("opc/shutdown/node/i=1")
    private val closed = AtomicBoolean().also {
        vertx.deployVerticle(object : AbstractVerticle() {
            override fun stop() = it.set(true)
        }).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)
    }
    private var handler: ComponentHandler? = null

    private enum class Behaviour { Normal, NeverStarts, NeverStops }

    private inner class TestComponent(
        config: JsonObject, private val group: ComponentGroup, private val behaviour: Behaviour
    ) : Component(config) {
        override fun getComponentGroup() = group
        override fun getComponentId(): String = config.getString("Id")
        override fun getComponentConfig() = config

        override fun start(startPromise: Promise<Void>) {
            events.add("start $group")
            if (behaviour != Behaviour.NeverStarts) startPromise.complete()
        }

        override fun stop(stopPromise: Promise<Void>) {
            events.add("stop $group")
            if (behaviour != Behaviour.NeverStops) vertx.setTimer(50) {
                events.add("stopped $group")
                stopPromise.complete()
            }
        }
    }

    /** Needs some time for each value */
    private inner class TestLogger(config: JsonObject, private val connection: Future<Unit>, private val answers: Boolean) : LoggerBase(config) {
        val values = CopyOnWriteArrayList<Any?>()
        @Volatile var isWaiting = false

        override fun open() = connection
        override fun close(): Future<Unit> {
            val closed = Promise.promise<Unit>()
            vertx.setTimer(100) {
                events.add("closed")
                closed.complete()
            }
            return closed.future()
        }

        override fun isEnabled() = connection.succeeded()

        override fun writeExecutor() {
            val block = mutableListOf<Any?>()
            pollDatapointBlock { block.add(it.value.value) }
            if (block.isEmpty()) return
            if (!answers) {
                isWaiting = true
                while (!isStopping()) Thread.sleep(5)
                return
            }
            Thread.sleep(20)
            values.addAll(block)
            commitDatapointBlock()
        }
    }

    @AfterEach
    fun close() {
        handler?.let { it.getComponents().forEach { record -> it.deleteComponent(record.type, record.id) } } // shared by all handlers
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)
    }

    private fun waitFor(what: String, seconds: Long = 10, condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: $what" }
            Thread.sleep(5)
        }
    }

    private fun start(shutdown: GatewayShutdown? = null, queueType: String = "MEMORY", create: (Component.ComponentType, JsonObject) -> Component?) {
        fun list(type: String, logging: JsonObject = JsonObject()) =
            JsonObject().put(type, JsonArray().add(JsonObject().put("Id", "shutdown").mergeIn(logging)))
        val loggerConfig = JsonObject()
            .put("WriteParameters", JsonObject().put("BlockSize", 1).put("QueueType", queueType).put("DiskPath", directory.path))
            .put("Logging", JsonArray().add(JsonObject().put("Topic", topic.topicName)))
        // The configuration has another order than the shutdown
        val config = JsonObject()
            .put("Servers", list("Mqtt"))
            .put("Loggers", list("Mqtt", loggerConfig))
            .put("Drivers", list("Mqtt"))
        handler = ComponentHandler(vertx, config, shutdown, create)
    }

    private fun startComponents(driver: Behaviour = Behaviour.Normal, logger: Behaviour = Behaviour.Normal, server: Behaviour = Behaviour.Normal) {
        start { type, config ->
            when (type) {
                Component.ComponentType.MqttDriver -> TestComponent(config, Component.ComponentGroup.Driver, driver)
                Component.ComponentType.MqttLogger -> TestComponent(config, Component.ComponentGroup.Logger, logger)
                else -> TestComponent(config, Component.ComponentGroup.Server, server)
            }
        }
        val starting = listOf(driver, logger, server).count { it == Behaviour.NeverStarts }
        waitFor("start") { events.size == 3 && handler!!.getComponents().count { it.isDeploymentPending } == starting }
        events.clear()
    }

    private fun startLogger(connection: Future<Unit> = Future.succeededFuture(), answers: Boolean = true, queueType: String = "MEMORY"): TestLogger {
        val subscribed = AtomicBoolean()
        vertx.eventBus().consumer<JsonObject>("Opc/shutdown/Subscribe") { it.reply(JsonObject().put("Ok", true)); subscribed.set(true) }
        ServiceHandler(vertx, Logger.getAnonymousLogger()).registerService("Opc", "shutdown", "Opc/shutdown")
        var logger: TestLogger? = null
        start(queueType = queueType) { type, config -> if (type == Component.ComponentType.MqttLogger) TestLogger(config, connection, answers).also { logger = it } else null }
        waitFor("subscription") { subscribed.get() }
        return logger!!
    }

    private fun publish(count: Int) = repeat(count) { vertx.eventBus().publish(topic.topicName, DataPoint(topic, TopicValue(it))) }

    /** Returns the milliseconds it took. */
    private fun shutdown(driverTime: Long = 5000, loggerTime: Long = 5000, serverTime: Long = 5000, vertxTime: Long = 5000): Long {
        val shutdown = GatewayShutdown(vertx, driverTime, loggerTime, serverTime, vertxTime)
        shutdown.componentHandler = handler
        val start = System.nanoTime()
        shutdown.run()
        return (System.nanoTime() - start) / 1_000_000
    }

    @Test
    fun `drivers stop first, then the loggers and then the servers`() {
        startComponents()
        shutdown()
        assertEquals(
            listOf("stop Driver", "stopped Driver", "stop Logger", "stopped Logger", "stop Server", "stopped Server"),
            events
        )
        assertTrue(closed.get())
    }

    @Test
    fun `components that do not stop can not hold up the others or the end`() {
        startComponents(driver = Behaviour.NeverStops, logger = Behaviour.NeverStops, server = Behaviour.NeverStops)
        val time = shutdown(200, 200, 200, 200)
        assertEquals(listOf("stop Driver", "stop Logger", "stop Server"), events.take(3))
        assertTrue(time in 590..3000) { "$time ms" }
    }

    @Test
    fun `a driver that is still connecting is not waited for`() {
        startComponents(driver = Behaviour.NeverStarts)
        val time = shutdown()
        assertTrue(time < 3000) { "$time ms" }
        assertEquals(listOf("stop Logger", "stopped Logger", "stop Server", "stopped Server"), events.filter { !it.contains("Driver") })
        assertFalse(closed.get()) // would break the connection attempt
    }

    @Test
    fun `components that are not created yet are not started`() {
        val shutdown = GatewayShutdown(vertx)
        start(shutdown) { type, config ->
            if (type == Component.ComponentType.MqttServer) {
                waitFor("driver") { ComponentHandler.getAllComponents().any { it.deploymentId != null } }
                shutdown.run()
            }
            val group = if (type == Component.ComponentType.MqttDriver) Component.ComponentGroup.Driver else Component.ComponentGroup.Server
            TestComponent(config, group, Behaviour.Normal)
        }
        assertEquals(listOf("start Driver", "stop Driver", "stopped Driver"), events)
        assertTrue(closed.get())
    }

    @Test
    fun `no component is created after the shutdown`() {
        val shutdown = GatewayShutdown(vertx)
        shutdown.run()
        start(shutdown) { type, _ -> events.add("create $type"); null }
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun `nothing is started during the shutdown`() {
        startComponents()
        handler!!.stopComponents(Component.ComponentGroup.Driver)
        handler!!.deployComponent(Component.ComponentType.MqttDriver, "shutdown")
        waitFor("stop") { "stopped Driver" in events }
        Thread.sleep(100)
        assertFalse("start Driver" in events)
    }

    @Test
    fun `the values of a memory queue are written`() {
        val logger = startLogger()
        publish(30)
        shutdown()
        assertEquals((0 until 30).toList(), logger.values)
        assertEquals(listOf("closed"), events)
        assertEquals(0, logger.metrics.valuesLost.get())
    }

    @Test
    fun `the values of a memory queue are counted as lost without a connection`() {
        val logger = startLogger(connection = Future.failedFuture("not reachable"))
        logger.writerDrainTime = 200
        publish(30)
        val time = shutdown()
        assertTrue(time in 190..3000) { "$time ms" }
        assertEquals(30, logger.metrics.valuesLost.get())
    }

    @Test
    fun `a logger with a disk queue does not wait for its destination`() {
        val logger = startLogger(answers = false, queueType = "DISK")
        publish(30)
        waitFor("first value") { logger.isWaiting }
        val time = shutdown()
        assertTrue(time < 2000) { "$time ms" }
        assertEquals(0, logger.metrics.valuesLost.get())
    }

    @Test
    fun `a logger that is still connecting is not waited for`() {
        val logger = startLogger(connection = Promise.promise<Unit>().future())
        waitFor("connection attempt") { logger.isConnecting }
        val time = shutdown()
        assertTrue(time < 2000) { "$time ms" }
        assertEquals(listOf("closed"), events)
        assertFalse(closed.get()) // would break the connection attempt
    }

    @Test
    fun `a logger ends the connection to a broker that does not answer`() {
        ServerSocket(0).use { silent -> // accepts the connection, but never answers
            start { type, config ->
                if (type == Component.ComponentType.MqttLogger) MqttLogger(config.put("Host", "127.0.0.1").put("Port", silent.localPort)) else null
            }
            silent.soTimeout = 10_000
            silent.accept().use {
                val time = shutdown()
                assertTrue(time < 2000) { "$time ms" }
                // Whether Vert.x is closed depends on which is first, the end of the attempt or the end of the shutdown
                it.soTimeout = 5000
                it.getInputStream().readAllBytes() // fails if the connection stays open
            }
        }
    }

    /** Returns the process and the file with its output. */
    private fun startProcess(argument: String): Pair<Process, File> {
        val output = File(directory, "output.txt")
        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), GatewayProcess::class.java.name, argument)
            .directory(directory).redirectErrorStream(true).redirectOutput(output)
            .also { it.environment().keys.removeAll { key -> key.startsWith("GATEWAY_") } }
            .start()
        return Pair(process, output)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "There is no SIGTERM")
    fun `SIGTERM stops the process in order`() {
        val subscribed = AtomicBoolean()
        val broker = MqttServer.create(vertx).endpointHandler { endpoint ->
            endpoint.subscribeHandler {
                endpoint.subscribeAcknowledge(it.messageId(), it.topicSubscriptions().map { topic -> topic.qualityOfService() })
                subscribed.set(true)
            }.accept(false)
        }.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)
        val closed = Socket().also { it.bind(InetSocketAddress("127.0.0.1", 0)) } // refuses connections, and no one else gets the port
        File(directory, "config.yaml").writeText("""
            Servers:
              Mqtt:
                - {Id: server, Host: 127.0.0.1, Port: 0}
            Drivers:
              Mqtt:
                - {Id: connected, Host: 127.0.0.1, Port: ${broker.actualPort()}}
                - {Id: connecting, Host: 127.0.0.1, Port: ${closed.localPort}, ReconnectInterval: 60000}
            Loggers:
              Mqtt:
                - Id: logger
                  Host: 127.0.0.1
                  Port: ${closed.localPort}
                  ReconnectInterval: 60000
                  WriteParameters: {QueueType: DISK}
                  Logging:
                    - Topic: mqtt/connected/path/a
        """.trimIndent())
        val (process, output) = startProcess("config.yaml")
        try {
            // Connections and subscriptions that are still on the way could log errors with a stack trace
            waitFor("start of the gateway", PROCESS_START_TIME) {
                val messages = output.readText()
                subscribed.get() && messages.split("Mqtt client connect [false]").size > 2 && // the driver and the logger
                    listOf("MqttServer/server", "MqttDriver/connected", "MqttLogger/logger").all { "Component $it started successfully" in messages }
            }
            process.toHandle().destroy()
            assertTrue(process.waitFor(9, TimeUnit.SECONDS)) { output.readText() }
        } finally {
            process.destroyForcibly()
            closed.close()
        }
        assertEquals(143, process.exitValue())
        val messages = output.readText().substringAfter("Stopping the gateway...", "")
        val stops = listOf("MqttDriver/connected", "MqttLogger/logger", "MqttServer/server").map { messages.indexOf("Component $it stopped") }
        assertTrue(stops.first() >= 0 && stops == stops.sorted()) { messages }
        assertTrue("Gateway stopped after" in messages.trim().lines().last()) { messages }
        assertFalse("\tat " in messages) { messages }
    }

    @Test
    fun `closed gateways leave nothing behind for the end of the process`() {
        val (process, output) = startProcess("closed")
        try {
            assertTrue(process.waitFor(PROCESS_START_TIME, TimeUnit.SECONDS)) { output.readText() }
        } finally {
            process.destroyForcibly()
        }
        assertEquals(0, process.exitValue()) { output.readText() }
        assertFalse("Stopping the gateway" in output.readText()) { output.readText() }
    }
}
