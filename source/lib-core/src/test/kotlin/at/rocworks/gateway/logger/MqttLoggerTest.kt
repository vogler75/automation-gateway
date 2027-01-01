package at.rocworks.gateway.logger

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.EventBus
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.service.ServiceHandler
import io.netty.handler.codec.mqtt.MqttConnectReturnCode
import io.netty.handler.codec.mqtt.MqttQoS
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.mqtt.MqttEndpoint
import io.vertx.mqtt.MqttServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger

class MqttLoggerTest {
    @TempDir
    lateinit var directory: File

    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val topic = Topic.parseTopic("opc/demo/node/i=1")
    private val subscriptions = AtomicInteger()
    private val broker = Broker()

    private inner class Broker {
        val messages = CopyOnWriteArrayList<String>()
        val connections = AtomicInteger()
        val rejected = AtomicInteger()
        @Volatile var available = true
        @Volatile var acknowledges = true
        @Volatile var ackDelay = 0L
        /** The connection is lost when this number of messages is reached */
        @Volatile var failAt = Int.MAX_VALUE
        /** The connection is closed instead of accepting a message, this number of times */
        val closings = AtomicInteger()
        @Volatile var maxPending = 0
        @Volatile var port = 0

        private val endpoints = CopyOnWriteArrayList<MqttEndpoint>()
        private val pending = AtomicInteger()

        /** Qos 2 messages which are not released, they survive a connection with a persistent session */
        val session = ConcurrentHashMap<Int, String>()

        fun listen(port: Int = 0) {
            this.port = MqttServer.create(vertx).endpointHandler(::connect).listen(port, "127.0.0.1").get().actualPort()
        }

        private fun connect(endpoint: MqttEndpoint) {
            if (!available) {
                rejected.incrementAndGet()
                endpoint.reject(MqttConnectReturnCode.CONNECTION_REFUSED_SERVER_UNAVAILABLE)
                return
            }
            if (endpoint.isCleanSession) session.clear()
            pending.set(0)
            endpoint.publishHandler { message ->
                if (endpoint !in endpoints) return@publishHandler
                if (closings.getAndUpdate { maxOf(it - 1, 0) } > 0) {
                    disconnect()
                    return@publishHandler
                }
                val id = message.messageId()
                val payload = message.payload().toString()
                maxPending = maxOf(maxPending, pending.incrementAndGet())
                when (message.qosLevel()) {
                    MqttQoS.AT_LEAST_ONCE -> { messages.add(payload); answer(endpoint) { it.publishAcknowledge(id) } }
                    MqttQoS.EXACTLY_ONCE -> { session.putIfAbsent(id, payload); answer(endpoint, done = false) { it.publishReceived(id) } }
                    else -> messages.add(payload)
                }
                if (messages.size + session.size >= failAt) {
                    failAt = Int.MAX_VALUE
                    fail()
                }
            }
            endpoint.publishReleaseHandler { id ->
                session.remove(id)?.let { messages.add(it) }
                answer(endpoint) { it.publishComplete(id) }
            }
            endpoints.add(endpoint)
            connections.incrementAndGet()
            endpoint.accept(false)
        }

        private fun answer(endpoint: MqttEndpoint, done: Boolean = true, send: (MqttEndpoint) -> Unit) {
            fun now() {
                if (!acknowledges || endpoint !in endpoints) return
                if (endpoint.isConnected) {
                    if (done) pending.decrementAndGet()
                    send(endpoint)
                }
            }
            if (ackDelay > 0) vertx.setTimer(ackDelay) { now() } else now()
        }

        /** Closes all connections and refuses new ones */
        fun fail() {
            available = false
            disconnect()
        }

        fun disconnect() {
            val open = endpoints.toList()
            endpoints.clear()
            open.forEach { it.close() }
        }
    }

    @BeforeEach
    fun driver() {
        vertx.eventBus().consumer<JsonObject>("Opc/demo/Subscribe") { subscriptions.incrementAndGet(); it.reply(JsonObject().put("Ok", true)) }
        vertx.eventBus().consumer<JsonObject>("Opc/demo/Unsubscribe") { it.reply(JsonObject().put("Ok", true)) }
        ServiceHandler(vertx, Logger.getAnonymousLogger()).registerService("Opc", "demo", "Opc/demo").get()
    }

