package at.rocworks.gateway.core.service

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.driver.DriverBase
import at.rocworks.gateway.core.driver.MonitoredItem
import at.rocworks.gateway.core.service.Component.ComponentType
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.eventbus.Message
import io.vertx.core.http.WebSocketConnectOptions
import io.vertx.core.json.JsonObject
import io.vertx.mqtt.MqttClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

/** A driver is stopped and started again while it has clients. */
class DriverRestartTest {
    private class Item(override val item: String) : MonitoredItem()

    private val current = ConcurrentHashMap<String, Int>() // the values of the device
    private val broken: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val requests = CopyOnWriteArrayList<String>()
    @Volatile private var held: Promise<Void>? = null // the device does not answer until then

    /** The device sends the current value after the subscription, like an OPC UA server or a retained message. */
    private inner class FakeDriver(config: JsonObject) : DriverBase(config) {
        private val topics: MutableSet<Topic> = ConcurrentHashMap.newKeySet() // GraphQL has another name for the same node
        override fun getType() = Topic.SystemType.Opc
        override fun getComponentGroup() = ComponentGroup.Driver
        override fun connect(): Future<Boolean> = Future.succeededFuture(true).onSuccess { connectionStatus.connected() }
        override fun disconnect(): Future<Boolean> = Future.succeededFuture(true)
        override fun subscribeTopics(topics: List<Topic>) = topics.associateWith { topic ->
            requests.add(topic.topicNode)
            this.topics.add(topic)
            val items = listOf<MonitoredItem>(Item(topic.topicNode))
            when {
                topic.topicNode in broken -> Future.failedFuture("unknown node")
                held != null -> held!!.future().map { items }
                else -> {
                    current[topic.topicNode]?.let { publishDataPoint(DataPoint(topic, TopicValue(it))) }
                    Future.succeededFuture(items)
                }
            }
        }
        fun change(node: String, value: Int) {
            current[node] = value
            topics.filter { it.topicNode == node }.forEach { publishDataPoint(DataPoint(it, TopicValue(value))) }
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

    enum class Restart { Enable, Update, Create }

    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val id = "restart" + System.nanoTime()
    private val handler = ComponentHandler(vertx, JsonObject()) { type, config ->
        if (type == ComponentType.OpcUaDriver) FakeDriver(config) else Component.defaultFactory(type, config)
    }
    private val webSockets = vertx.createWebSocketClient()
    private val topic = topic(1)

    private fun topic(number: Int) = Topic.parseTopic("opc/$id/node/i=$number")
    private fun config() = JsonObject().put("Id", id)
    private fun driver() = ComponentHandler.getAllComponents().single { it.id == id && it.type == ComponentType.OpcUaDriver }.component as FakeDriver
    private fun activeTopics() = driver().metrics.subscribedTopics!!()

    @AfterEach
    fun close() {
        // The list is shared by all handlers
        Future.join(ComponentHandler.getAllComponents().map { handler.deleteComponent(it.type, it.id) }).get()
        vertx.close().get()
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS)

    private fun waitFor(what: () -> String, condition: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: ${what()}" }
            Thread.sleep(5)
        }
    }

    private fun waitFor(what: String, condition: () -> Boolean) = waitFor({ what }, condition)

    private fun startServer(type: ComponentType): Int {
        val port = ServerSocket(0).use { it.localPort }
        handler.createComponent(type, config().put("Host", "127.0.0.1").put("Port", port).put("AuthEnabled", false)).get()
        return port
    }

    private fun mqttClient(port: Int, topic: Topic, values: MutableList<Int>): MqttClient {
        val client = MqttClient.create(vertx)
        client.publishHandler { values.add(it.payload().toJsonObject().getJsonObject("value").getInteger("value")) }
        client.connect(port, "127.0.0.1").get()
        client.subscribe(topic.topicName, 0).get()
        return client
    }

    private fun graphQLClient(port: Int, values: MutableList<Int>, vararg nodes: Int): () -> Unit {
        val options = WebSocketConnectOptions().setHost("127.0.0.1").setPort(port).setURI("/graphql").addSubProtocol("graphql-transport-ws")
        val socket = webSockets.connect(options).get()
        val nodeIds = nodes.joinToString(",") { "\"i=$it\"" }
        val query = """subscription { NodeValues(System: "$id", NodeIds: [$nodeIds]) { Value } }"""
        socket.textMessageHandler { text ->
            val message = JsonObject(text)
            when (message.getString("type")) {
                "connection_ack" -> socket.writeTextMessage(JsonObject().put("id", "1").put("type", "subscribe").put("payload", JsonObject().put("query", query)).encode())
                "next" -> values.add(message.getJsonObject("payload").getJsonObject("data").getJsonObject("NodeValues").getString("Value").toInt())
            }
        }
        socket.writeTextMessage("""{"type":"connection_init"}""").get()
        return { socket.close().get() }
    }

    private fun restart(type: Restart, whileStopped: () -> Unit = {}) {
        when (type) {
            Restart.Enable -> {
                handler.undeployComponent(ComponentType.OpcUaDriver, id).get()
                whileStopped()
                handler.deployComponent(ComponentType.OpcUaDriver, id).get()
            }
            Restart.Update -> handler.updateComponent(ComponentType.OpcUaDriver, id, config().put("New", true)).get()
            Restart.Create -> {
                handler.deleteComponent(ComponentType.OpcUaDriver, id).get()
                whileStopped()
                handler.createComponent(ComponentType.OpcUaDriver, config()).get()
            }
        }
    }

    @ParameterizedTest
    @EnumSource
    fun `all clients get each value of the new driver once`(type: Restart) {
        handler.createComponent(ComponentType.OpcUaDriver, config()).get()
        val mqttPort = startServer(ComponentType.MqttServer)
        val graphQLPort = startServer(ComponentType.GraphQLServer)
        val values = List(6) { CopyOnWriteArrayList<Int>() }
        current["i=1"] = 1
        repeat(2) { mqttClient(mqttPort, topic, values[it]) }
        repeat(2) { graphQLClient(graphQLPort, values[2 + it], 1) }
        // Like the servers for OPC UA and BACnet, and like a logger
        listOf(true, false).forEachIndexed { index, lastValues ->
            TopicSubscriber(vertx, Logger.getAnonymousLogger(), "subscriber$index", listOf(topic), SubscribeRetry(), lastValues = lastValues) {
                values[4 + index].add(it.value.value as Int)
            }.start()
        }
        waitFor({ "first value of $values" }) { values.take(5).all { it.size == 1 } }
        Thread.sleep(200)
        // The status of a driver can come twice
        ServiceHandler(vertx, Logger.getAnonymousLogger()).registerService("Opc", id, "Opc/$id").get()
        Thread.sleep(200)
        assertTrue(values.take(5).all { it.size == 1 }) { "$values" }
        repeat(3) { round ->
            values.forEach { it.clear() }
            current["i=1"] = 10 * round
            restart(type)
            waitFor({ "value of the new driver $values" }) { values.all { it.isNotEmpty() } }
            Thread.sleep(200)
            driver().change("i=1", 10 * round + 1)
            waitFor({ "next value $values" }) { values.all { it.size >= 2 } }
            Thread.sleep(50)
            values.forEachIndexed { index, it -> assertEquals(listOf(10 * round, 10 * round + 1), it) { "client $index" } }
        }
        assertEquals(4 * 2, requests.size) // one subscription on the device for each name
    }

    @Test
    fun `clients that leave are not subscribed again`() {
        handler.createComponent(ComponentType.OpcUaDriver, config()).get()
        val mqttPort = startServer(ComponentType.MqttServer)
        val graphQLPort = startServer(ComponentType.GraphQLServer)
        val values = List(4) { CopyOnWriteArrayList<Int>() }
        (1..5).forEach { current["i=$it"] = it }
        val leaving = mqttClient(mqttPort, topic(1), values[0])
        val unsubscribing = mqttClient(mqttPort, topic(2), values[1])
        val closeGraphQL = graphQLClient(graphQLPort, values[2], 3, 4)
        mqttClient(mqttPort, topic(5), values[3])
        waitFor("values") { values.map { it.size } == listOf(1, 1, 2, 1) }
        restart(Restart.Enable) {
            leaving.disconnect().get()
            unsubscribing.unsubscribe(topic(2).topicName).get()
            closeGraphQL()
            Thread.sleep(200)
            requests.clear()
        }
        waitFor("value") { values[3].size == 2 }
        Thread.sleep(200)
        assertEquals(listOf("i=5"), requests)
        assertEquals(1, activeTopics())
    }

    @Test
    fun `no client is left if it leaves while it is subscribed again`() {
        handler.createComponent(ComponentType.OpcUaDriver, config()).get()
        val client = mqttClient(startServer(ComponentType.MqttServer), topic, CopyOnWriteArrayList())
        waitFor("topic") { activeTopics() == 1 }
        val answer = Promise.promise<Void>().also { held = it }
        requests.clear()
        restart(Restart.Enable)
        waitFor("request") { requests.isNotEmpty() }
        client.disconnect().get()
        Thread.sleep(200)
        held = null
        answer.complete()
        Thread.sleep(200)
        assertEquals(0, activeTopics())
        // A forgotten client would keep the topic active
        mqttClient(ComponentHandler.getAllComponents().single { it.type == ComponentType.MqttServer }.config.getInteger("Port"), topic, CopyOnWriteArrayList()).also {
            waitFor("topic") { activeTopics() == 1 }
            it.disconnect().get()
        }
        waitFor("end of the topic") { activeTopics() == 0 }
    }

    @Test
    fun `topics that the new driver refuses are tried again until they work`() {
        val topics = (1..2).map(::topic)
        val values = CopyOnWriteArrayList<Any?>()
        handler.createComponent(ComponentType.OpcUaDriver, config()).get()
        val keeper = SubscriptionKeeper(vertx, Logger.getAnonymousLogger(), "client", SubscribeRetry(20, 40))
        topics.forEach {
            vertx.eventBus().consumer<DataPoint>(it.topicName) { message -> values.add(message.body().value.value) }
            keeper.add(it, Future.succeededFuture<Void>())
        }
        broken.add("i=1")
        restart(Restart.Update)
        waitFor("retries") { requests.count { it == "i=1" } >= 4 }
        assertEquals(1, requests.count { it == "i=2" })
        current["i=1"] = 7
        broken.clear()
        waitFor("value") { values.isNotEmpty() }
        val count = requests.size
        Thread.sleep(150)
        assertEquals(count, requests.size)
        assertEquals(listOf<Any?>(7), values)

        broken.add("i=1")
        restart(Restart.Enable)
        waitFor("retries") { requests.size > count + 4 }
        keeper.close()
        Thread.sleep(50)
        val closed = requests.size
        Thread.sleep(150)
        assertEquals(closed, requests.size)
    }

    @Test
    fun `an answer of the old driver that comes late is not enough`() {
        val answer = Promise.promise<Void>()
        handler.createComponent(ComponentType.OpcUaDriver, config()).get()
        val keeper = SubscriptionKeeper(vertx, Logger.getAnonymousLogger(), "client")
        keeper.add(topic, answer.future())
        restart(Restart.Enable)
        Thread.sleep(100)
        assertEquals(0, activeTopics())
        answer.complete()
        waitFor("subscription") { activeTopics() == 1 }
    }
}
