package at.rocworks.gateway.core.service

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.opcua.loadTestKeyStore
import at.rocworks.gateway.core.service.Component.ComponentType
import at.rocworks.gateway.core.service.ComponentException.Error
import io.vertx.core.Context
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.mqtt.MqttClient
import io.vertx.mqtt.MqttServer
import io.vertx.servicediscovery.ServiceDiscovery
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import java.util.logging.Logger

/** Changes of the components while the gateway is running. */
class ComponentHandlerTest {
    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val id = "c" + System.nanoTime()
    private val events = CopyOnWriteArrayList<String>()
    private val loopback = InetAddress.getByName("127.0.0.1")

    private inner class Fake(config: JsonObject) : Component(config) {
        private val never = config.getString("Never", "")

        init {
            if (Context.isOnEventLoopThread()) events.add("created on an event loop")
            if (config.containsKey("Fail")) throw IllegalArgumentException("Wrong value with ${config.getString("Password")}")
        }

        override fun getComponentGroup() = ComponentGroup.Server
        override fun getComponentId() = id
        override fun getComponentConfig() = config

        override fun start(startPromise: Promise<Void>) {
            events.add("start")
            if (never != "starts") vertx.setTimer(20) {
                events.add("started")
                if (config.getBoolean("FailStart", false)) startPromise.fail("Refused ${config.getString("Password")}") else startPromise.complete()
            }
        }

        override fun stop(stopPromise: Promise<Void>) {
            events.add("stop")
            if (never != "stops") vertx.setTimer(20) {
                events.add("stopped")
                stopPromise.complete()
            }
        }
    }

    private fun create(type: ComponentType, config: JsonObject): Component? =
        if (type == ComponentType.BacNetServer) Fake(config) else Component.defaultFactory(type, config)

    private fun handler(config: JsonObject = JsonObject()) = ComponentHandler(vertx, config, ::create)
    private val handler by lazy { handler() }

    private fun fileWith(group: String, type: String, vararg configs: JsonObject) = JsonObject().put(group, JsonObject().put(type, JsonArray(configs.toList())))

    @AfterEach
    fun close() {
        // The list is shared by all handlers. Some components of the tests can't be stopped.
        Future.join(ComponentHandler.getAllComponents().map { handler.deleteComponent(it.type, it.id) }).otherwiseEmpty().get()
        vertx.close().get()
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS)

    private fun Future<*>.error(): ComponentException = try {
        fail("No error, but ${get()}")
    } catch (e: ExecutionException) {
        e.cause as ComponentException
    }

