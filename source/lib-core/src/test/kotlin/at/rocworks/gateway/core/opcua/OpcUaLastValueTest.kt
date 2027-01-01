package at.rocworks.gateway.core.opcua

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.LastValues
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.graphql.GraphQLServer
import at.rocworks.gateway.core.mqtt.MqttServer
import at.rocworks.gateway.core.service.SubscribeRetry
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.http.WebSocketConnectOptions
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.mqtt.MqttClient
import org.eclipse.milo.opcua.stack.core.StatusCodes
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** An OPC UA server with values that don't change, and the clients of the gateway's own servers. */
class OpcUaLastValueTest {
    companion object {
        @TempDir
        @JvmStatic
        lateinit var directory: Path

        @BeforeAll
        @JvmStatic
        fun loadKeyStore() {
            KeyStoreLoader.keyStoreLoader = KeyStoreLoader().load(directory)
        }
    }

    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val ports = List(4) { ServerSocket(0) }.onEach { it.close() }.map { it.localPort }
    private val id = "opc" + System.nanoTime()
    private val webSockets = vertx.createWebSocketClient()
    private var device = startDevice()
    private val driver = startDriver(id, ports[0], "/")

    @AfterEach
    fun close() {
        vertx.close().get()
        device.close()
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS)
    private fun <T> LinkedBlockingQueue<T>.next(): T = poll(20, TimeUnit.SECONDS) ?: error("Timeout")

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: $what" }
            Thread.sleep(10)
        }
    }

    private fun startDevice(vararg omitted: String) = TestOpcUaServer(ports[0]).also {
        listOf("a", "b").forEachIndexed { index, name -> if (name !in omitted) it.add(name, index + 1) }
        it.start()
    }

    private fun startDriver(id: String, port: Int, path: String): OpcUaDriver {
        val driver = OpcUaDriver(
            JsonObject().put("Id", id).put("EndpointUrl", "opc.tcp://127.0.0.1:$port$path")
                .put("RequestTimeout", 2000).put("SubscriptionSamplingInterval", 50.0).put("UpdateEndpointUrl", true) // the device has another port behind the proxy
        )
        driver.subscribeRetry = SubscribeRetry(100, 200)
        vertx.deployVerticle(driver).get()
        return driver
    }

    /** Forwards connections to the device, until the network fails. */
    private inner class Proxy : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val sockets = CopyOnWriteArrayList<Socket>()
        val port = server.localPort
        @Volatile var failed = false
            set(value) {
                field = value
                if (value) sockets.forEach { it.close() }
            }

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) try {
                    val client = server.accept().also { sockets.add(it) }
                    if (failed) client.close()
                    else {
                        val target = Socket("127.0.0.1", ports[0]).also { sockets.add(it) }
                        forward(client, target)
                        forward(target, client)
                    }
                } catch (_: IOException) {
                }
            }
        }

        private fun forward(from: Socket, to: Socket) = thread(isDaemon = true) {
            try {
                from.getInputStream().transferTo(to.getOutputStream())
            } catch (_: IOException) {
            }
            from.close()
            to.close()
        }

        override fun close() {
            failed = true
            server.close()
        }
    }

    private fun startMqtt() =
        vertx.deployVerticle(MqttServer(JsonObject().put("Id", "test").put("Host", "127.0.0.1").put("Port", ports[1]))).get()

    private class Value(val topic: String, val value: Any?, val status: String, val retained: Boolean)

    private fun subscribe(address: String, id: String = this.id): LinkedBlockingQueue<Value> {
        val values = LinkedBlockingQueue<Value>()
        val client = MqttClient.create(vertx)
        client.publishHandler {
            val value = it.payload().toJsonObject().getJsonObject("value")
            values.add(Value(it.topicName().substringAfterLast('/'), value.getValue("value"), value.getString("statusCode"), it.isRetain))
        }
        client.connect(ports[1], "127.0.0.1").get()
        client.subscribe("opc/$id/$address", 0).get()
        return values
    }

    @Test
    fun `each client gets the current value once`() {
        startMqtt()
        vertx.deployVerticle(GraphQLServer(
            JsonObject().put("Id", "test").put("Host", "127.0.0.1").put("Port", ports[2]).put("AuthEnabled", false)
        )).get()
        val clients = (1..3).map { number ->
            subscribe("path/Objects/Test/+").also { values ->
                val received = (1..2).map { values.next() }
                assertEquals(mapOf<String, Any?>("a" to 1, "b" to 2), received.associate { it.topic to it.value })
                assertEquals(setOf("Good"), received.map { it.status }.toSet())
                assertEquals(setOf(number > 1), received.map { it.retained }.toSet())
            }
        }
        repeat(2) {
            val messages = LinkedBlockingQueue<JsonObject>()
            val options = WebSocketConnectOptions().setHost("127.0.0.1").setPort(ports[2]).setURI("/graphql").addSubProtocol("graphql-transport-ws")
            val socket = webSockets.connect(options).get()
            socket.textMessageHandler { text -> messages.add(JsonObject(text)) }
            socket.writeTextMessage("""{"type":"connection_init"}""").get()
            messages.next()
            val query = """subscription { NodeValue(System: "$id", NodeId: "ns=2;s=a") { Value StatusCode } }"""
            socket.writeTextMessage(JsonObject().put("id", "1").put("type", "subscribe").put("payload", JsonObject().put("query", query)).encode()).get()
            val value = messages.next().getJsonObject("payload").getJsonObject("data").getJsonObject("NodeValue")
            assertEquals("""{"Value":"1","StatusCode":"Good"}""", value.encode())
            assertNull(messages.poll(300, TimeUnit.MILLISECONDS))
        }
        assertEquals(3, device.monitoredItems())
        clients.forEach { assertEquals(0, it.size) }
        device.set("b", 5)
        clients.forEach { assertEquals(listOf<Any?>("b", 5, false), it.next().run { listOf(topic, value, retained) }) }
    }

    @Test
    fun `a client gets uncertain values while the server is down and nothing of nodes that are gone`() {
        startMqtt()
        val first = subscribe("path/Objects/Test/+")
        repeat(2) { first.next() }
        device.close()
        waitFor("connection loss") { !driver.connectionStatus.isConnected }
        val second = subscribe("path/Objects/Test/+")
        assertEquals(setOf("a", "b"), (1..2).map { second.next() }.onEach { assertEquals("Uncertain_LastUsableValue", it.status) }.map { it.topic }.toSet())

        device = startDevice("b")
        device.set("a", 7)
        listOf(first, second).forEach { assertEquals(listOf<Any?>("a", 7, "Good"), it.next().run { listOf(topic, value, status) }) }
        val third = subscribe("path/Objects/Test/+")
        assertEquals(listOf<Any?>("a", 7, "Good"), third.next().run { listOf(topic, value, status) })
        assertNull(third.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `an uncertain value is good again after a network failure that the subscription survives`() {
        startMqtt()
        Proxy().use { proxy ->
            val driver = startDriver("proxy", proxy.port, "/")
            val first = subscribe("node/ns=2;s=a", "proxy")
            assertEquals("Good", first.next().status)
            proxy.failed = true
            waitFor("connection loss") { !driver.connectionStatus.isConnected }
            val second = subscribe("node/ns=2;s=a", "proxy")
            assertEquals("Uncertain_LastUsableValue", second.next().status)
            proxy.failed = false
            assertEquals(listOf<Any?>(1, "Good", false), second.next().run { listOf(value, status, retained) })
            device.set("a", 5)
            listOf(first, second).forEach { assertEquals(listOf<Any?>(5, "Good"), it.next().run { listOf(value, status) }) }
        }
    }

    @Test
    fun `a new client sees that a node is bad`() {
        startMqtt()
        val first = subscribe("node/ns=2;s=a")
        first.next()
        device.setBad("a", StatusCodes.Bad_CommunicationError)
        waitFor("status") {
            val topic = Topic.parseTopic("opc/$id/node/ns=2;s=a")
            val request = JsonObject().put("Topic", topic.encodeToJson())
            val values = vertx.eventBus().request<JsonObject>("Opc/$id/LastValues", request).get().body().getValue("LastValues") as LastValues
            values.values.single().value.statusCode != "Good"
        }
        assertEquals(listOf<Any?>(1, "Bad_CommunicationError"), subscribe("node/ns=2;s=a").next().run { listOf(value, status) })
        device.set("a", 1)
        assertEquals(listOf<Any?>(1, "Good"), first.next().run { listOf(value, status) })
    }

    @Test
    fun `the OPC UA server shows values of topics that others use already`() {
        startMqtt()
        val first = subscribe("node/ns=2;s=a")
        first.next()
        val topic = "opc/$id/node/ns=2;s=a"
        fun readFromServer(port: Int): JsonObject {
            val server = OpcUaServer(
                JsonObject().put("Id", "server$port").put("Port", port)
                    .put("BindAddresses", JsonArray().add("127.0.0.1")).put("EndpointAddresses", JsonArray().add("127.0.0.1"))
                    .put("Topics", JsonArray().add(JsonObject().put("Topic", topic)))
            )
            vertx.deployVerticle(server).get()
            startDriver("client$port", port, "/server")
            var value = JsonObject()
            waitFor("node") {
                val request = JsonObject().put("NodeId", "ns=2;s=Opc/$id/Node/ns=2;s=a")
                value = vertx.eventBus().request<JsonObject>("Opc/client$port/Read", request).get().body().getJsonObject("Result")
                value.getValue("value") != null
            }
            return value
        }
        readFromServer(ports[2]).let { assertEquals(listOf<Any?>(1, "Good"), listOf(it.getValue("value"), it.getString("statusCode"))) }
        device.close()
        waitFor("connection loss") { !driver.connectionStatus.isConnected }
        readFromServer(ports[3]).let { assertEquals(listOf<Any?>(1, "Uncertain_LastUsableValue"), listOf(it.getValue("value"), it.getString("statusCode"))) }
    }
}