    @AfterEach
    fun close() {
        vertx.close().get()
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "$what, messages: ${broker.messages.size}" }
            Thread.sleep(5)
        }
    }

    private fun logger(qos: Int, queueType: String = "MEMORY", options: JsonObject = JsonObject()) = MqttLogger(
        JsonObject()
            .put("Id", "test").put("Host", "127.0.0.1").put("Port", broker.port).put("Qos", qos)
            .put("Topic", "out").put("Format", "Raw").put("ReconnectInterval", 50)
            .put("WriteParameters", JsonObject().put("QueueType", queueType).put("DiskPath", directory.path)
                .put("QueueSize", if (queueType == "DISK") 4_000_000 else 10000))
            .put("Logging", JsonArray().add(JsonObject().put("Topic", topic.topicName)))
            .mergeIn(options)
    )

    private fun start(logger: MqttLogger): String {
        val before = subscriptions.get()
        val id = vertx.deployVerticle(logger).get()
        waitFor("subscription") { subscriptions.get() > before }
        return id
    }

    private fun publish(values: IntRange) = values.forEach { publish(it) }

    private fun publish(value: Any, source: Topic = topic) {
        vertx.eventBus().publish(topic.topicName, DataPoint(source, TopicValue(value)))
    }

    private fun texts(values: IntRange) = values.map { it.toString() }

    private fun waitForAll(values: IntRange) {
        val expected = texts(values).toSet()
        waitFor("values") { broker.messages.size >= expected.size && broker.messages.toSet() == expected }
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 1, 2])
    fun sendsABurstCompletelyAndInOrder(qos: Int) {
        broker.listen()
        start(logger(qos))
        publish(1..5000)
        waitForAll(1..5000)
        assertEquals(texts(1..5000), broker.messages.toList())
        assertEquals(1, broker.connections.get())
        if (qos > 0) assertTrue(broker.maxPending <= 20) { "unacknowledged messages: ${broker.maxPending}" }
    }

    @ParameterizedTest
    @CsvSource("1,MEMORY", "1,DISK", "2,MEMORY", "2,DISK")
    fun repeatsMessagesAfterAnOutage(qos: Int, queueType: String) {
        broker.listen()
        broker.failAt = 1500
        start(logger(qos, queueType))
        publish(1..4000)
        waitFor("connection attempts") { broker.rejected.get() > 1 }
        broker.available = true
        waitForAll(1..4000)
        assertEquals(texts(1..4000), broker.messages.distinct())
        // Only messages without an acknowledgement are repeated
        assertTrue(broker.messages.size <= 4000 + 20) { "messages: ${broker.messages.size}" }
    }

    @ParameterizedTest
    @CsvSource("0,MEMORY", "0,DISK", "1,MEMORY", "2,DISK")
    fun keepsValuesDuringRepeatedOutages(qos: Int, queueType: String) {
        broker.listen()
        start(logger(qos, queueType))
        repeat(4) { round ->
            publish(round * 200 + 1..round * 200 + 100)
            waitForAll(1..round * 200 + 100)
            val before = broker.rejected.get()
            broker.fail()
            waitFor("connection attempt") { broker.rejected.get() > before }
            publish(round * 200 + 101..round * 200 + 200)
            broker.available = true
            waitForAll(1..round * 200 + 200)
        }
        if (qos == 0) assertEquals(texts(1..800), broker.messages.toList())
    }

    @ParameterizedTest
    @CsvSource("0,MEMORY", "1,DISK", "2,MEMORY")
    fun startsWithoutABroker(qos: Int, queueType: String) {
        broker.port = ServerSocket(0).use { it.localPort }
        start(logger(qos, queueType))
        publish(1..3000)
        Thread.sleep(200)
        broker.listen(broker.port)
        waitForAll(1..3000)
        assertEquals(texts(1..3000), broker.messages.toList())
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun limitsTheMessagesWithoutAcknowledgement(qos: Int) {
        broker.listen()
        broker.ackDelay = 20
        start(logger(qos, options = JsonObject().put("MaxInflightMessages", 50)))
        publish(1..1000)
        waitForAll(1..1000)
        assertEquals(texts(1..1000), broker.messages.toList())
        assertEquals(50, broker.maxPending)
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun connectsAgainWhenAcknowledgementsAreMissing(qos: Int) {
        broker.listen()
        broker.acknowledges = false
        start(logger(qos, options = JsonObject().put("AckTimeout", 200)))
        publish(1..100)
        waitFor("new connection") { broker.connections.get() > 1 }
        broker.acknowledges = true
        waitForAll(1..100)
    }

    @Test
    fun connectsAgainWhenTheBrokerDoesNotAnswer() {
        val sockets = AtomicInteger()
        val silent = vertx.createNetServer().connectHandler { sockets.incrementAndGet() }.listen(0, "127.0.0.1").get()
        broker.port = silent.actualPort()
        start(logger(1, options = JsonObject().put("AckTimeout", 200)))
        publish(1..10)
        waitFor("second attempt") { sockets.get() > 1 }
        silent.close().get()
        broker.listen(broker.port)
        waitForAll(1..10)
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun skipsAMessageThatTheBrokerRefuses(qos: Int) {
        broker.listen()
        start(logger(qos))
        publish(1..50)
        publish("x".repeat(20000)) // the limit of the broker is 8 KB
        publish(51..100)
        waitForAll(1..100)
        assertEquals(texts(1..100), broker.messages.distinct())
        assertTrue(broker.connections.get() <= 10) { "connections: ${broker.connections}" }
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun refusedMessagesDoNotDelayOtherValues(qos: Int) {
        broker.listen()
        start(logger(qos, options = JsonObject().put("ReconnectInterval", 5000)))
        val time = System.nanoTime()
        repeat(20) { round ->
            publish(round * 20 + 1..round * 20 + 10)
            publish("x".repeat(20000 + round % 3))
            publish(round * 20 + 11..round * 20 + 20)
            Thread.sleep(100)
        }
        waitForAll(1..400)
        val duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - time)
        assertTrue(duration < 5000) { "duration: $duration ms" }
    }

    @Test
    fun connectsAtOnceAfterARefusedMessageWithQos0() {
        broker.listen()
        start(logger(0, options = JsonObject().put("ReconnectInterval", 10000)))
        repeat(5) { round ->
            publish("x".repeat(20000))
            waitFor("new connection") { broker.connections.get() == round + 2 }
            publish(round..round)
            waitForAll(0..round)
        }
    }

    @ParameterizedTest
    @CsvSource("1,1,false", "2,1,false", "1,20,false", "1,20,true")
    fun keepsMessagesWhenTheConnectionBreaksRepeatedly(qos: Int, count: Int, bulk: Boolean) {
        broker.listen()
        broker.closings.set(12)
        val options = JsonObject().put("BulkMessages", bulk).put("Format", if (bulk) "Json" else "Raw")
        start(logger(qos, options = options))
        publish(1..count)
        if (bulk) {
            waitFor("values") { broker.messages.sumOf { JsonArray(it).size() } >= count }
        } else {
            waitForAll(1..count)
        }
        assertEquals(0, broker.closings.get())
    }

    @Test
    fun skipsARefusedMessageWhenThereIsNoOther() {
        broker.listen()
        start(logger(1, options = JsonObject().put("AckTimeout", 500)))
        publish("x".repeat(20000))
        waitFor("connections") { broker.connections.get() > 5 }
        publish(1..10)
        waitForAll(1..10)
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun waitsLongerWhenAMessageNeedsMoreTimeThanTheTimeout(qos: Int) {
        broker.listen()
        broker.ackDelay = 200
        start(logger(qos, options = JsonObject().put("AckTimeout", 50)))
        publish(1..1)
        waitForAll(1..1)
        Thread.sleep(50)
        publish(2..2) // sent when the first block is finished
        waitForAll(1..2)
        val connections = broker.connections.get()
        assertTrue(connections in 2..12) { "connections: $connections" }
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 1, 2])
    fun skipsAnInvalidTopic(qos: Int) {
        broker.listen()
        start(logger(qos))
        publish(1..50)
        publish(1000, Topic.parseTopic("opc/demo/node/s=a+b"))
        publish(51..100)
        waitForAll(1..100)
        assertEquals(1, broker.connections.get())
    }

    @Test
    fun countsOnlyValuesThatWereSent() {
        val output = AtomicInteger()
        vertx.eventBus().consumer<Any>(EventBus.rawTopicAddress("logger/test/metrics")) { message ->
            val text = message.body().let { if (it is DataPoint) it.value.value.toString() else it.toString() }
            output.addAndGet(JsonObject(text).getInteger("Output v/s"))
        }
        broker.listen()
        broker.acknowledges = false
        start(logger(1, options = JsonObject().put("Format", "Json").put("BulkMessages", true).put("MaxMessageSizeKb", 1000)))
        publish(1..20)
        waitFor("message") { broker.messages.isNotEmpty() }
        Thread.sleep(1200)
        assertEquals(0, output.get())
        broker.fail()
        broker.acknowledges = true
        broker.available = true
        // The rate is calculated with the real length of the interval
        waitFor("metric") { output.get() >= 18 }
        assertTrue(output.get() <= 22) { "output: $output" }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun canBeStoppedWhileItWaits(connected: Boolean) {
        broker.listen()
        broker.acknowledges = false
        val id = start(logger(1, "DISK"))
        publish(1..100)
        waitFor("messages") { broker.messages.isNotEmpty() }
        if (!connected) {
            broker.fail()
            waitFor("connection attempt") { broker.rejected.get() > 0 }
        }
        val time = System.nanoTime()
        vertx.undeploy(id).get()
        val duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - time)
        assertTrue(duration < if (connected) 3000 else 1000) { "duration: $duration ms" }

        broker.messages.clear()
        broker.acknowledges = true
        broker.available = true
        start(logger(1, "DISK"))
        waitForAll(1..100)
        assertEquals(texts(1..100), broker.messages.toList())
    }

    @Test
    fun finishesTheBlockWhenItIsStopped() {
        broker.listen()
        broker.ackDelay = 20
        val id = start(logger(1, "DISK"))
        publish(1..500)
        waitFor("messages") { broker.messages.size >= 100 }
        vertx.undeploy(id).get()
        // A block that is not finished would be sent again
        start(logger(1, "DISK"))
        waitForAll(1..500)
        assertEquals(texts(1..500), broker.messages.toList())
    }

    @Test
    fun canBeStartedAgain() {
        broker.listen()
        val logger = logger(2)
        repeat(3) { round ->
            val id = start(logger)
            publish(round * 100 + 1..round * 100 + 100)
            waitForAll(1..round * 100 + 100)
            vertx.undeploy(id).get()
        }
        assertEquals(texts(1..300), broker.messages.toList())
    }

    @Test
    fun repeatsMessagesOfAPersistentSessionWithoutDuplicates() {
        broker.listen()
        broker.failAt = 500
        start(logger(2, options = JsonObject().put("ClientId", "test").put("CleanSession", false)))
        publish(1..1)
        waitForAll(1..1)
        // The first session is a clean one, the next ones are persistent
        broker.disconnect()
        waitFor("connection") { broker.connections.get() == 2 }
        publish(2..1000)
        waitFor("connection attempt") { broker.rejected.get() > 0 }
        broker.available = true
        waitForAll(1..1000)
        assertEquals(1000, broker.messages.size)
    }

    @Test
    fun messageIdsOfAnEarlierStartDoNotHideNewMessages() {
        val options = JsonObject().put("ClientId", "test").put("CleanSession", false)
        broker.listen()
        val id = start(logger(2, options = options))
        publish(1..1)
        waitForAll(1..1)
        broker.disconnect()
        waitFor("connection") { broker.connections.get() == 2 }
        broker.acknowledges = false
        publish(2..100)
        waitFor("messages") { broker.session.isNotEmpty() }
        vertx.undeploy(id).get()

        broker.messages.clear()
        broker.acknowledges = true
        start(logger(2, options = options))
        publish(1001..1100)
        waitForAll(1001..1100)
    }
}