    private fun Future<*>.fails(error: Error, text: String) = error().let {
        assertEquals(error, it.error) { it.message }
        assertTrue(text in it.message) { it.message }
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: $what" }
            Thread.sleep(5)
        }
    }

    private fun config(vararg values: Pair<String, Any?>) = JsonObject().put("Id", id).also { config -> values.forEach { config.put(it.first, it.second) } }
    private fun freePort() = ServerSocket(0, 1, loopback).use { it.localPort }
    private fun listener(port: Int, vararg values: Pair<String, Any?>) = config("Host" to "127.0.0.1", "Port" to port, *values)
    private fun isListening(port: Int) = try { Socket(loopback, port).close(); true } catch (e: IOException) { false }
    private fun record(id: String = this.id) = ComponentHandler.getAllComponents().single { it.id == id }
    private fun exists() = ComponentHandler.getAllComponents().any { it.id == id }
    private fun savedConfig(group: String, type: String) = handler.getConfig().getJsonObject(group).getJsonArray(type).single() as JsonObject

    @Test
    fun `a new component is running and has an id`() {
        val port = freePort()
        val newId = handler.createComponent(ComponentType.MqttServer, listener(port).also { it.remove("Id") }).get()
        assertTrue(newId.isNotBlank())
        assertTrue(isListening(port))
        assertEquals(newId, savedConfig("Servers", "Mqtt").getString("Id"))
    }

    @Test
    fun `an id can't be used twice`() {
        val port = freePort()
        handler.createComponent(ComponentType.MqttServer, listener(port)).get()
        val component = record().component
        handler.createComponent(ComponentType.MqttServer, listener(freePort())).fails(Error.AlreadyExists, id)
        assertSame(component, record().component)
        assertTrue(isListening(port))
    }

    @Test
    fun `only the first component with the same id in the file is started`() {
        val ports = List(2) { freePort() }
        handler(fileWith("Servers", "Mqtt", listener(ports[0]), listener(ports[1])))
        waitFor("start") { isListening(ports[0]) }
        Thread.sleep(200)
        assertFalse(isListening(ports[1]))
    }

    @Test
    fun `a server that can't be started is not added`() {
        ServerSocket(0, 1, loopback).use {
            handler.createComponent(ComponentType.MqttServer, listener(it.localPort)).fails(Error.StartFailed, "in use")
            handler.createComponent(ComponentType.GraphQLServer, listener(it.localPort)).fails(Error.StartFailed, "in use")
        }
        assertFalse(exists())
    }

    @Test
    fun `an OPC UA server is started again and releases its port`(@TempDir directory: Path) {
        loadTestKeyStore(directory)
        fun config(port: Int) = config("Port" to port, "BindAddresses" to JsonArray().add("127.0.0.1"), "EndpointAddresses" to JsonArray().add("127.0.0.1"))
        ServerSocket(0, 1, loopback).use {
            handler.createComponent(ComponentType.OpcUaServer, config(it.localPort)).fails(Error.StartFailed, "is the port in use?")
        }
        assertFalse(exists())
        val port = freePort()
        handler.createComponent(ComponentType.OpcUaServer, config(port)).get()
        repeat(2) {
            handler.undeployComponent(ComponentType.OpcUaServer, id).get()
            ServerSocket(port, 1, loopback).close()
            handler.deployComponent(ComponentType.OpcUaServer, id).get()
            assertTrue(isListening(port))
        }
    }

    @Test
    fun `unknown components and types are errors`() {
        handler.deployComponent(ComponentType.MqttDriver, id).fails(Error.NotFound, id)
        handler.undeployComponent(ComponentType.MqttDriver, id).fails(Error.NotFound, id)
        handler.deleteComponent(ComponentType.MqttDriver, id).fails(Error.NotFound, id)
        handler.updateComponent(ComponentType.MqttDriver, id, config()).fails(Error.NotFound, id)
        handler.createComponent(ComponentType.KafkaLogger, config()).fails(Error.NotSupported, "KafkaLogger")
        handler.createComponent(ComponentType.None, config()).fails(Error.NotSupported, "None")
        assertFalse(exists())
    }

    @Test
    fun `a wrong configuration is an error, also if the component is disabled`() {
        mapOf(
            "Port" to listOf("abc", "1883", 65536, -1, 1.5, null),
            "Id" to listOf("", " ", null, JsonObject()),
            "Enabled" to listOf("yes", null, 1)
        ).forEach { (name, values) ->
            values.forEach { handler.createComponent(ComponentType.BacNetServer, config(name to it)).fails(Error.InvalidConfig, name) }
        }
        listOf(true, false).forEach { enabled ->
            val error = handler.createComponent(ComponentType.BacNetServer, config("Enabled" to enabled, "Fail" to true, "Password" to "top-secret")).error()
            assertEquals(Error.InvalidConfig, error.error)
            assertTrue("Wrong value with ***" in error.message) { error.message }
        }
        val error = handler.createComponent(ComponentType.BacNetServer, config("FailStart" to true, "Password" to "top-secret")).error()
        assertEquals("Can't be started: Refused ***", error.message)
        assertFalse(exists())
    }

    @Test
    fun `two servers can't have the same port`() {
        val port = freePort()
        handler.createComponent(ComponentType.MqttServer, listener(port)).get()
        handler.createComponent(ComponentType.GraphQLServer, JsonObject().put("Id", "other").put("Port", port)).fails(Error.InvalidConfig, "MqttServer/$id")
        handler.createComponent(ComponentType.GraphQLServer, JsonObject().put("Id", "other").put("Port", port).put("Enabled", false)).get()
        handler.createComponent(ComponentType.BacNetServer, JsonObject().put("Id", "udp").put("Port", port)).get()
        handler.updateComponent(ComponentType.MqttServer, id, listener(port, "Username" to "u")).get() // its own one
    }

    @Test
    fun `a server that could not be started does not block its port`() {
        val port = freePort()
        handler(fileWith("Servers", "Mqtt", listener(port), listener(port).put("Id", "$id-2")))
        waitFor("start") { isListening(port) }
        handler.updateComponent(ComponentType.MqttServer, id, listener(port, "LogLevel" to "WARNING")).get()
        assertEquals("WARNING", record().config.getString("LogLevel"))
        assertTrue(isListening(port))
    }

    // Vert.x shares a port between servers with the same address, so the start of the second one would not fail
    @Test
    fun `only the first server with the same port in the file is started`() {
        val port = freePort()
        handler(fileWith("Servers", "Mqtt", listener(port), listener(port).put("Id", "$id-2")))
        waitFor("start") { isListening(port) }
        assertTrue("MqttServer/$id" in record("$id-2").startError!!) { record("$id-2").startError }
        handler.undeployComponent(ComponentType.MqttServer, id).get()
        assertFalse(isListening(port))
    }

    @Test
    fun `servers that are changed at the same time can't get the same port`() {
        val isPrepared = CountDownLatch(2)
        val handler = ComponentHandler(vertx, JsonObject()) { type, config ->
            if (config.containsKey("Wait")) {
                isPrepared.countDown()
                isPrepared.await(10, TimeUnit.SECONDS)
            }
            create(type, config)
        }
        val (port, oldPort) = List(2) { freePort() }
        fun server(number: Int, port: Int, vararg values: Pair<String, Any?>) = listener(port, *values).put("Id", "$id-$number")
        handler.createComponent(ComponentType.MqttServer, server(1, oldPort)).get()
        val changes = listOf(
            handler.updateComponent(ComponentType.MqttServer, "$id-1", server(1, port, "Wait" to true)),
            handler.createComponent(ComponentType.MqttServer, server(2, port, "Wait" to true))
        )
        waitFor("end") { changes.all { it.isComplete } }
        assertEquals(1, changes.count { it.succeeded() })
        assertTrue("Port $port is already used" in changes.single { it.failed() }.cause().message!!)
        assertEquals(changes[0].failed(), isListening(oldPort)) // then the old configuration is used again

        handler.createComponent(ComponentType.MqttServer, server(3, freePort(), "Enabled" to false)).get()
        handler.createComponent(ComponentType.MqttServer, server(4, record("$id-3").config.getInteger("Port"), "Enabled" to false)).get()
        val starts = listOf(3, 4).map { handler.deployComponent(ComponentType.MqttServer, "$id-$it") }
        waitFor("start") { starts.all { it.isComplete } }
        assertEquals(listOf(true, false), starts.map { it.succeeded() })
    }

    @Test
    fun `a component can't be enabled if its port is used`() {
        val port = freePort()
        handler.createComponent(ComponentType.MqttServer, listener(port)).get()
        handler.createComponent(ComponentType.MqttServer, listener(port, "Enabled" to false).put("Id", "$id-2")).get()
        handler.deployComponent(ComponentType.MqttServer, "$id-2").fails(Error.InvalidConfig, "MqttServer/$id")
        assertFalse(record("$id-2").isActive)
        assertFalse(record("$id-2").isEnabled())
    }

    @Test
    fun `components can't have the port of another listener`() {
        val port = freePort()
        val reserved = ComponentHandler.reservePort("the test", "127.0.0.1", port)
        try {
            handler.createComponent(ComponentType.MqttServer, listener(port)).fails(Error.InvalidConfig, "the test")
            handler(fileWith("Servers", "Mqtt", listener(port)))
            assertTrue("the test" in record().startError!!) { record().startError }
            assertFalse(isListening(port))
        } finally {
            ComponentHandler.releasePort(reserved)
        }
        handler.deployComponent(ComponentType.MqttServer, id).get()
        assertTrue("MqttServer/$id" in assertThrows(IllegalStateException::class.java) { ComponentHandler.reservePort("the test", "127.0.0.1", port) }.message!!)
    }

    @Test
    fun `everything that is no valid component stays in the configuration`() {
        val config = JsonObject("""{
            "Comment": {"a": [1]},
            "Drivers": {"Foo": [{"Id": "x"}], "Mqtt": null},
            "Servers": {"Mqtt": [{"Id": "$id", "Enabled": false}, {"Id": "$id", "Port": 1, "Enabled": false}, {"Id": "y", "Enabled": "maybe"}, "text"]},
            "Last": true
        }""")
        val expected = config.copy().put("Loggers", JsonObject())
        val handler = handler(config)
        val saved = handler.getConfig()
        saved.getJsonObject("Drivers").getJsonArray("Foo").getJsonObject(0).remove("Enabled")
        val servers = { it: JsonObject -> (it.getJsonObject("Servers").remove("Mqtt") as JsonArray).toList() }
        val savedServers = servers(saved)
        assertEquals(servers(expected).toSet(), savedServers.toSet())
        assertEquals(JsonObject().put("Id", id).put("Enabled", false), savedServers.first()) // the one that is used
        assertEquals(expected, saved)
        assertEquals(listOf("Comment", "Last", "Drivers", "Servers", "Loggers"), saved.fieldNames().toList())
        handler.deleteComponent(ComponentType.MqttServer, id).get()
        assertEquals(3, handler.getConfig().getJsonObject("Servers").getJsonArray("Mqtt").size())
    }

    @Test
    fun `a component that is disabled in the file can be enabled`() {
        val port = freePort()
        handler(fileWith("Servers", "Mqtt", listener(port, "Enabled" to false)))
        handler.deployComponent(ComponentType.MqttServer, id).get()
        assertTrue(isListening(port))
        assertEquals(true, savedConfig("Servers", "Mqtt").getBoolean("Enabled"))
        handler.undeployComponent(ComponentType.MqttServer, id).get()
        assertFalse(isListening(port))
        assertEquals(false, savedConfig("Servers", "Mqtt").getBoolean("Enabled"))
    }

    @Test
    fun `each start has a new instance`() {
        listOf(ComponentType.MqttServer, ComponentType.GraphQLServer).forEach { type ->
            val port = freePort()
            handler.createComponent(type, listener(port)).get()
            repeat(2) {
                val component = record().component
                handler.undeployComponent(type, id).get()
                assertFalse(isListening(port)) { "$type" }
                handler.deployComponent(type, id).get()
                assertTrue(isListening(port)) { "$type" }
                assertNotSame(component, record().component)
            }
            handler.deleteComponent(type, id).get()
            assertFalse(isListening(port)) { "$type" }
        }
    }

    @Test
    fun `a server that is deleted during its start closes its port`() {
        listOf(ComponentType.MqttServer, ComponentType.GraphQLServer).forEach { type ->
            repeat(5) {
                val port = freePort()
                handler(fileWith("Servers", type.name.removeSuffix("Server"), listener(port)))
                handler.deleteComponent(type, id).get()
                assertFalse(isListening(port)) { "$type" }
            }
        }
    }

    @Test
    fun `a stopped MQTT server disconnects its clients`() {
        val port = freePort()
        handler.createComponent(ComponentType.MqttServer, listener(port)).get()
        val client = MqttClient.create(vertx)
        client.connect(port, "127.0.0.1").get()
        handler.undeployComponent(ComponentType.MqttServer, id).get()
        waitFor("disconnect") { !client.isConnected }
    }

    private fun checkNoConnection(port: Int, time: Int) {
        ServerSocket().use { server ->
            server.reuseAddress = true
            server.bind(InetSocketAddress(loopback, port))
            server.soTimeout = time
            try {
                server.accept().close()
                fail("The driver is still running")
            } catch (e: SocketTimeoutException) {
                // as expected
            }
        }
    }

    @Test
    fun `an MQTT driver that was never connected can be stopped`() {
        val port = freePort()
        handler.createComponent(ComponentType.MqttDriver, listener(port, "ReconnectInterval" to 50)).get() // no failure
        assertTrue(record().getConnection()!!.lastError!!.contains("refused"))
        handler.undeployComponent(ComponentType.MqttDriver, id).get()
        assertEquals(ConnectionStatus.State.Stopped, record().getConnection()!!.state)
        assertTrue(handler.isStopped())
        checkNoConnection(port, 500)
        handler.deployComponent(ComponentType.MqttDriver, id).get()
        assertTrue(record().getConnection()!!.lastError!!.contains("refused"))
        handler.deleteComponent(ComponentType.MqttDriver, id).get()
        checkNoConnection(port, 500)
    }

    @Test
    fun `an OPC UA driver that was never connected can be stopped`(@TempDir directory: Path) {
        loadTestKeyStore(directory)
        val port = freePort()
        handler.createComponent(ComponentType.OpcUaDriver, config("EndpointUrl" to "opc.tcp://127.0.0.1:$port")).get()
        waitFor("attempt") { record().getConnection()!!.lastError != null }
        fun writers() = Thread.getAllStackTraces().values.count { stack -> stack.any { "startWriter" in it.methodName } }
        assertEquals(1, writers())
        handler.deleteComponent(ComponentType.OpcUaDriver, id).get()
        waitFor("end of the writer") { writers() == 0 }
        checkNoConnection(port, 7000) // it would try again after 5 seconds
    }

    @Test
    fun `a stopped driver is not offered to the clients`() {
        val broker = MqttServer.create(vertx).endpointHandler { it.accept(false) }.listen(0, "127.0.0.1").get()
        handler.createComponent(ComponentType.MqttDriver, listener(broker.actualPort())).get()
        fun services() = ServiceDiscovery.create(vertx).getRecords { it.name == id }.get().size
        waitFor("service") { services() == 1 }
        handler.undeployComponent(ComponentType.MqttDriver, id).get()
        waitFor("end of the service") { services() == 0 }
    }

    @Test
    fun `stopped servers do not wait for a driver anymore`(@TempDir directory: Path) {
        loadTestKeyStore(directory)
        val requests = AtomicInteger()
        vertx.eventBus().consumer<JsonObject>("Opc/$id/Schema") { requests.incrementAndGet() }
        val topics = JsonArray().add(JsonObject().put("Topic", "opc/$id/node/i=1"))
        handler.createComponent(ComponentType.GraphQLServer, listener(freePort(), "Schemas" to JsonArray().add(JsonObject().put("System", id)))).get()
        handler.createComponent(ComponentType.OpcUaServer, config("Port" to freePort(), "BindAddresses" to JsonArray().add("127.0.0.1"),
            "EndpointAddresses" to JsonArray().add("127.0.0.1"), "Topics" to topics)).get()
        waitFor("schema") { handler.getMessages(ComponentType.GraphQLServer, id, 0).any { "Wait for service" in it.message } }
        handler.undeployComponent(ComponentType.GraphQLServer, id).get()
        handler.undeployComponent(ComponentType.OpcUaServer, id).get()
        ServiceHandler(vertx, Logger.getAnonymousLogger()).registerService("Opc", id, "Opc/$id").get()
        Thread.sleep(200)
        assertEquals(0, requests.get())
        assertFalse(handler.getMessages(ComponentType.OpcUaServer, id, 0).any { "changed status" in it.message })
    }

    @Test
    fun `concurrent operations are done in their order`() {
        val done = Promise.promise<List<Future<*>>>()
        vertx.runOnContext {
            done.complete(listOf(
                handler.createComponent(ComponentType.BacNetServer, config()),
                handler.undeployComponent(ComponentType.BacNetServer, id),
                handler.deployComponent(ComponentType.BacNetServer, id),
                handler.updateComponent(ComponentType.BacNetServer, id, config("A" to 1)),
                handler.deleteComponent(ComponentType.BacNetServer, id),
                handler.createComponent(ComponentType.BacNetServer, config("A" to 2))
            ))
        }
        done.future().get().forEach { it.get() }
        val cycle = listOf("start", "started", "stop", "stopped")
        assertEquals(cycle + cycle + cycle + cycle.take(2), events) // and nothing was created on the event loop
        assertEquals(2, record().config.getInteger("A"))
    }

    @Test
    fun `the results do not wait forever`() {
        handler.startTime = 200
        handler.stopTime = 200
        handler.createComponent(ComponentType.BacNetServer, config("Never" to "starts")).fails(Error.StartFailed, "200 ms")
        assertFalse(exists())
        assertFalse(handler.isStopped())
        val other = JsonObject().put("Id", "other").put("Never", "stops")
        handler.createComponent(ComponentType.BacNetServer, other).get()
        handler.updateComponent(ComponentType.BacNetServer, "other", JsonObject()).fails(Error.StopFailed, "200 ms")
        assertEquals("stops", record("other").config.getString("Never"))
        handler.undeployComponent(ComponentType.BacNetServer, "other").fails(Error.StopFailed, "200 ms")
    }

    @Test
    fun `an update replaces the configuration`() {
        val ports = List(2) { freePort() }
        handler.createComponent(ComponentType.MqttServer, listener(ports[0])).get()
        handler.updateComponent(ComponentType.MqttServer, id, JsonObject().put("Host", "127.0.0.1").put("Port", ports[1])).get()
        assertEquals(listOf(false, true), ports.map(::isListening))
        assertEquals(listener(ports[1], "Enabled" to true), savedConfig("Servers", "Mqtt"))
        handler.updateComponent(ComponentType.MqttServer, id, listener(ports[0], "Enabled" to false)).get()
        assertEquals(listOf(false, false), ports.map(::isListening))
        handler.updateComponent(ComponentType.MqttServer, id, JsonObject().put("Host", "127.0.0.1").put("Port", ports[1])).get() // stays disabled
        assertEquals(listOf(false, false), ports.map(::isListening))
        handler.deployComponent(ComponentType.MqttServer, id).get()
        assertEquals(listOf(false, true), ports.map(::isListening))
    }

    @Test
    fun `a wrong update changes nothing`() {
        handler.createComponent(ComponentType.BacNetServer, config("A" to 1)).get()
        val component = record().component
        events.clear()
        handler.updateComponent(ComponentType.BacNetServer, id, config("Fail" to true)).fails(Error.InvalidConfig, "Wrong value")
        handler.updateComponent(ComponentType.BacNetServer, id, config("Port" to "x")).fails(Error.InvalidConfig, "Port")
        handler.updateComponent(ComponentType.BacNetServer, id, JsonObject().put("Id", "other")).fails(Error.InvalidConfig, "Id")
        assertSame(component, record().component)
        assertEquals(emptyList<String>(), events)
        assertEquals(1, savedConfig("Servers", "BacNet").getInteger("A"))
    }

    @Test
    fun `the old configuration is used again if the new one can't be started`() {
        val port = freePort()
        handler.createComponent(ComponentType.MqttServer, listener(port)).get()
        ServerSocket(0, 1, loopback).use {
            handler.updateComponent(ComponentType.MqttServer, id, listener(it.localPort)).fails(Error.StartFailed, "The old configuration is used again")
        }
        assertTrue(isListening(port))
        assertEquals(port, savedConfig("Servers", "Mqtt").getInteger("Port"))
    }

    private fun savedNumber() = handler.getConfig().getJsonObject("Servers")?.getJsonArray("BacNet")?.getJsonObject(0)?.getInteger("A")

    @Test
    fun `only a configuration that works is saved`() {
        handler.startTime = 300
        handler.stopTime = 300 // the one that never starts can't be stopped either
        val created = handler.createComponent(ComponentType.BacNetServer, config("A" to 1, "Never" to "starts"))
        waitFor("start") { "start" in events }
        assertEquals(null, savedNumber())
        created.fails(Error.StartFailed, "300 ms")
        handler.startTime = 10_000
        handler.createComponent(ComponentType.BacNetServer, config("A" to 2)).get()
        assertEquals(2, savedNumber())
        handler.startTime = 300
        events.clear()
        val updated = handler.updateComponent(ComponentType.BacNetServer, id, config("A" to 3, "Never" to "starts"))
        waitFor("start") { "start" in events }
        assertEquals(3, record().config.getInteger("A"))
        assertEquals(2, savedNumber())
        waitFor("end of the update") { updated.isComplete }
        handler.updateComponent(ComponentType.BacNetServer, id, config("A" to 4)).get()
        assertEquals(4, savedNumber())
        handler.updateComponent(ComponentType.BacNetServer, id, config("A" to 5, "Enabled" to false)).get()
        assertEquals(5, savedNumber())
    }

    @Test
    fun `a wrong update does not change the log level`() {
        fun level() = Logger.getLogger("${record().type}/$id").level
        listOf(ComponentType.MqttDriver to "Ssl", ComponentType.MqttLogger to "Ssl", ComponentType.MqttServer to "Websocket").forEach { (type, name) ->
            handler.createComponent(type, listener(freePort(), "LogLevel" to "WARNING")).get()
            assertEquals(Level.WARNING, level())
            handler.updateComponent(type, id, listener(freePort(), "LogLevel" to "OFF", name to "x")).fails(Error.InvalidConfig, "check")
            handler.updateComponent(type, id, listener(freePort(), "LogLevel" to "LOUD")).fails(Error.InvalidConfig, "LOUD")
            assertEquals(Level.WARNING, level()) { "$type" }
            handler.updateComponent(type, id, listener(freePort(), "LogLevel" to "FINE")).get()
            assertEquals(Level.FINE, level()) { "$type" }
            handler.deleteComponent(type, id).get()
        }
    }

    @Test
    fun `a disabled logger counts the values that are lost`() {
        val topic = Topic.parseTopic("opc/$id/node/i=1")
        vertx.eventBus().consumer<JsonObject>("Opc/$id/Subscribe") { it.reply(JsonObject().put("Ok", true)) }
        ServiceHandler(vertx, Logger.getAnonymousLogger()).registerService("Opc", id, "Opc/$id").get()
        val logging = JsonArray().add(JsonObject().put("Topic", topic.topicName))
        handler.createComponent(ComponentType.MqttLogger, listener(freePort(), "Topic" to "out", "Logging" to logging)).get()
        fun metrics() = record().component!!.metrics!!
        waitFor("subscription") {
            vertx.eventBus().publish(topic.topicName, DataPoint(topic, TopicValue(0)))
            metrics().valuesIn.get() > 0
        }
        handler.undeployComponent(ComponentType.MqttLogger, id).get()
        val count = metrics().valuesIn.get()
        assertEquals(count, metrics().valuesLost.get())
        assertTrue(handler.getMessages(ComponentType.MqttLogger, id, 0).any { "[$count] values of the memory queue" in it.message })
        handler.deployComponent(ComponentType.MqttLogger, id).get()
        assertEquals(count, metrics().valuesLost.get())
    }

    @Test
    fun `the messages of all classes of a component have no secrets`() {
        handler.createComponent(ComponentType.BacNetServer, config("Password" to "old-secret")).get()
        fun log(text: String) = ComponentLogger.getLogger("BacNetServerHelper", id).warning(text)
        log("first old-secret")
        handler.updateComponent(ComponentType.BacNetServer, id, config("Password" to "new-secret")).get()
        log("second new-secret")
        ComponentLogger.getLogger("BacNetServer", id).warning("third")
        ComponentLogger.getLogger("MqttServer", id).warning("of another component")
        fun messages(last: Int) = handler.getMessages(ComponentType.BacNetServer, id, last).map { it.message }
        assertEquals(listOf("first ***", "second ***", "third"), messages(0))
        assertEquals(listOf("second ***", "third"), messages(2))
        assertEquals("BacNetServerHelper/$id", handler.getMessages(ComponentType.BacNetServer, id, 0)[0].name)
        handler.deleteComponent(ComponentType.BacNetServer, id).get()
        handler.createComponent(ComponentType.BacNetServer, config()).get()
        assertEquals(emptyList<String>(), messages(0))
    }

    @Test
    fun `a component that is still stopping after its deletion belongs to the shutdown`() {
        handler.createComponent(ComponentType.BacNetServer, config()).get()
        val deleted = handler.deleteComponent(ComponentType.BacNetServer, id)
        assertFalse(exists())
        assertFalse(handler.isStopped())
        handler.stopComponents(Component.ComponentGroup.Server).get()
        assertTrue("stopped" in events)
        deleted.get()
        assertTrue(handler.isStopped())
        handler.createComponent(ComponentType.BacNetServer, config()).fails(Error.GatewayStopping, "stopping")
    }
}
