package at.rocworks.gateway.core.driver

import at.rocworks.gateway.core.data.BrowsePath
import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.EventBus
import at.rocworks.gateway.core.data.LastValueFilter
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.graphql.GraphQLServer
import at.rocworks.gateway.core.mqtt.MqttServer
import at.rocworks.gateway.core.service.SubscribeRetry
import at.rocworks.gateway.core.service.TopicSubscriber
import io.netty.handler.codec.mqtt.MqttProperties
import io.netty.handler.codec.mqtt.MqttQoS
import io.netty.handler.codec.mqtt.MqttSubscriptionOption
import io.netty.handler.codec.mqtt.MqttSubscriptionOption.RetainedHandlingPolicy
import io.netty.handler.codec.mqtt.MqttTopicSubscription
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.eventbus.Message
import io.vertx.core.http.WebSocketConnectOptions
import io.vertx.core.json.JsonObject
import io.vertx.mqtt.MqttClient
import io.vertx.mqtt.MqttClientOptions
import io.vertx.mqtt.messages.MqttPublishMessage
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.ServerSocket
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger
import kotlin.concurrent.thread

/** Subscribes with real MQTT and GraphQL clients, the test decides when the driver receives a value. */
class LastValueTest {
    private class Item(override val item: String) : MonitoredItem()

    private class FakeDriver(id: String) : DriverBase(JsonObject().put("Id", id)) {
        @Volatile var held: Promise<Void>? = null
        @Volatile var initialValue: Any? = null // sent at each subscription, like a device does
        val requests = CopyOnWriteArrayList<String>()

        override fun getType() = Topic.SystemType.Opc
        override fun getComponentGroup() = ComponentGroup.Driver
        override fun connect(): Future<Boolean> = Future.succeededFuture(true).onSuccess { connectionStatus.connected() }
        override fun disconnect(): Future<Boolean> = Future.succeededFuture(true)
        override fun shutdown() {}

        fun receive(topic: Topic, value: TopicValue) = publishDataPoint(DataPoint(topic, value))

        fun changeStatus(topic: Topic, status: String) = changeLastStatus(topic, status)

        fun reconnect(valuesFollow: Boolean) = context.runOnContext { resubscribe(valuesFollow) }

        override fun subscribeTopics(topics: List<Topic>) = topics.associateWith { topic ->
            requests.add(topic.topicName)
            initialValue?.let { receive(topic, TopicValue(it)) }
            (held?.future() ?: Future.succeededFuture()).map { listOf<MonitoredItem>(Item(topic.topicName)) }
        }

        override fun unsubscribeTopics(topics: List<Topic>, items: List<MonitoredItem>): Future<Boolean> = Future.succeededFuture(true)
        override fun publishTopic(topic: Topic, value: Buffer): Future<Boolean> = Future.succeededFuture(true)
        override fun publishTopic(topic: Topic, value: TopicValue): Future<Boolean> = Future.succeededFuture(true)
        override fun readServerInfo() = JsonObject()
        override fun readHandler(message: Message<JsonObject>) {}
        override fun writeHandler(message: Message<JsonObject>) {}
        override fun browseHandler(message: Message<JsonObject>) {}
        override fun schemaHandler(message: Message<JsonObject>) {}
    }

    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val webSockets = vertx.createWebSocketClient()
    private val id = "last" + System.nanoTime()
    private val driver = FakeDriver(id).also { vertx.deployVerticle(it).get() }
    private val mqttPort = ServerSocket(0).use { it.localPort }
    private val graphQLPort = ServerSocket(0).use { it.localPort }

    private val topic = Topic.parseTopic("Opc/$id/node:json/i=1") // as the GraphQL server writes it
    private val wildcard = Topic.parseTopic("Opc/$id/path/Objects/#")

    @AfterEach
    fun close() {
        vertx.close().get()
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)
    private fun <T> LinkedBlockingQueue<T>.next(): T = poll(10, TimeUnit.SECONDS) ?: error("Timeout")

    private fun startMqtt(options: JsonObject = JsonObject()) =
        vertx.deployVerticle(MqttServer(JsonObject().put("Id", "test").put("Host", "127.0.0.1").put("Port", mqttPort).mergeIn(options))).get()

