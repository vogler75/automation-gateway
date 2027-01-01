package at.rocworks.gateway.core.mqtt

import at.rocworks.gateway.core.service.ConnectionStatus.State
import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.service.ComponentLogger
import at.rocworks.gateway.core.service.SubscribeRetry
import io.netty.handler.codec.mqtt.MqttQoS
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonObject
import io.vertx.mqtt.MqttClient
import io.vertx.mqtt.MqttEndpoint
import io.vertx.mqtt.MqttServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.logging.Level

/** Runs the driver against a broker that can refuse subscriptions or not answer them. */
class MqttDriverTest {
    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val id = "mqtt" + System.nanoTime()

    private val refused: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val silent: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val closing: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val requests = CopyOnWriteArrayList<String>()
    private val active: MutableSet<String> = ConcurrentHashMap.newKeySet() // of the current connection
    @Volatile private var connection: MqttEndpoint? = null

    @AfterEach
    fun close() {
        vertx.close().get()
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: $what" }
            Thread.sleep(5)
        }
    }

    private fun startBroker(port: Int = 0): MqttServer = MqttServer.create(vertx).endpointHandler { endpoint ->
        active.clear()
        endpoint.subscribeHandler { message ->
            val names = message.topicSubscriptions().map { it.topicName() }
            requests.addAll(names)
            if (names.any { it in closing }) return@subscribeHandler endpoint.close()
            if (names.any { it in silent }) return@subscribeHandler
            active.addAll(names - refused)
            endpoint.subscribeAcknowledge(message.messageId(), names.map { if (it in refused) MqttQoS.FAILURE else MqttQoS.AT_MOST_ONCE })
        }
        endpoint.unsubscribeHandler { active.removeAll(it.topics().toSet()) }
        endpoint.accept(false)
        connection = endpoint
    }.exceptionHandler { }.listen(port, "127.0.0.1").get()

    private lateinit var driver: MqttDriver

    private fun start(timeout: Long = 5000): MqttServer {
        val broker = startBroker()
        driver = MqttDriver(
            JsonObject().put("Id", id).put("Host", "127.0.0.1").put("Port", broker.actualPort())
                .put("Format", "Raw").put("ReconnectInterval", 50)
        )
        driver.subscribeRetry = SubscribeRetry(50, 100)
        driver.subscribeTimeout = timeout
        vertx.deployVerticle(driver).get()
        return broker
    }

    private fun send(operation: String, path: String, client: String, format: String = ""): JsonObject {
        val topic = Topic.parseTopic("mqtt/$id/path$format/$path")
        val request = JsonObject().put("ClientId", client).put("Topic", topic.encodeToJson())
        return vertx.eventBus().request<JsonObject>("Mqtt/$id/$operation", request).get().body()
    }

    private fun subscribe(path: String, client: String = "client", format: String = "") =
        send("Subscribe", path, client, format).getBoolean("Ok")

    private fun collect(path: String, format: String = ""): List<String> {
        val values = CopyOnWriteArrayList<String>()
        vertx.eventBus().consumer<DataPoint>("mqtt/$id/path$format/$path") { values.add(it.body().value.valueAsString()) }
        return values
    }

    private fun publish(path: String, value: String) =
        connection!!.publish(path, Buffer.buffer(value), MqttQoS.AT_MOST_ONCE, false, false).get()

    private fun messages(level: Level, text: String) = ComponentLogger.getMessages("MqttDriver", id, 0)
        .filter { it.level == level }.map { it.message }.filter { it.contains(text) }

    @Test
    fun `a topic that the broker refuses is an error for each client`() {
        refused.add("a")
        start()
        val values = collect("a")
        assertEquals("Refused by the broker", send("Subscribe", "a", "first").getString("Error"))
        assertFalse(subscribe("a", "second"))
        assertTrue(subscribe("b"))
        refused.clear()
        assertTrue(subscribe("a", "second"))
        publish("a", "1")
        waitFor("value") { values == listOf("1") }
        assertEquals(listOf("a", "a", "b", "a"), requests)
    }

    @Test
    fun `an invalid filter is an error and does not disturb the others`() {
        start()
        val values = collect("b")
        assertTrue(subscribe("b"))
        assertFalse(subscribe("a#"))
        publish("b", "1")
        waitFor("value") { values == listOf("1") }
    }

    @Test
    fun `refused topics are tried again after reconnects`() {
        start()
        listOf("a", "b").forEach { assertTrue(subscribe(it)) }
        refused.add("a")
        repeat(2) {
            requests.clear()
            connection!!.close()
            waitFor("retries") { requests.count { it == "a" } >= 3 }
            assertEquals(1, requests.count { it == "b" })
        }
        val values = collect("a")
        refused.clear()
        waitFor("topic") { active == setOf("a", "b") }
        publish("a", "1")
        waitFor("value") { values == listOf("1") }
        waitFor("message") { messages(Level.INFO, "works again").isNotEmpty() }
        assertEquals(1, messages(Level.WARNING, "Can't subscribe").size)
    }

    @Test
    fun `no answer is an error`() {
        silent.add("a")
        start(timeout = 100)
        assertEquals("No answer from the broker", send("Subscribe", "a", "client").getString("Error"))
        silent.clear()
        assertTrue(subscribe("a"))
    }

    @Test
    fun `a filter for which the broker closes the connection does not stop the others`() {
        start()
        assertTrue(subscribe("b"))
        closing.add("a")
        requests.clear()
        assertEquals("Connection closed", send("Subscribe", "a", "client").getString("Error"))
        waitFor("reconnect") { requests == listOf("a", "b") }
        waitFor("subscription") { active == setOf("b") }
    }

    @Test
    fun `a topic that is requested while the broker is down is subscribed after the reconnect`() {
        val broker = start()
        val port = broker.actualPort()
        connection!!.close()
        broker.close().get()
        waitFor("connection loss") { messages(Level.INFO, "Mqtt client connect [false]").isNotEmpty() }
        assertTrue(subscribe("a"))
        startBroker(port)
        waitFor("subscription") { active == setOf("a") }
    }

    @Test
    fun `formats of the same path share the filter of the broker`() {
        start()
        val values = collect("a", ":value")
        assertTrue(subscribe("a"))
        assertTrue(subscribe("a", format = ":value"))
        assertTrue(send("Unsubscribe", "a", "client").getBoolean("Ok"))
        publish("a", "1")
        waitFor("value") { values == listOf("1") }
        assertEquals(setOf("a"), active)
        assertTrue(send("Unsubscribe", "a", "client", ":value").getBoolean("Ok"))
        waitFor("unsubscribe") { active.isEmpty() }
    }

    @Test
    fun `the connection state follows the broker`() {
        var broker = start()
        assertEquals(State.Connected, driver.connectionStatus.current.state)
        assertTrue(subscribe("a"))
        publish("a", "1")
        waitFor("value") { driver.metrics.valuesIn.get() == 1L }
        repeat(2) {
            val port = broker.actualPort()
            broker.close().get() // closes the connections too
            waitFor("connection loss") { driver.connectionStatus.current.state == State.Disconnected }
            waitFor("failed attempt") { driver.connectionStatus.current.lastError!!.contains("refused") }
            broker = startBroker(port)
            waitFor("connection") { driver.connectionStatus.isConnected }
        }
        waitFor("subscription") { "a" in active }
        assertEquals(1, driver.metrics.subscribedTopics!!())
        vertx.undeploy(driver.deploymentID()).get()
        Thread.sleep(200)
        assertEquals(State.Stopped, driver.connectionStatus.current.state)
    }

    @Test
    fun `the end of an older connection does not disturb the new one`() {
        start()
        val old = connection!!
        vertx.deployVerticle(driver).get()
        waitFor("new connection") { connection !== old }
        val current = connection
        old.close() // as a broker does when the same client connects again
        Thread.sleep(300)
        assertEquals(State.Connected, driver.connectionStatus.current.state)
        assertTrue(connection === current)
    }

    @Test
    fun `further clients get the last value, also after a reconnect`() {
        start()
        val port = ServerSocket(0).use { it.localPort }
        vertx.deployVerticle(at.rocworks.gateway.core.mqtt.MqttServer(JsonObject().put("Id", "test").put("Host", "127.0.0.1").put("Port", port))).get()
        fun client(path: String): LinkedBlockingQueue<String> {
            val values = LinkedBlockingQueue<String>()
            val client = MqttClient.create(vertx)
            client.publishHandler { values.add("${it.topicName().substringAfterLast('/')}=${it.payload()} ${it.isRetain}") }
            client.connect(port, "127.0.0.1").get()
            client.subscribe("mqtt/$id/path:value/$path", 0).get()
            return values
        }
        fun LinkedBlockingQueue<String>.next(count: Int) = (1..count).map { poll(10, TimeUnit.SECONDS) }.toSet()

        val first = client("x/#")
        waitFor("subscription") { "x/#" in active }
        // The broker sends its retained message only for the first client
        connection!!.publish("x/a", Buffer.buffer("1"), MqttQoS.AT_MOST_ONCE, false, true).get()
        assertEquals(setOf("a=1 false"), first.next(1))
        publish("x/b", "2")
        assertEquals(setOf("b=2 false"), first.next(1))
        assertEquals(setOf("a=1 true", "b=2 true"), client("x/#").next(2))

        requests.clear()
        connection!!.close()
        waitFor("reconnect") { requests == listOf("x/#") }
        val later = client("x/#")
        assertEquals(setOf("a=1 true", "b=2 true"), later.next(2))
        publish("x/a", "3")
        assertEquals(setOf("a=3 false"), later.next(1))
        assertEquals(setOf("a=3 false"), first.next(1))
    }
}
