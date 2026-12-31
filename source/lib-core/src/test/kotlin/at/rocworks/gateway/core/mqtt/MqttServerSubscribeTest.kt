package at.rocworks.gateway.core.mqtt

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.eventbus.Message
import io.vertx.core.json.JsonObject
import io.vertx.mqtt.MqttClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Subscribes with an MQTT client, the test answers for the driver. */
class MqttServerSubscribeTest {
    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val port = ServerSocket(0).use { it.localPort }
    private val topic = Topic.parseTopic("opc/demo/node:value/i=1")

    private val requests = LinkedBlockingQueue<Message<JsonObject>>()
    private val unsubscribed = CopyOnWriteArrayList<String>()
    private val acknowledged = LinkedBlockingQueue<List<Int>>()
    private val values = CopyOnWriteArrayList<String>()
    private lateinit var client: MqttClient

    @BeforeEach
    fun start() {
        vertx.eventBus().consumer<JsonObject>("Opc/demo/Subscribe") { requests.add(it) }
        vertx.eventBus().consumer<JsonObject>("Opc/demo/Unsubscribe") {
            it.body().getJsonArray("Topics").forEach { topic -> unsubscribed.add((topic as JsonObject).getString("topicName")) }
            it.reply(JsonObject().put("Ok", true))
        }
        vertx.deployVerticle(MqttServer(JsonObject().put("Id", "test").put("Host", "127.0.0.1").put("Port", port))).get()
        client = MqttClient.create(vertx)
        client.subscribeCompletionHandler { acknowledged.add(it.grantedQoSLevels()) }
        client.publishHandler { values.add(it.payload().toString()) }
        client.connect(port, "127.0.0.1").get()
    }

    @AfterEach
    fun close() {
        vertx.close().get()
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)
    private fun <T> LinkedBlockingQueue<T>.next(): T = poll(10, TimeUnit.SECONDS) ?: error("Timeout")

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: $what" }
            Thread.sleep(5)
        }
    }

    private fun Message<JsonObject>.answer(ok: Boolean) = reply(JsonObject().put("Ok", ok))
    private fun publish(value: Int) = vertx.eventBus().publish(topic.topicName, DataPoint(topic, TopicValue(value)))

    @Test
    fun `the client gets the error and can try again`() {
        client.subscribe(topic.topicName, 0)
        requests.next().answer(false)
        assertEquals(listOf(0x80), acknowledged.next())
        client.subscribe(topic.topicName, 0)
        requests.next().answer(true)
        assertEquals(listOf(0), acknowledged.next())
        publish(1)
        waitFor("value") { values.isNotEmpty() }
        assertEquals(listOf("1"), values)
    }

    @Test
    fun `a second request waits for the result of the first one`() {
        client.subscribe(topic.topicName, 0)
        val request = requests.next()
        client.subscribe(topic.topicName, 0)
        assertEquals(null, acknowledged.poll(100, TimeUnit.MILLISECONDS))
        request.answer(false)
        repeat(2) { assertEquals(listOf(0x80), acknowledged.next()) }
        assertEquals(0, requests.size)
    }

    @Test
    fun `disconnecting while the driver is busy unsubscribes`() {
        client.subscribe(topic.topicName, 0)
        requests.next()
        client.disconnect().get()
        waitFor("unsubscribe") { unsubscribed == listOf(topic.topicName) }
    }

    @Test
    fun `unsubscribing while the driver is busy does not break the next request`() {
        client.subscribe(topic.topicName, 0)
        val first = requests.next()
        client.unsubscribe(topic.topicName)
        client.subscribe(topic.topicName, 0)
        val second = requests.next()
        first.answer(false)
        assertEquals(listOf(0x80), acknowledged.next())
        second.answer(true)
        assertEquals(listOf(0), acknowledged.next())
        publish(1)
        waitFor("value") { values.isNotEmpty() }
        assertEquals(listOf("1"), values)
    }
}
