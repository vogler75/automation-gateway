package at.rocworks.gateway.core.mqtt

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.service.ComponentLogger
import at.rocworks.gateway.core.service.ServiceHandler
import at.rocworks.gateway.logger.MqttLogger
import io.netty.handler.codec.mqtt.MqttQoS
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.eventbus.Message
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.mqtt.MqttClient
import io.vertx.mqtt.MqttClientOptions
import io.vertx.mqtt.messages.MqttPublishMessage
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

/** Checks the acknowledgements in both directions, the test answers for the driver. */
class MqttServerQosTest {
    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val port = ServerSocket(0).use { it.localPort }
    private val driverTopic = Topic.parseTopic("opc/demo/node:value/i=1")
    private val slowTopic = Topic.parseTopic("opc/slow/node:value/i=1")
    private val writes = CopyOnWriteArrayList<String>()

    @BeforeEach
    fun start() {
        vertx.eventBus().consumer<JsonObject>("Opc/demo/Subscribe") {
            // Like a driver that gets the first value before it answers
            vertx.eventBus().publish(driverTopic.topicName, DataPoint(driverTopic, TopicValue(1)))
            vertx.setTimer(50) { _ -> it.reply(JsonObject().put("Ok", true)) }
        }
        vertx.eventBus().consumer<JsonObject>("Opc/demo/Unsubscribe") { it.reply(JsonObject().put("Ok", true)) }
        vertx.eventBus().consumer<JsonObject>("Opc/demo/Publish") {
            writes.add(it.body().getBuffer("Buffer")?.toString() ?: it.body().getJsonObject("Value").getValue("value").toString())
            it.reply(JsonObject().put("Ok", false)) // the acknowledgement does not depend on the result
        }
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

    private fun startServer(options: JsonObject = JsonObject()) {
        vertx.deployVerticle(MqttServer(JsonObject().put("Id", "qos").put("Host", "127.0.0.1").put("Port", port).mergeIn(options))).get()
    }

    private inner class Client(options: MqttClientOptions = MqttClientOptions()) {
        val messages = LinkedBlockingQueue<MqttPublishMessage>()
        val granted = LinkedBlockingQueue<List<Int>>()
        val unsubscribed = LinkedBlockingQueue<Int>()
        val completed = LinkedBlockingQueue<Int>()
        val events = CopyOnWriteArrayList<String>()
        val mqtt: MqttClient = MqttClient.create(vertx, options)

        init {
            mqtt.publishHandler { events.add("value"); messages.add(it) }
            mqtt.subscribeCompletionHandler { events.add("acknowledged"); granted.add(it.grantedQoSLevels()) }
            mqtt.unsubscribeCompletionHandler { unsubscribed.add(it) }
            mqtt.publishCompletionHandler { completed.add(it) }
            mqtt.connect(port, "127.0.0.1").get()
        }

        fun subscribe(topic: String, qos: Int): List<Int> {
            mqtt.subscribe(topic, qos).get()
            return granted.next()
        }

        fun publish(topic: String, value: Any, qos: Int): Int =
            mqtt.publish(topic, Buffer.buffer(value.toString()), MqttQoS.valueOf(qos), false, false).get()

        fun next(count: Int) = (1..count).map { messages.next().payload().toString() }
    }

    private fun texts(values: IntRange) = values.map { it.toString() }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun `every publish is acknowledged and delivered once`(qos: Int) {
        startServer()
        val subscriber = Client()
        subscriber.subscribe("plain/topic", 0)
        val publisher = Client(MqttClientOptions().setMaxInflightQueue(100))
        val ids = (1..30).map { publisher.publish("plain/topic", it, qos) }
        assertEquals(ids, ids.map { publisher.completed.next() })
        val driverIds = (1..30).map { publisher.publish(driverTopic.topicName, it, qos) }
        assertEquals(driverIds, driverIds.map { publisher.completed.next() })
        assertEquals(texts(1..30), subscriber.next(30))
        waitFor("writes") { writes.size >= 30 }
        subscriber.publish("plain/topic", "end", 0)
        assertEquals("end", subscriber.next(1).single())
        assertEquals(texts(1..30), writes)
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 1, 2])
    fun `the requested QoS is granted and used`(qos: Int) {
        startServer()
        val subscriber = Client()
        assertEquals(listOf(qos), subscriber.subscribe("plain/topic", qos))
        assertEquals(listOf(qos), subscriber.subscribe(driverTopic.topicName, qos))
        assertEquals(qos, subscriber.messages.next().qosLevel().value())
        val publisher = Client()
        (1..500).forEach { publisher.publish("plain/topic", it, 0) }
        val messages = (1..500).map { subscriber.messages.next() }
        assertEquals(texts(1..500), messages.map { it.payload().toString() })
        assertEquals(setOf(qos), messages.map { it.qosLevel().value() }.toSet())
        assertTrue(subscriber.mqtt.isConnected)
    }

