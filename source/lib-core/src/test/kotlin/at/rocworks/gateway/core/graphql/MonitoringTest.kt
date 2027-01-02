package at.rocworks.gateway.core.graphql

import at.rocworks.gateway.core.config.ConfigFile
import at.rocworks.gateway.core.config.ConfigLogin
import at.rocworks.gateway.core.config.ConfigService
import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.Component.ComponentType
import at.rocworks.gateway.core.service.ComponentHandler
import at.rocworks.gateway.core.service.ConnectionStatus
import io.netty.handler.codec.mqtt.MqttQoS
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.mqtt.MqttEndpoint
import io.vertx.mqtt.MqttServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Runs a gateway with an MQTT driver and an MQTT logger, whose brokers can go away. */
class MonitoringTest {
    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val http = HttpClient.newHttpClient()
    private val httpPort = freePort()
    private val configPort = freePort()
    private val source = Broker()
    private val target = Broker()
    private val driver = "line" + System.nanoTime()
    private val logger = "out" + System.nanoTime()
    private lateinit var handler: ComponentHandler

    private fun freePort() = ServerSocket(0).use { it.localPort }

    private inner class Broker {
        val port = freePort()
        val messages = CopyOnWriteArrayList<String>()
        val subscriptions = CopyOnWriteArrayList<String>()
        private val endpoints = CopyOnWriteArrayList<MqttEndpoint>()
        private var server: MqttServer? = null
        @Volatile var connections = 0
            private set

        fun start() {
            server = MqttServer.create(vertx).endpointHandler { endpoint ->
                endpoint.subscribeHandler { message ->
                    val names = message.topicSubscriptions().map { it.topicName() }
                    endpoint.subscribeAcknowledge(message.messageId(), names.map { if (it == "bad") MqttQoS.FAILURE else MqttQoS.AT_MOST_ONCE })
                    subscriptions.addAll(names)
                }
                endpoint.publishHandler { messages.add(it.payload().toString()) }
                endpoint.publishAutoAck(true)
                endpoint.accept(false)
                connections++
                endpoints.add(endpoint)
            }.exceptionHandler { }.listen(port, "127.0.0.1").get()
        }

        fun stop() {
            server!!.close().get() // closes the connections too
            endpoints.clear()
            subscriptions.clear()
        }

        fun publish(value: String) = endpoints.last().publish("a", Buffer.buffer(value), MqttQoS.AT_MOST_ONCE, false, false).get()
    }