    private fun startGraphQL(options: JsonObject = JsonObject()) =
        vertx.deployVerticle(GraphQLServer(
            JsonObject().put("Id", "test").put("Host", "127.0.0.1").put("Port", graphQLPort).put("AuthEnabled", false).mergeIn(options)
        )).get()

    private inner class Mqtt(options: MqttClientOptions = MqttClientOptions()) {
        val messages = LinkedBlockingQueue<MqttPublishMessage>()
        val events = CopyOnWriteArrayList<String>()
        private val granted = LinkedBlockingQueue<List<Int>>()
        val client: MqttClient = MqttClient.create(vertx, options)

        init {
            client.publishHandler { events.add("value"); messages.add(it) }
            client.subscribeCompletionHandler { events.add("acknowledged"); granted.add(it.grantedQoSLevels()) }
            client.connect(mqttPort, "127.0.0.1").get()
        }

        fun subscribe(vararg topics: Topic, qos: Int = 0) {
            client.subscribe(topics.associate { it.topicName to qos }).get()
            assertEquals(topics.map { qos }, granted.next())
        }

        fun subscribe(topic: Topic, handling: RetainedHandlingPolicy) {
            val request = MqttTopicSubscription(topic.topicName, MqttSubscriptionOption(MqttQoS.AT_MOST_ONCE, false, false, handling))
            client.subscribe(listOf(request), MqttProperties.NO_PROPERTIES).get()
            assertEquals(listOf(0), granted.next())
        }

        fun next(): JsonObject = messages.next().let { it.payload().toJsonObject().getJsonObject("value").put("retained", it.isRetain) }

        /** The value and the retained flag */
        fun nextValue() = next().let { Pair(it.getValue("value"), it.getBoolean("retained")) }

        /** Nothing else has arrived before the next live value. */
        fun expectOnly(live: Int) {
            driver.receive(topic, TopicValue(live))
            assertEquals(Pair<Any?, Boolean>(live, false), nextValue())
        }
    }

    private inner class GraphQL(query: String) {
        private val messages = LinkedBlockingQueue<JsonObject>()
        private val socket = webSockets.connect(
            WebSocketConnectOptions().setHost("127.0.0.1").setPort(graphQLPort).setURI("/graphql").addSubProtocol("graphql-transport-ws")
        ).get()

        init {
            socket.textMessageHandler { messages.add(JsonObject(it)) }
            socket.writeTextMessage("""{"type":"connection_init"}""").get()
            assertEquals("connection_ack", messages.next().getString("type"))
            val payload = JsonObject().put("query", "subscription { $query }")
            socket.writeTextMessage(JsonObject().put("id", "1").put("type", "subscribe").put("payload", payload).encode()).get()
        }

        fun next(): JsonObject {
            val message = messages.next()
            assertEquals("next", message.getString("type")) { message.encode() }
            return message.getJsonObject("payload").getJsonObject("data").single().value as JsonObject
        }

        fun nextValue(): String = next().getString("Value")
        fun isEmpty(ms: Long) = messages.poll(ms, TimeUnit.MILLISECONDS) == null
        fun close(): Future<Void> = socket.close()
    }

    private fun nodeValue(node: String = "i=1") = GraphQL("""NodeValue(System: "$id", NodeId: "$node") { NodeId Value StatusCode SourceTime ServerTime }""")