    @Test
    fun `subscribing again replaces the QoS`() {
        startServer()
        val client = Client()
        listOf(0, 2, 1, 0).forEach { qos ->
            assertEquals(listOf(qos), client.subscribe("plain/topic", qos))
            client.publish("plain/topic", qos, 0)
            val message = client.messages.next()
            assertEquals(qos.toString(), message.payload().toString())
            assertEquals(qos, message.qosLevel().value())
        }
        assertEquals(0, client.messages.size)
    }

    @Test
    fun `each topic of a request gets its own result`() {
        startServer()
        val client = Client()
        client.mqtt.subscribe(linkedMapOf("opc/missing/node/i=1" to 1, driverTopic.topicName to 2, "\$SYS/test" to 0, "plain/topic" to 1)).get()
        assertEquals(listOf(0x80, 2, 0x80, 1), client.granted.next())
    }

    @Test
    fun `values are sent after the acknowledgement of the subscription`() {
        startServer()
        val client = Client()
        assertEquals(listOf(1), client.subscribe(driverTopic.topicName, 1))
        assertEquals("1", client.next(1).single())
        assertEquals(listOf("acknowledged", "value"), client.events)
    }

    /** A driver that publishes values at each subscription, the test decides when it answers. */
    private fun slowDriver(values: IntRange): LinkedBlockingQueue<Message<JsonObject>> {
        val requests = LinkedBlockingQueue<Message<JsonObject>>()
        vertx.eventBus().consumer<JsonObject>("Opc/slow/Subscribe") {
            values.forEach { value -> vertx.eventBus().publish(slowTopic.topicName, DataPoint(slowTopic, TopicValue(value))) }
            requests.add(it)
        }
        vertx.eventBus().consumer<JsonObject>("Opc/slow/Unsubscribe") { it.reply(JsonObject().put("Ok", true)) }
        return requests
    }

    @ParameterizedTest
    @CsvSource("0,100", "1,15", "2,15")
    fun `no value is lost when a driver sends many values before it answers`(qos: Int, count: Int) {
        val requests = slowDriver(1..count)
        startServer(JsonObject().put("MaxQueuedMessages", 10))
        val client = Client()
        client.mqtt.subscribe(slowTopic.topicName, qos).get()
        val messages = (1..count).map { client.messages.next() }
        assertEquals(texts(1..count), messages.map { it.payload().toString() })
        assertEquals(setOf(qos), messages.map { it.qosLevel().value() }.toSet())
        requests.next().reply(JsonObject().put("Ok", true))
        assertEquals(listOf(qos), client.granted.next())
        vertx.eventBus().publish(slowTopic.topicName, DataPoint(slowTopic, TopicValue("end")))
        assertEquals("end", client.next(1).single())
    }