    @AfterEach
    fun close() {
        handler.getComponents().forEach { handler.deleteComponent(it.type, it.id) } // the list is shared by all handlers
        vertx.close().get()
        http.close()
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: $what, metrics: " + try { get("/metrics").body().lines().filter { it.startsWith("gateway_") } } catch (e: java.io.IOException) { e } }
            Thread.sleep(10)
        }
    }

    private fun start(driverOptions: JsonObject = JsonObject(), loggerOptions: JsonObject = JsonObject(), serverOptions: JsonObject = JsonObject(), auth: Boolean = false) {
        val mqtt = JsonObject().put("Host", "127.0.0.1").put("ReconnectInterval", 50).put("Format", "Raw")
        val config = JsonObject()
            .put("Servers", JsonObject().put("GraphQL", JsonArray().add(
                JsonObject().put("Id", "api").put("Host", "127.0.0.1").put("Port", httpPort).put("AuthEnabled", auth).mergeIn(serverOptions))))
            .put("Drivers", JsonObject().put("Mqtt", JsonArray().add(
                mqtt.copy().put("Id", driver).put("Port", source.port).put("Password", "top-secret").put("Username", "u").mergeIn(driverOptions))))
            .put("Loggers", JsonObject().put("Mqtt", JsonArray().add(
                mqtt.copy().put("Id", logger).put("Port", target.port).put("Topic", "out").put("Qos", 1)
                    .put("Logging", JsonArray().add(JsonObject().put("Topic", "mqtt/$driver/path/a")).add(JsonObject().put("Topic", "mqtt/$driver/path/bad")))
                    .mergeIn(loggerOptions))))
        handler = ComponentHandler(vertx, config, Component::defaultFactory)
        val service = ConfigService(vertx, handler, ConfigFile(Path.of("unused.yaml")))
        vertx.deployVerticle(ConfigServer(service, ConfigLogin(vertx, "config-pw", null), configPort)).get()
        waitFor("http server") { try { get("/healthz").statusCode() == 200 } catch (e: java.io.IOException) { false } }
    }

    private fun get(path: String): HttpResponse<String> =
        http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$httpPort$path")).build(), HttpResponse.BodyHandlers.ofString())

    private fun query(text: String, port: Int = httpPort, token: String? = null): JsonObject {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/graphql")).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(JsonObject().put("query", text).encode()))
        token?.let { request.header("Authorization", it) }
        return JsonObject(http.send(request.build(), HttpResponse.BodyHandlers.ofString()).body())
    }

    /** The status code of /ready and the components in the answer */
    private fun ready(): Pair<Int, List<String>> {
        val response = get("/ready")
        val body = JsonObject(response.body())
        assertEquals(if (response.statusCode() == 200) "READY" else "NOT_READY", body.getString("status"))
        assertTrue(body.containsKey("timestamp"))
        val components = body.getJsonArray("components", JsonArray()).map { it as JsonObject }
        components.forEach { assertEquals(setOf("type", "id", "state"), it.fieldNames()) }
        return Pair(response.statusCode(), components.map { "${it.getString("type")}/${it.getString("id")} ${it.getString("state")}" })
    }

    private fun waitForReady(vararg missing: String) {
        val expected = Pair(if (missing.isEmpty()) 200 else 503, missing.toList())
        waitFor("ready $expected, is ${ready()}") { ready() == expected }
        assertEquals(200, get("/healthz").statusCode())
    }

    private val missingDriver = "MqttDriver/$driver Disconnected"
    private val missingLogger = "MqttLogger/$logger Disconnected"

    private fun samples(): Map<String, Double> {
        val response = get("/metrics")
        assertEquals(200, response.statusCode())
        assertEquals("text/plain; version=0.0.4; charset=utf-8", response.headers().firstValue("Content-Type").get())
        return PrometheusText.parse(response.body())
    }

    private fun labels(type: String, id: String) = "{type=\"$type\",id=\"${id.replace("\\", "\\\\").replace("\"", "\\\"")}\"}"
    private fun driverSample(name: String) = samples()["gateway_component_$name" + labels("MqttDriver", driver)]
    private fun loggerSample(name: String) = samples()["gateway_component_$name" + labels("MqttLogger", logger)]

    private fun stopLogger() {
        handler.undeployComponent(ComponentType.MqttLogger, logger).get() // until then a new start has to wait
        waitFor("stop") { handler.getComponents().first { it.id == logger }.getConnection()!!.state == ConnectionStatus.State.Stopped }
    }

    @Test
    fun `ready follows the connections`() {
        start()
        waitForReady(missingDriver, missingLogger)
        source.start()
        waitForReady(missingLogger)
        target.start()
        waitForReady()
        assertEquals(setOf("status", "timestamp"), JsonObject(get("/ready").body()).fieldNames())
        source.stop()
        waitForReady(missingDriver)
        source.start()
        waitForReady()
        target.stop()
        waitForReady(missingLogger)
        target.start()
        waitForReady()
    }

    @Test
    fun `excluded, disabled and deleted components do not count`() {
        target.start()
        start(driverOptions = JsonObject().put("ReadinessCheck", false))
        waitForReady()
        assertEquals(0.0, driverSample("connected")) // it is still visible here
        target.stop()
        waitForReady(missingLogger)
        stopLogger()
        waitForReady()
        assertNull(loggerSample("connected"))
        handler.deployComponent(ComponentType.MqttLogger, logger)
        waitForReady(missingLogger)
        target.start()
        waitForReady()
        target.stop()
        waitForReady(missingLogger)
        handler.deleteComponent(ComponentType.MqttLogger, logger)
        waitForReady()
        handler.createComponent(ComponentType.MqttLogger, JsonObject().put("Id", logger).put("Host", "127.0.0.1").put("Port", target.port).put("ReconnectInterval", 50))
        waitForReady(missingLogger)
        target.start()
        waitForReady()
        handler.createComponent(ComponentType.MqttDriver, JsonObject().put("Id", "off").put("Enabled", false))
        waitForReady()
    }

    private fun driverState() = handler.getComponents().first { it.id == driver }.getConnection()!!.state

    @Test
    fun `a driver that is enabled twice stays connected`() {
        source.start()
        target.start()
        start()
        waitForReady()
        waitFor("subscription") { source.subscriptions.contains("a") }
        handler.deployComponent(ComponentType.MqttDriver, driver)
        Thread.sleep(300)
        waitForReady()
        assertEquals(1, source.connections)
        handler.undeployComponent(ComponentType.MqttDriver, driver)
        handler.deployComponent(ComponentType.MqttDriver, driver) // does not wait for the stop
        waitFor("new connection") { source.connections == 2 }
        waitForReady()
        Thread.sleep(300)
        waitForReady()
        assertEquals(2, source.connections)
    }

    @Test
    fun `a driver that is disabled before its first connection stops`() {
        target.start()
        start()
        waitForReady(missingDriver)
        handler.undeployComponent(ComponentType.MqttDriver, driver)
        waitForReady()
        source.start()
        waitFor("stop") { driverState() == ConnectionStatus.State.Stopped }
        Thread.sleep(300)
        assertEquals(ConnectionStatus.State.Stopped, driverState())
        assertEquals(0, source.connections)
        handler.deployComponent(ComponentType.MqttDriver, driver)
        waitFor("connection") { driverState() == ConnectionStatus.State.Connected }
        source.stop()
        waitForReady(missingDriver)
        // Now it has been connected, so it does not have to wait
        handler.undeployComponent(ComponentType.MqttDriver, driver)
        waitFor("stop") { driverState() == ConnectionStatus.State.Stopped }
        source.start()
        Thread.sleep(300)
        assertEquals(1, source.connections)
        handler.deployComponent(ComponentType.MqttDriver, driver)
        waitForReady()
    }

    @Test
    fun `a driver that is disabled and enabled before its first connection starts once`() {
        target.start()
        start()
        waitForReady(missingDriver)
        handler.undeployComponent(ComponentType.MqttDriver, driver)
        handler.deployComponent(ComponentType.MqttDriver, driver)
        source.start()
        waitForReady()
        Thread.sleep(300)
        waitForReady()
        assertEquals(1, source.connections)
    }

    @Test
    fun `a component that can not be created is not ready`() {
        source.start()
        target.start()
        start()
        waitForReady()
        val id = "a\"b\\c"
        val config = JsonObject().put("Loggers", JsonObject().put("Kafka", JsonArray().add(JsonObject().put("Id", id))))
        ComponentHandler(vertx, config, Component::defaultFactory) // does not know this type, the list is shared by all handlers
        waitForReady("KafkaLogger/$id Disconnected")
        assertEquals(0.0, samples()["gateway_component_connected" + labels("KafkaLogger", id)])
        assertEquals("This application does not support the type KafkaLogger", handler.getComponents().first { it.id == id }.getConnection()?.lastError)
    }

    @Test
    fun `a component with a wrong configuration does not prevent the start of the others`() {
        source.start()
        target.start()
        start(driverOptions = JsonObject().put("Port", "abc"))
        waitForReady(missingDriver)
        waitFor("logger") { loggerSample("connected") == 1.0 }
    }

    @Test
    fun `a wrong type of Enabled only affects its component`() {
        target.start()
        start(driverOptions = JsonObject().put("Enabled", "maybe"))
        waitForReady()
        assertEquals(setOf("api", logger), handler.getComponents().map { it.id }.toSet())
    }

    @Test
    fun `a missing library only affects its component`() {
        val created = mutableListOf<String>()
        val config = JsonObject().put("Drivers", JsonObject().put("Mqtt", JsonArray().add(JsonObject().put("Id", "a")).add(JsonObject().put("Id", "b"))))
        handler = ComponentHandler(vertx, config) { _, options ->
            created.add(options.getString("Id"))
            throw NoClassDefFoundError("x")
        }
        assertEquals(listOf("a", "b"), created)
    }

    @Test
    fun `uploaded files are not stored`() {
        target.start()
        source.start()
        start(auth = true)
        waitForReady()
        val directory = File("file-uploads")
        fun files() = directory.list()?.toSet() ?: emptySet()
        val before = files()
        val body = "--x\r\nContent-Disposition: form-data; name=\"f\"; filename=\"f.txt\"\r\nContent-Type: text/plain\r\n\r\nhello\r\n--x--\r\n"
        listOf("$httpPort/graphql", "$httpPort/auth/login", "$httpPort/healthz", "$configPort/graphql", "$configPort/admin/api").forEach {
            val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$it")).header("Content-Type", "multipart/form-data; boundary=x")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build()
            val status = http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()
            assertTrue(status >= 400) { "$it $status" }
        }
        assertEquals(before, files())
    }

    @Test
    fun `all components are known when the first one is created`() {
        var known = emptyList<String>()
        val config = JsonObject()
            .put("Drivers", JsonObject().put("Mqtt", JsonArray().add(JsonObject().put("Id", "a"))))
            .put("Loggers", JsonObject().put("Mqtt", JsonArray().add(JsonObject().put("Id", "b"))))
        handler = ComponentHandler(vertx, config) { _, _ ->
            if (known.isEmpty()) known = ComponentHandler.getNotReadyComponents().map { it.id }
            null
        }
        assertEquals(listOf("a", "b"), known)
    }

    @Test
    fun `metrics count the values`() {
        source.start()
        target.start()
        start()
        waitForReady()
        waitFor("subscriptions") { source.subscriptions.containsAll(listOf("a", "bad")) }
        waitFor("results of the subscriptions") { (loggerSample("subscription_failures_total") ?: 0.0) >= 1.0 && driverSample("subscribed_topics") == 1.0 }
        repeat(5) { source.publish("$it") }
        waitFor("values") { target.messages.size == 5 }
        waitFor("acknowledgements") { loggerSample("values_out_total") == 5.0 }
        assertEquals(5.0, driverSample("values_in_total"))
        assertEquals(5.0, loggerSample("values_in_total"))
        assertEquals(0.0, loggerSample("values_lost_total"))
        assertEquals(1.0, driverSample("connected"))
        assertEquals(0.0, loggerSample("queue_values"))
        assertEquals(10000.0, loggerSample("queue_capacity_values"))
        assertNull(loggerSample("queue_bytes"))
        assertTrue(driverSample("subscription_failures_total")!! >= 1.0)
        assertTrue(samples().getValue("jvm_memory_used_bytes{area=\"heap\"}") > 0)
        assertTrue(samples().getValue("process_cpu_seconds_total") > 0)

        val text = get("/metrics").body()
        listOf("top-secret", "path/a", "mqtt/").forEach { assertFalse(text.contains(it)) }

        // Stopping a component does not reset its counters
        stopLogger()
        handler.deployComponent(ComponentType.MqttLogger, logger)
        waitForReady()
        assertEquals(5.0, loggerSample("values_out_total"))
    }

    @Test
    fun `a full queue loses values`() {
        source.start()
        start(loggerOptions = JsonObject().put("WriteParameters", JsonObject().put("QueueSize", 3)))
        waitFor("subscription") { source.subscriptions.contains("a") }
        repeat(1000) { source.publish("$it") }
        waitFor("values") { loggerSample("values_in_total") == 1000.0 }
        waitFor("lost values") { loggerSample("values_lost_total")!! > 0 }
        target.start()
        // Each value is either written or lost
        waitFor("written values") { samples().let { it.getValue("gateway_component_values_out_total" + labels("MqttLogger", logger)) + it.getValue("gateway_component_values_lost_total" + labels("MqttLogger", logger)) } == 1000.0 }
        assertEquals(loggerSample("values_out_total"), target.messages.size.toDouble())
    }

    @Test
    fun `metrics can be turned off`() {
        start(serverOptions = JsonObject().put("MetricsEnabled", false), auth = true)
        assertEquals(404, get("/metrics").statusCode())
        assertEquals(503, get("/ready").statusCode())
    }

    @Test
    fun `metrics need no login`() {
        start(auth = true)
        assertEquals(0.0, driverSample("connected"))
        assertTrue(query("{ Connections { Id } }").containsKey("error"))
    }

    @Test
    fun `GraphQL shows the connections`() {
        target.start()
        start()
        waitForReady(missingDriver)
        waitFor("error") { handler.getComponents().first { it.id == driver }.getConnection()?.lastError != null }
        val result = query("{ Connections { Type Id State Since LastError LastErrorTime } }")
        assertFalse(result.containsKey("errors")) { result.encode() }
        val connections = result.getJsonObject("data").getJsonArray("Connections").map { it as JsonObject }.associateBy { it.getString("Type") }
        assertEquals(setOf("MqttDriver", "MqttLogger"), connections.keys)
        assertEquals("Connected", connections.getValue("MqttLogger").getString("State"))
        connections.getValue("MqttDriver").let {
            assertEquals("Disconnected", it.getString("State"))
            assertEquals(driver, it.getString("Id"))
            assertTrue(it.getString("LastError").contains("refused")) { it.encode() }
            java.time.Instant.parse(it.getString("Since"))
            java.time.Instant.parse(it.getString("LastErrorTime"))
        }
        val one = query("{ Connections(Type: \"MqttLogger\", Id: \"$logger\") { State } }")
        assertEquals("""{"data":{"Connections":[{"State":"Connected"}]}}""", one.encode())

        val token = query("""mutation { createAccessToken(username: "admin", password: "config-pw") { message } }""", configPort)
            .getJsonObject("data").getJsonObject("createAccessToken").getString("message")
        val all = query("{ getComponents { id status connection { state since lastError lastErrorTime } } }", configPort, token)
        assertFalse(all.containsKey("errors")) { all.encode() }
        val components = all.getJsonObject("data").getJsonArray("getComponents").map { it as JsonObject }.associateBy { it.getString("id") }
        assertNull(components.getValue("api").getJsonObject("connection"))
        assertEquals("Disconnected", components.getValue(driver).getJsonObject("connection").getString("state"))
        assertEquals("Connected", components.getValue(logger).getJsonObject("connection").getString("state"))
        handler.undeployComponent(ComponentType.MqttLogger, logger)
        waitFor("stop") { query("{ getComponents(id: \"$logger\") { connection { state } } }", configPort, token).encode().contains("Stopped") }
    }
}