    private fun resolved(path: String) = wildcard.copy(topicNode = "ns=1;s=$path", browsePath = BrowsePath("Objects/$path"))

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: $what" }
            Thread.sleep(5)
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 1, 2])
    fun `a further MQTT client gets the last value with the retained flag after the acknowledgement`(qos: Int) {
        driver.initialValue = 1
        startMqtt()
        val first = Mqtt()
        first.subscribe(topic, qos = qos)
        assertEquals(Pair<Any?, Boolean>(1, false), first.nextValue())
        first.expectOnly(2)

        val second = Mqtt()
        second.subscribe(topic, qos = qos)
        assertEquals(Pair<Any?, Boolean>(2, true), second.nextValue())
        assertEquals(listOf("acknowledged", "value"), second.events)
        second.expectOnly(3)
        assertEquals(Pair<Any?, Boolean>(3, false), first.nextValue())
        assertEquals(1, driver.requests.size)
    }

    @Test
    fun `the value keeps its type and times`() {
        startMqtt()
        val format = Topic.parseTopic("Opc/$id/node:value/i=1")
        Mqtt().subscribe(topic, format)
        val value = TopicValue(Buffer.buffer("raw"), "Good_Clamped", Instant.ofEpochMilli(1000), Instant.ofEpochMilli(2000))
        driver.receive(topic, value)
        driver.receive(format, value)
        val client = Mqtt()
        client.subscribe(topic)
        assertEquals(value.encodeToJson().encode(), client.next().also { it.remove("retained") }.encode())
        client.subscribe(format)
        assertEquals("raw", client.messages.next().payload().toString())
    }

    @Test
    fun `a further GraphQL client gets the last value as first message`() {
        driver.initialValue = 1
        startGraphQL()
        val first = nodeValue()
        assertEquals("1", first.nextValue())
        driver.receive(topic, TopicValue(2))
        assertEquals("2", first.nextValue())
        val second = nodeValue()
        assertEquals("2", second.nextValue())
        driver.receive(topic, TopicValue(3))
        assertEquals("3", second.nextValue())
        assertEquals("3", first.nextValue())

        driver.initialValue = 7
        val both = GraphQL("""NodeValues(System: "$id", NodeIds: ["i=1", "i=2"]) { NodeId Value }""")
        assertEquals(mapOf("i=1" to "3", "i=2" to "7"), (1..2).map { both.next() }.associate { it.getString("NodeId") to it.getString("Value") })
        assertTrue(both.isEmpty(100))
    }

    @Test
    fun `a wildcard delivers the last value of each topic`() {
        startMqtt()
        val first = Mqtt()
        first.subscribe(wildcard)
        listOf("a", "b", "c", "a").forEachIndexed { index, name -> driver.receive(resolved(name), TopicValue(index)) }
        repeat(4) { assertFalse(first.messages.next().isRetain) }
        val second = Mqtt()
        second.subscribe(wildcard, qos = 1)
        val messages = (1..3).map { second.messages.next() }
        assertTrue(messages.all { it.isRetain })
        assertEquals(
            mapOf("Opc/$id/Path/Objects/a" to 3, "Opc/$id/Path/Objects/b" to 1, "Opc/$id/Path/Objects/c" to 2),
            messages.associate { it.topicName() to it.payload().toJsonObject().getJsonObject("value").getInteger("value") }
        )
    }

    @Test
    fun `the value is forgotten with the last client`() {
        startMqtt()
        startGraphQL()
        val mqtt = Mqtt()
        mqtt.subscribe(topic)
        mqtt.expectOnly(1)
        val graphQL = nodeValue()
        assertEquals("1", graphQL.nextValue())
        mqtt.client.unsubscribe(topic.topicName).get()
        val second = Mqtt()
        second.subscribe(topic)
        assertEquals(Pair<Any?, Boolean>(1, true), second.nextValue())
        second.client.disconnect().get()
        graphQL.close().get()
        waitFor("unsubscribe") { driver.metrics.subscribedTopics!!() == 0 }

        driver.receive(topic, TopicValue(2)) // too late
        mqtt.subscribe(topic)
        mqtt.expectOnly(3)
        assertEquals(2, driver.requests.size)
    }

    @Test
    fun `without a connection the status of a good value is uncertain`() {
        startMqtt()
        startGraphQL()
        val bad = Topic.parseTopic("Opc/$id/node:json/i=2")
        val empty = Topic.parseTopic("Opc/$id/node:json/i=3")
        Mqtt().subscribe(topic, bad, empty)
        val time = Instant.ofEpochMilli(1_000)
        driver.receive(topic, TopicValue(1, "Good", time, time))
        driver.receive(bad, TopicValue(2, "Bad_SensorFailure", time, time))
        driver.connectionStatus.disconnected("test")

        val client = Mqtt()
        client.subscribe(empty, topic, bad)
        val values = (1..2).map { client.next() }
        assertEquals(mapOf(1 to "Uncertain_LastUsableValue", 2 to "Bad_SensorFailure"), values.associate { it.getInteger("value") to it.getString("statusCode") })
        assertTrue(values.all { it.getString("sourceTime") == time.toString() && it.getString("serverTime") == time.toString() && it.getBoolean("retained") })
        val node = nodeValue().next()
        assertEquals("Uncertain_LastUsableValue", node.getString("StatusCode"))
        assertEquals(time.toString(), node.getString("SourceTime"))

        driver.connectionStatus.connected()
        val later = Mqtt()
        later.subscribe(topic)
        assertEquals("Good", later.next().getString("statusCode"))
        assertEquals("Good", client.next().getString("statusCode"))
        client.expectOnly(3)
    }

    @Test
    fun `clients that got an uncertain value get it again when the connection is back`() {
        startMqtt()
        startGraphQL()
        val format = Topic.parseTopic("Opc/$id/node:value/i=1")
        fun start(lastValues: Boolean) = LinkedBlockingQueue<String>().also { values ->
            TopicSubscriber(vertx, Logger.getAnonymousLogger(), "lastValues=$lastValues", listOf(topic), SubscribeRetry(), lastValues = lastValues) {
                values.add("${it.value.value} ${it.value.statusCode}")
            }.start()
        }
        val logger = start(false)
        waitFor("logger") { driver.requests.size == 1 }
        val first = Mqtt()
        first.subscribe(topic, format)
        val time = Instant.ofEpochMilli(1_000)
        driver.receive(topic, TopicValue(1, "Good", time, time))
        driver.receive(format, TopicValue(1))
        repeat(2) { first.messages.next() }
        assertEquals("1 Good", logger.next())
        driver.connectionStatus.disconnected("test")

        val client = Mqtt()
        client.subscribe(topic)
        assertEquals("Uncertain_LastUsableValue", client.next().getString("statusCode"))
        val raw = Mqtt()
        raw.subscribe(format)
        assertEquals("1", raw.messages.next().payload().toString())
        val node = nodeValue()
        assertEquals("Uncertain_LastUsableValue", node.next().getString("StatusCode"))
        val server = start(true)
        assertEquals("1 Uncertain_LastUsableValue", server.next())

        driver.connectionStatus.connected()
        val restored = client.next()
        assertEquals(listOf(1, "Good", time.toString(), false), listOf("value", "statusCode", "sourceTime", "retained").map { restored.getValue(it) })
        assertEquals("Good", node.next().getString("StatusCode"))
        assertEquals("1 Good", server.next())

        // Only once, and not for the others
        driver.connectionStatus.disconnected("test")
        driver.connectionStatus.connected()
        listOf(client, first).forEach { it.expectOnly(2) }
        assertEquals("2", node.nextValue())
        listOf(server, logger).forEach { assertEquals("2 ", it.next()) }
        driver.receive(format, TopicValue(3))
        assertEquals("3", raw.messages.next().payload().toString())
    }

    @Test
    fun `a newer value replaces an uncertain one`() {
        startMqtt()
        Mqtt().subscribe(topic)
        driver.receive(topic, TopicValue(1))
        driver.connectionStatus.disconnected("test")
        val client = Mqtt()
        client.subscribe(topic)
        assertEquals(Pair<Any?, Boolean>(1, true), client.nextValue())
        client.expectOnly(2)
        driver.connectionStatus.connected()
        client.expectOnly(3)
    }

    @Test
    fun `a status without a value changes the last value`() {
        startMqtt()
        Mqtt().subscribe(topic)
        driver.changeStatus(topic, "Bad") // there is no value yet
        driver.receive(topic, TopicValue(1))
        driver.changeStatus(topic, "Bad_CommunicationError")
        val second = Mqtt()
        second.subscribe(topic)
        second.next().let { assertEquals(listOf<Any?>(1, "Bad_CommunicationError"), listOf(it.getValue("value"), it.getString("statusCode"))) }
        driver.changeStatus(topic, "Good") // the value is empty now
        val third = Mqtt()
        third.subscribe(topic)
        third.expectOnly(2)
    }

    @Test
    fun `LastValueEnabled turns it off`() {
        val off = JsonObject().put("LastValueEnabled", false)
        startMqtt(off)
        startGraphQL(off)
        val first = Mqtt()
        first.subscribe(topic)
        first.expectOnly(1)
        val second = Mqtt()
        second.subscribe(topic)
        second.subscribe(topic)
        val graphQL = GraphQL("""NodeValues(System: "$id", NodeIds: ["i=1", "i=2"]) { Value }""")
        waitFor("request") { driver.requests.size == 2 } // of the second node, the first one was requested before it
        second.expectOnly(2)
        assertEquals("2", graphQL.nextValue())
    }

    @Test
    fun `subscribing again sends the value again`() {
        startMqtt()
        val client = Mqtt()
        client.subscribe(topic)
        client.expectOnly(1)
        repeat(2) { qos ->
            client.subscribe(topic, qos = qos)
            assertEquals(Pair<Any?, Boolean>(1, true), client.nextValue())
        }
        assertEquals(listOf("acknowledged", "value", "acknowledged", "value", "acknowledged", "value"), client.events)
        client.expectOnly(2)
        assertEquals(1, driver.requests.size)
    }

    @Test
    fun `an MQTT 5 client decides if it wants the value`() {
        startMqtt()
        Mqtt().subscribe(topic)
        driver.receive(topic, TopicValue(1))
        val client = Mqtt(MqttClientOptions().apply { version = 5 })
        client.subscribe(topic, RetainedHandlingPolicy.DONT_SEND_AT_SUBSCRIBE)
        client.expectOnly(2)
        client.subscribe(topic, RetainedHandlingPolicy.SEND_AT_SUBSCRIBE_IF_NOT_YET_EXISTS)
        client.expectOnly(3)
        client.subscribe(topic, RetainedHandlingPolicy.SEND_AT_SUBSCRIBE)
        assertEquals(Pair<Any?, Boolean>(3, true), client.nextValue())
        val other = Mqtt(MqttClientOptions().apply { version = 5 })
        other.subscribe(topic, RetainedHandlingPolicy.SEND_AT_SUBSCRIBE_IF_NOT_YET_EXISTS)
        assertEquals(Pair<Any?, Boolean>(3, true), other.nextValue())
    }

    @Test
    fun `a client that joins a pending subscription gets the value that came before`() {
        driver.held = Promise.promise()
        driver.initialValue = 1
        startMqtt()
        startGraphQL()
        val first = Mqtt()
        first.client.subscribe(topic.topicName, 0).get()
        waitFor("request") { driver.requests.size == 1 }
        val second = nodeValue()
        assertTrue(second.isEmpty(100))
        driver.held!!.complete()
        assertEquals("1", second.nextValue())
        assertEquals(Pair<Any?, Boolean>(1, false), first.nextValue())
        first.expectOnly(2)
        assertEquals("2", second.nextValue())
    }

    @Test
    fun `an old value is not sent after a newer one while another topic of the request is pending`() {
        startMqtt()
        val client = Mqtt()
        client.subscribe(topic)
        client.expectOnly(1)
        driver.held = Promise.promise()
        val slow = Topic.parseTopic("Opc/$id/node:json/i=2")
        client.client.subscribe(linkedMapOf(topic.topicName to 0, slow.topicName to 0)).get()
        waitFor("request") { driver.requests.size == 2 }
        Thread.sleep(50)
        client.expectOnly(2)
        driver.held!!.complete()
        waitFor("acknowledgement") { client.events.count { it == "acknowledged" } == 2 }
        client.expectOnly(3)
    }

    @Test
    fun `subscribing again while the first request is pending doesn't send the newest value first`() {
        startMqtt()
        EventBus(Logger.getAnonymousLogger()).requestSubscribeTopic(vertx, "first", topic).get()
        driver.receive(topic, TopicValue(1))
        driver.held = Promise.promise()
        val slow = Topic.parseTopic("Opc/$id/node:json/i=2")
        val client = Mqtt()
        client.client.subscribe(linkedMapOf(topic.topicName to 0, slow.topicName to 0)).get()
        waitFor("request") { driver.requests.size == 2 }
        Thread.sleep(50)
        driver.receive(topic, TopicValue(2))
        driver.receive(topic, TopicValue(3))
        Thread.sleep(50)
        client.client.subscribe(topic.topicName, 0).get()
        assertEquals(listOf<Any?>(1, 2, 3), (1..3).map { client.nextValue().first })
        driver.held!!.complete()
        waitFor("acknowledgement") { client.events.count { it == "acknowledged" } == 2 }
        client.expectOnly(4)
    }

    @Test
    fun `values of nodes that are gone after a reconnect are forgotten if the device sends all values again`() {
        startMqtt()
        Mqtt().subscribe(wildcard)
        driver.receive(resolved("a"), TopicValue(1))
        driver.receive(resolved("b"), TopicValue(2))
        driver.reconnect(valuesFollow = false)
        waitFor("resubscribe") { driver.requests.size == 2 }
        val kept = Mqtt()
        kept.subscribe(wildcard)
        assertEquals(setOf<Any?>(1, 2), (1..2).map { kept.nextValue().first }.toSet())

        driver.reconnect(valuesFollow = true)
        waitFor("resubscribe") { driver.requests.size == 3 }
        driver.receive(resolved("a"), TopicValue(3))
        val client = Mqtt()
        client.subscribe(wildcard)
        assertEquals(Pair<Any?, Boolean>(3, true), client.nextValue())
        driver.receive(resolved("b"), TopicValue(4))
        assertEquals(Pair<Any?, Boolean>(4, false), client.nextValue())
    }

    @Test
    fun `only components that want the last value get it`() {
        EventBus(Logger.getAnonymousLogger()).requestSubscribeTopic(vertx, "first", topic).get()
        driver.receive(topic, TopicValue(1))
        fun start(name: String, lastValues: Boolean) = LinkedBlockingQueue<Any?>().also { values ->
            TopicSubscriber(vertx, Logger.getAnonymousLogger(), name, listOf(topic), SubscribeRetry(), lastValues = lastValues) { values.add(it.value.value) }.start()
        }
        val server = start("server", true)
        val logger = start("logger", false)
        assertEquals(1, server.next())
        Thread.sleep(100)
        assertEquals(0, logger.size)
    }

    /** Each client has to see every number from its first one on, exactly once and in order. */
    @Test
    fun `no value is missing, repeated or older while clients subscribe at a high rate`() {
        startMqtt()
        startGraphQL()
        val bus = EventBus(Logger.getAnonymousLogger())
        bus.requestSubscribeTopic(vertx, "first", topic).get()
        val context = vertx.getOrCreateContext() // of the event bus clients
        val running = AtomicBoolean(true)
        val publisher = thread {
            var value = 0
            while (running.get()) {
                repeat(20) { driver.receive(topic, TopicValue(value++)) }
                // Not faster than the clients, a growing queue would only slow down the test
                CountDownLatch(1).let { latch ->
                    context.runOnContext { latch.countDown() }
                    latch.await(1, TimeUnit.SECONDS)
                }
                Thread.sleep(1)
            }
        }
        try {
            val starts = CopyOnWriteArrayList<Boolean>()
            fun subscribeGroup(group: Int) {
                val results = (1..300).map { number ->
                    val done = Promise.promise<List<Int>>()
                    context.runOnContext {
                        val values = ArrayList<Int>()
                        val filter = LastValueFilter()
                        fun add(value: DataPoint) {
                            values.add(value.value.value as Int)
                            if (values.size == 200) done.complete(values.toList())
                        }
                        val consumer = vertx.eventBus().consumer<DataPoint>(topic.topicName) { if (filter.received(it)) add(it.body()) }
                        done.future().onSuccess { consumer.unregister() }
                        bus.requestSubscribeTopic(vertx, "client$group-$number", topic, filter).onSuccess { last ->
                            starts.add(last.isNotEmpty())
                            last.forEach(::add)
                        }
                    }
                    done.future()
                }
                results.forEach { result -> result.get().let { assertEquals(List(it.size) { i -> it[0] + i }, it) } }
            }
            // It can happen that each client of a group gets a live value before its answer
            var group = 0
            do subscribeGroup(++group) while (group < 50 && starts.none { it })
            assertTrue(starts.any { it })

            repeat(10) {
                val mqtt = Mqtt()
                mqtt.subscribe(topic, qos = it % 2)
                val values = (1..100).map { mqtt.nextValue().first as Int }
                assertEquals(List(100) { i -> values[0] + i }, values)
                mqtt.client.disconnect().get()
                val graphQL = nodeValue()
                val texts = (1..100).map { graphQL.nextValue().toInt() }
                assertEquals(List(100) { i -> texts[0] + i }, texts)
                graphQL.close().get()
            }
        } finally {
            running.set(false)
            publisher.join()
        }
    }
}