    @Test
    fun `a request that is answered late does not restore an old QoS`() {
        val requests = slowDriver(IntRange.EMPTY)
        startServer()
        val client = Client()
        client.mqtt.subscribe(linkedMapOf(slowTopic.topicName to 0, "plain/topic" to 0)).get()
        assertEquals(listOf(2), client.subscribe("plain/topic", 2))
        client.publish("plain/topic", 1, 0)
        assertEquals(2, client.messages.next().qosLevel().value())
        requests.next().reply(JsonObject().put("Ok", true))
        assertEquals(listOf(0, 0), client.granted.next())
        client.publish("plain/topic", 2, 0)
        assertEquals(2, client.messages.next().qosLevel().value())
    }

    @Test
    fun `unsubscribe is always acknowledged`() {
        startServer()
        val client = Client()
        client.subscribe("plain/topic", 1)
        client.subscribe(driverTopic.topicName, 1)
        client.messages.next()
        listOf("plain/topic", driverTopic.topicName, "unknown/topic", "opc/missing/node/i=1", "\$SYS/test").forEach {
            assertEquals(client.mqtt.unsubscribe(it).get(), client.unsubscribed.next(), it)
        }
        client.subscribe("other/topic", 0)
        client.publish("plain/topic", 1, 0)
        client.publish("other/topic", 2, 0)
        assertEquals("2", client.next(1).single())
    }

    @Test
    fun `an MQTT 5 client gets reason codes and its receive maximum is respected`() {
        startServer(JsonObject().put("MaxInflightMessages", 100))
        val client = Client(MqttClientOptions().setAutoAck(false).apply { version = 5; receiveMaximum = 3 })
        val codes = LinkedBlockingQueue<List<Int>>()
        client.mqtt.unsubscribeCompletionMessageHandler { codes.add(it.reasonCodes().map { code -> code.toInt() }) }
        client.subscribe("plain/topic", 1)
        client.subscribe("end", 0)
        (1..10).forEach { client.publish("plain/topic", it, 0) }
        client.publish("end", "end", 0)
        val received = (1..4).map { client.messages.next() }
        assertEquals(listOf("1", "2", "3", "end"), received.map { it.payload().toString() })
        client.mqtt.unsubscribe(listOf("plain/topic", "unknown")).get()
        assertEquals(listOf(0, 0x11), codes.next())
    }

    @ParameterizedTest
    @ValueSource(strings = ["Opc/demo/Write", "opc/demo/write", "Log/db/ExecuteSQL", "vertx.discovery.announce", "Raw/Opc/demo/Write"])
    fun `a topic never reaches an internal address`(name: String) {
        startServer()
        val internal = CopyOnWriteArrayList<Any>()
        listOf(name, "Opc/demo/Write").distinct().forEach { address ->
            vertx.eventBus().consumer<Any>(address) { internal.add(it.body()); it.reply("internal") }
        }
        val client = Client()
        assertEquals(listOf(0), client.subscribe(name, 0))
        repeat(10) { assertEquals("internal", vertx.eventBus().request<String>(name, "request").get().body()) }
        client.publish(name, "from the client", 0)
        assertEquals("from the client", client.next(1).single())
        assertEquals(10, vertx.eventBus().request<String>(name, "last").get().body().let { internal.size - 1 })
        assertEquals(setOf<Any>("request", "last"), internal.toSet())
        assertEquals(0, client.messages.size)
    }

    @Test
    fun `a repeated message with QoS 2 is delivered once`() {
        startServer()
        val subscriber = Client()
        subscriber.subscribe("t", 0)
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 10_000
            fun send(vararg bytes: Int) = socket.getOutputStream().write(ByteArray(bytes.size) { bytes[it].toByte() })
            fun expect(vararg bytes: Int) =
                assertArrayEquals(ByteArray(bytes.size) { bytes[it].toByte() }, socket.getInputStream().readNBytes(bytes.size))
            fun publish(header: Int, value: Char) = send(header, 6, 0, 1, 't'.code, 0, 7, value.code)

            send(0x10, 13, 0, 4, 'M'.code, 'Q'.code, 'T'.code, 'T'.code, 4, 2, 0, 0, 0, 1, 'x'.code)
            expect(0x20, 2, 0, 0)
            publish(0x34, 'a')
            expect(0x50, 2, 0, 7)
            publish(0x3C, 'a') // DUP
            expect(0x50, 2, 0, 7)
            repeat(2) { // the client can also repeat the release
                send(0x62, 2, 0, 7)
                expect(0x70, 2, 0, 7)
            }
            publish(0x34, 'b') // a new message with the same ID
            expect(0x50, 2, 0, 7)
        }
        assertEquals(listOf("a", "b"), subscriber.next(2))
        subscriber.publish("t", "end", 0)
        assertEquals("end", subscriber.next(1).single())
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun `an invalid message is acknowledged and the connection stays`(qos: Int) {
        startServer()
        val client = Client()
        listOf("no json", "", "[1]", """{"value":1,"sourceTime":"yesterday"}""", """{"value":1,"sourceTimeMs":"x"}""").forEach {
            assertEquals(client.publish("opc/demo/node/i=1", it, qos), client.completed.next())
        }
        client.publish("opc/demo/node/i=1", """{"value":5}""", qos)
        client.completed.next()
        waitFor("write") { writes.isNotEmpty() }
        assertEquals(listOf("5"), writes)
        assertTrue(client.mqtt.isConnected)
    }

    @Test
    fun `messages are dropped when a client does not acknowledge`() {
        startServer(JsonObject().put("MaxInflightMessages", 5).put("MaxQueuedMessages", 10))
        val client = Client(MqttClientOptions().setAutoAck(false))
        client.subscribe("plain/topic", 1)
        client.subscribe("end", 0)
        (1..100).forEach { client.publish("plain/topic", it, 0) }
        client.publish("end", "end", 0)
        val first = (1..6).map { client.messages.next() }
        assertEquals(texts(1..5) + "end", first.map { it.payload().toString() })
        first.forEach { it.ack() }
        (6..15).forEach {
            val message = client.messages.next()
            assertEquals(it.toString(), message.payload().toString())
            message.ack()
        }
        fun warnings() = ComponentLogger.getMessages("MqttServer", "qos", 0).map { it.message }.filter { "slow" in it }
        waitFor("log") { warnings().size == 2 }
        assertTrue("[85]" in warnings().last()) { warnings().last() }
        client.publish("plain/topic", 101, 0)
        assertEquals("101", client.next(1).single())
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun `the MQTT logger can write to the server`(qos: Int) {
        ServiceHandler(vertx, Logger.getAnonymousLogger()).registerService("Opc", "demo", "Opc/demo").get()
        startServer()
        val subscriber = Client()
        subscriber.subscribe("out/demo/i=1", qos)
        val metrics = Client()
        assertEquals(listOf(1), metrics.subscribe("logger/test/metrics", 1))
        val topic = Topic.parseTopic("opc/demo/node/i=1")
        vertx.deployVerticle(MqttLogger(JsonObject()
            .put("Id", "test").put("Host", "127.0.0.1").put("Port", port).put("Qos", qos)
            .put("Topic", "out").put("Format", "Raw").put("AckTimeout", 2000)
            .put("Logging", JsonArray().add(JsonObject().put("Topic", topic.topicName))))).get()
        waitFor("subscription") { // repeats the first value until the logger has subscribed
            vertx.eventBus().publish(topic.topicName, DataPoint(topic, TopicValue(0)))
            subscriber.messages.poll(20, TimeUnit.MILLISECONDS) != null
        }
        (1..500).forEach { vertx.eventBus().publish(topic.topicName, DataPoint(topic, TopicValue(it))) }
        val values = generateSequence { subscriber.next(1).single() }.filter { it != "0" }.take(500).toList()
        assertEquals(texts(1..500), values)
        assertTrue(JsonObject(metrics.next(1).single()).containsKey("Output v/s"))
    }
}
