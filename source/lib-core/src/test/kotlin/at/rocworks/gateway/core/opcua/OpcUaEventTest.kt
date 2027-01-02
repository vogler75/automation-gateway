package at.rocworks.gateway.core.opcua

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.LastValues
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.graphql.GraphQLServer
import at.rocworks.gateway.core.mqtt.MqttServer
import at.rocworks.gateway.core.service.SubscribeRetry
import at.rocworks.gateway.logger.JdbcLogger
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.http.HttpMethod
import io.vertx.core.http.WebSocketConnectOptions
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.mqtt.MqttClient
import io.netty.handler.codec.mqtt.MqttQoS
import org.eclipse.milo.opcua.stack.core.NodeIds
import org.eclipse.milo.opcua.stack.core.StatusCodes
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.ServerSocket
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

/** Events and alarms of a real OPC UA server, on their way to the clients of the gateway and back. */
class OpcUaEventTest {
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
    private val http = vertx.createHttpClient() // the clients close their connections when they are garbage collected
    private val webSockets = vertx.createWebSocketClient()
    private val ports = List(4) { ServerSocket(0) }.onEach { it.close() }.map { it.localPort }
    private val id = "opc" + System.nanoTime()
    private val time = Instant.parse("2026-01-31T12:00:00.123Z")
    private var server = startServer()
    private val driver = OpcUaDriver(
        JsonObject().put("Id", id).put("EndpointUrl", "opc.tcp://127.0.0.1:${ports[0]}").put("RequestTimeout", 2000).put("SubscriptionSamplingInterval", 50.0)
    ).also { it.subscribeRetry = SubscribeRetry(100, 200) }

    private val log = CopyOnWriteArrayList<String>()
    private val handler = object : Handler() {
        override fun publish(record: LogRecord) { log.add(record.message) }
        override fun flush() {}
        override fun close() {}
    }

    @BeforeEach
    fun start() {
        Logger.getLogger("").addHandler(handler)
        vertx.deployVerticle(driver).get()
    }

    @AfterEach
    fun close() {
        vertx.close().get()
        server.close()
        Logger.getLogger("").removeHandler(handler)
    }

    private fun startServer() = TestOpcUaServer(ports[0]).also {
        it.addArea("area")
        it.addFolder("silent")
        it.add("number", 1)
        it.start()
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

    private fun base64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())

    private fun request(operation: String, request: JsonObject): JsonObject = vertx.eventBus().request<JsonObject>("Opc/$id/$operation", request).get().body()

    private fun subscribeRequest(address: String, operation: String = "Subscribe") =
        request(operation, JsonObject().put("ClientId", "test").put("LastValues", true).put("Topic", Topic.parseTopic("opc/$id/$address").encodeToJson()))

    /** The events of the topic as JSON */
    private fun subscribe(address: String): LinkedBlockingQueue<JsonObject> {
        val events = LinkedBlockingQueue<JsonObject>()
        vertx.eventBus().consumer<DataPoint>("opc/$id/$address") { events.add(it.body().value.value as JsonObject) }
        assertEquals(true, subscribeRequest(address).getValue("Ok"))
        return events
    }

    private class Message(val topic: String, val payload: Buffer, val retained: Boolean) {
        val value: JsonObject get() = payload.toJsonObject().getJsonObject("value")
    }

    private fun startMqtt() =
        vertx.deployVerticle(MqttServer(JsonObject().put("Id", "test").put("Host", "127.0.0.1").put("Port", ports[1]))).get()

    private fun mqtt(address: String, qos: Int = 0): Pair<MqttClient, LinkedBlockingQueue<Message>> {
        val messages = LinkedBlockingQueue<Message>()
        val client = MqttClient.create(vertx)
        client.publishHandler { messages.add(Message(it.topicName(), it.payload(), it.isRetain)) }
        client.connect(ports[1], "127.0.0.1").get()
        client.subscribe("opc/$id/$address", qos).get()
        return Pair(client, messages)
    }

    private fun startGraphQL() =
        vertx.deployVerticle(GraphQLServer(JsonObject().put("Id", "test").put("Host", "127.0.0.1").put("Port", ports[2]).put("AuthEnabled", false))).get()

    private fun graphQL(query: String): JsonObject =
        http.request(HttpMethod.POST, ports[2], "127.0.0.1", "/graphql")
            .compose { it.putHeader("Content-Type", "application/json").send(JsonObject().put("query", query).encode()) }
            .compose { it.body() }.get().toJsonObject()

    private fun graphQLSubscribe(query: String): LinkedBlockingQueue<JsonObject> {
        val messages = LinkedBlockingQueue<JsonObject>()
        val options = WebSocketConnectOptions().setHost("127.0.0.1").setPort(ports[2]).setURI("/graphql").addSubProtocol("graphql-transport-ws")
        val socket = webSockets.connect(options).get()
        socket.textMessageHandler { text -> messages.add(JsonObject(text)) }
        socket.writeTextMessage("""{"type":"connection_init"}""").get()
        messages.next()
        socket.writeTextMessage(JsonObject().put("id", "1").put("type", "subscribe").put("payload", JsonObject().put("query", query)).encode()).get()
        return messages
    }

    private fun startLogger(address: String) =
        vertx.deployVerticle(JdbcLogger(JsonObject().put("Id", id).put("Url", "jdbc:hsqldb:mem:$id").put("SqlTableName", "history")
            .put("Logging", JsonArray().add(JsonObject().put("Topic", "opc/$id/$address"))))).get()

    /** The consumers are registered before the driver subscribes. */
    private fun waitForTopics(count: Int) = waitFor("subscriptions") { driver.metrics.subscribedTopics?.invoke() == count }

    /** Empty as long as the logger has not created the table. */
    private fun rows(): List<List<Any?>> = DriverManager.getConnection("jdbc:hsqldb:mem:$id").use { connection ->
        if (!connection.metaData.getTables(null, null, "HISTORY", null).use { it.next() }) return emptyList()
        connection.createStatement().use { statement ->
            val rows = statement.executeQuery("SELECT nodeid, address, sourcetime, numericvalue, stringvalue, status FROM history ORDER BY sourcetime")
            generateSequence { if (rows.next()) (1..6).map { if (it == 3) rows.getTimestamp(it).toInstant() else rows.getString(it) } else null }.toList()
        }
    }

    @Test
    fun `events reach MQTT, GraphQL and a logger as JSON`() {
        startMqtt()
        startGraphQL()
        val (_, json) = mqtt("event/ns=2;s=area")
        val (_, text) = mqtt("event:value/i=2253")
        val (_, path) = mqtt("EVENT/Objects/Test/area")
        val graphQL = graphQLSubscribe("""subscription { NodeEvents(System: "$id", NodeIds: ["ns=2;s=area"]) { NodeId Value DataType StatusCode SourceTime ServerTime } }""")
        startLogger("Event/ns=2;s=area")
        waitForTopics(5)

        server.fireEvents("area", listOf("a \"ü\""), time = time)
        val event = JsonObject("""{"EventId":"${base64("a \"ü\"")}","EventType":"i=2041","SourceNode":"ns=2;s=area","SourceName":"area",
            "Time":"2026-01-31T12:00:00.123Z","ReceiveTime":"2026-01-31T12:00:00.128Z","Message":"a \"ü\"","Severity":500}""")
        json.next().let {
            assertEquals("Opc/$id/Event/ns=2;s=area", it.topic)
            assertFalse(it.retained)
            assertEquals(event.encode(), it.value.getJsonObject("value").encode())
            assertEquals(listOf("Good", "2026-01-31T12:00:00.123Z", "2026-01-31T12:00:00.128Z"), listOf("statusCode", "sourceTime", "serverTime").map(it.value::getString))
        }
        text.next().let { assertEquals(listOf("Opc/$id/Event/i=2253", event.encode()), listOf(it.topic, it.payload.toString())) }
        path.next().let {
            assertEquals("Opc/$id/Event/Objects/Test/area", it.topic)
            assertEquals("ns=2;s=area", it.payload.toJsonObject().getJsonObject("topic").getString("topicNode"))
        }
        assertEquals(
            JsonObject().put("NodeId", "ns=2;s=area").put("Value", event.encode()).put("DataType", "JsonObject").put("StatusCode", "Good")
                .put("SourceTime", "2026-01-31T12:00:00.123Z").put("ServerTime", "2026-01-31T12:00:00.128Z"),
            graphQL.next().getJsonObject("payload").getJsonObject("data").getJsonObject("NodeEvents")
        )
        waitFor("row") { rows().isNotEmpty() }
        assertEquals(listOf(listOf("ns=2;s=area", "ns=2;s=area", time, null, event.encode(), "Good")), rows())

        // An event is never the current value of a new client
        val (_, second) = mqtt("event/ns=2;s=area")
        val lastValues = subscribeRequest("event/ns=2;s=area").getValue("LastValues") as LastValues
        assertEquals(emptyList<DataPoint>(), lastValues.values)
        server.fireEvents("area", listOf("b"))
        assertEquals(listOf<Any>("b", false), second.next().run { listOf(value.getJsonObject("value").getString("Message"), retained) })
    }

    @Test
    fun `a burst with the same time arrives completely and in order`() {
        startMqtt()
        val (_, messages) = mqtt("event/ns=2;s=area", MqttQoS.AT_LEAST_ONCE.value())
        startLogger("Event/ns=2;s=area")
        waitForTopics(2)

        val expected = (1..1000).map { "event $it" }
        server.fireEvents("area", expected, time = time)
        assertEquals(expected, expected.map { messages.next().value.getJsonObject("value").getString("Message") })
        waitFor("rows") { rows().size == 1000 }
        val rows = rows()
        assertEquals(expected, rows.map(::message))
        assertEquals((0L..999L).map { time.plusNanos(it * 1000) }, rows.map { it[2] })
        assertEquals(setOf(time.toString()), rows.map { JsonObject(it[4] as String).getString("Time") }.toSet())
    }

    private fun message(row: List<Any?>) = JsonObject(row[4] as String).getString("Message")

    private fun assertRefused(address: String, reason: String) {
        val reply = subscribeRequest(address)
        assertEquals(listOf<Any?>(false, reason), listOf(reply.getValue("Ok"), reply.getValue("Error")), address)
    }

    @Test
    fun `topics without events are refused with the reason`() {
        assertRefused("event/ns=2;s=number", "The node does not support events")
        assertRefused("event/ns=2;s=silent", "The node does not support events")
        assertRefused("event/ns=2;s=missing", "Bad_NodeIdUnknown")
        assertRefused("event/number", "Invalid node id")
        assertRefused("event/Objects/Test/missing", "No nodes found")
        assertRefused("event/Objects/Test/number", "No nodes found")
        assertRefused("event/Objects/Test/#", "Wildcards are not supported for events")
        assertRefused("event/Objects/+/area", "Wildcards are not supported for events")
        assertRefused("event/ns=2;s=area/#", "Wildcards are not supported for events")
        assertEquals(0, server.monitoredItems())
        startGraphQL()
        val error = graphQLSubscribe("""subscription { NodeEvents(System: "$id", NodeIds: ["ns=2;s=number"]) { Value } }""").next()
        assertEquals("error", error.getString("type"))
        assertTrue(error.encode().contains("The node does not support events")) { error.encode() }
    }

    @Test
    fun `events can't be written`() {
        startMqtt()
        val (client, messages) = mqtt("event/ns=2;s=area")
        client.publish("opc/$id/event:value/ns=2;s=number", Buffer.buffer("5"), MqttQoS.AT_MOST_ONCE, false, false).get()
        client.publish("opc/$id/event/ns=2;s=number", Buffer.buffer("""{"value":5}"""), MqttQoS.AT_MOST_ONCE, false, false).get()
        waitFor("log") { log.count { it.endsWith("Events can't be written") } == 2 }
        assertEquals(emptyList<Any>(), server.written)
        assertEquals(0, messages.size)
    }

    @Test
    fun `a server that refuses the fields of conditions still delivers events`() {
        server.refusedEventItems = 1
        val events = subscribe("event/ns=2;s=area")
        assertTrue(log.any { it.startsWith("The server refuses the fields of conditions for [opc/$id/event/ns=2;s=area]") && it.endsWith("Bad_InternalError") }) { "$log" }
        server.addAlarm("alarm", "area").setActive(true)
        assertEquals(setOf("EventId", "EventType", "SourceNode", "SourceName", "Time", "Message", "Severity"), events.next().fieldNames())
    }

    @Test
    fun `a driver subscribes to events on startup`() {
        val events = LinkedBlockingQueue<DataPoint>()
        vertx.eventBus().consumer<DataPoint>("Opc/start$id/event/ns=2;s=area") { events.add(it.body()) }
        vertx.deployVerticle(OpcUaDriver(JsonObject().put("Id", "start$id").put("EndpointUrl", "opc.tcp://127.0.0.1:${ports[0]}")
            .put("SubscribeOnStartup", JsonArray().add("event/ns=2;s=area")))).get()
        waitFor("subscription") { server.monitoredItems() == 1 }
        server.fireEvents("area", listOf("a"))
        assertEquals("a", (events.next().value.value as JsonObject).getString("Message"))
    }

    @Test
    fun `a new subscription gets the active alarms also from an older server`() {
        server.removeNode(NodeIds.ConditionType_ConditionRefresh2)
        server.addAlarm("alarm", "area").setActive(true)
        assertEquals("ns=2;s=alarm", subscribe("event/ns=2;s=area").next().getString("ConditionId"))
    }

    @Test
    fun `a burst of events that is too large for one message arrives completely`() {
        val events = subscribe("event/ns=2;s=area")
        val expected = (1..1000).map { "event $it ".padEnd(2500, 'x') }
        server.fireEvents("area", expected)
        assertEquals(expected, expected.map { events.next().getString("Message") })
    }

    @Test
    fun `active alarms are delivered after notifications are lost`() {
        val events = subscribe("event/ns=2;s=area")
        val alarm = server.addAlarm("alarm", "area")
        server.fireEvents("area", (1..3).map { "$it ".padEnd(500_000, 'x') }) // together with the alarm too large for a message
        alarm.setActive(true)
        // The client notices the loss with the next message.
        val sent = Thread { while (!Thread.interrupted()) try { server.fireEvents("area", listOf("later")); Thread.sleep(100) } catch (_: InterruptedException) { break } }
        sent.start()
        try {
            waitFor("log") { log.any { it.startsWith("Notifications of the server are lost") } }
            waitFor("alarm") { events.any { it.getString("ConditionId") == "ns=2;s=alarm" } }
        } finally {
            sent.interrupt()
            sent.join()
        }
    }

    @Test
    fun `a refresh that is still running is not started again with the method of older servers`() {
        val older = AtomicInteger()
        server.interceptMethod(NodeIds.ConditionType_ConditionRefresh) { older.incrementAndGet(); null }
        server.addAlarm("alarm", "area").setActive(true)

        val calls = AtomicInteger()
        server.interceptMethod(NodeIds.ConditionType_ConditionRefresh2) {
            when (calls.incrementAndGet()) {
                1 -> StatusCode(StatusCodes.Bad_RefreshInProgress)
                3 -> { Thread.sleep(2500); null } // longer than the timeout of the request
                else -> null
            }
        }

        // Another refresh is running, so the alarms have to be requested later
        assertEquals("ns=2;s=alarm", subscribe("event/ns=2;s=area").next().getString("ConditionId"))
        assertEquals(listOf(2, 0), listOf(calls.get(), older.get()))

        // The answer comes too late
        val events = subscribe("event/Objects/Test/area")
        assertEquals("ns=2;s=alarm", events.next().getString("ConditionId"))
        assertTrue(log.any { it.startsWith("The server can't send the current state of its conditions") && !it.contains("Bad_RefreshInProgress") }) { "$log" }
        assertNull(events.poll(300, TimeUnit.MILLISECONDS))
        assertEquals(listOf(3, 0), listOf(calls.get(), older.get()))
    }

    @Test
    fun `lost events are logged and delivered as an event`() {
        server.eventQueueSize = 5
        val events = subscribe("event/ns=2;s=area")
        server.fireEvents("area", (1..1000).map { "$it" })
        val received = generateSequence { events.next() }.takeWhile { it.getString("EventType") != NodeIds.EventQueueOverflowEventType.toParseableString() }.toList()
        assertEquals("1", received.first().getString("Message"))
        assertTrue(received.size < 1000)
        assertTrue(log.any { it.startsWith("The server has lost events of [opc/$id/event/ns=2;s=area]") }) { "$log" }
    }

    @Test
    fun `active alarms are delivered after a reconnect and nothing after unsubscribing`() {
        server.addAlarm("before", "area").setActive(true)
        val events = subscribe("event/ns=2;s=area")
        val active = events.next()
        assertEquals(listOf("ns=2;s=before", "before", """{"Id":true,"Text":"Active"}""", """{"Id":false,"Text":"Unacknowledged"}""", "Good"),
            listOf("ConditionId", "ConditionName", "ActiveState", "AckedState", "Quality").map { active.getValue(it).toString() })

        server.close()
        waitFor("connection loss") { !driver.connectionStatus.isConnected }
        server = startServer()
        server.addAlarm("during", "area").setActive(true)
        assertEquals("ns=2;s=during", generateSequence { events.next() }.first { it.containsKey("ConditionId") }.getString("ConditionId"))
        waitForTopics(1)
        server.fireEvents("area", listOf("after"))
        assertEquals("after", events.next().getString("Message"))

        assertEquals(true, subscribeRequest("event/ns=2;s=area", "Unsubscribe").getValue("Ok"))
        assertEquals(0, server.monitoredItems())
        server.fireEvents("area", listOf("unsubscribed"))
        assertNull(events.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `a refresh repeats the active alarms`() {
        startGraphQL()
        val refresh = """mutation { RefreshConditions(System: "$id") }"""
        fun error(response: JsonObject) = response.getJsonArray("errors").getJsonObject(0).getString("message")
        assertEquals("Refresh of the conditions failed: Bad_NothingToDo", error(graphQL(refresh)))

        driver.minRefreshInterval = 300
        val events = subscribe("event/ns=2;s=area")
        server.addAlarm("alarm", "area").setActive(true)
        val active = events.next()
        assertEquals("""{"data":{"RefreshConditions":true}}""", graphQL(refresh).encode())
        assertEquals(active.getString("EventId"), events.next().getString("EventId"))

        // The server asks for it, several times at once
        server.fireEvents("area", listOf("1", "2", "3"), NodeIds.RefreshRequiredEventType)
        assertEquals(active.getString("EventId"), events.next().getString("EventId"))
        assertNull(events.poll(600, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `alarms are acknowledged and confirmed`() {
        startGraphQL()
        val events = subscribe("event/ns=2;s=area")
        val alarm = server.addAlarm("alarm", "area")
        alarm.setActive(true)
        val eventId = events.next().getString("EventId")
        fun call(operation: String, eventId: String, condition: String = "ns=2;s=alarm", system: String = id, comment: String? = "by \"me\""): JsonObject {
            val argument = if (comment == null) "" else ", Comment: ${JsonArray().add(comment).encode().removeSurrounding("[", "]")}"
            return graphQL("""mutation { $operation(System: "$system", ConditionId: "$condition", EventId: "$eventId"$argument) }""")
        }
        fun assertFails(response: JsonObject, operation: String, reason: String) {
            assertEquals(JsonObject().put(operation, false), response.getJsonObject("data"))
            val message = response.getJsonArray("errors").getJsonObject(0).getString("message")
            assertTrue(message.contains(reason)) { message }
        }
        assertFails(call("AcknowledgeCondition", base64("unknown")), "AcknowledgeCondition", "Acknowledge of [ns=2;s=alarm] failed: Bad_EventIdUnknown")
        assertFails(call("AcknowledgeCondition", "?"), "AcknowledgeCondition", "not valid Base64")
        assertFails(call("AcknowledgeCondition", eventId, "alarm"), "AcknowledgeCondition", "Acknowledge of [alarm] failed: Invalid node id")
        assertFails(call("AcknowledgeCondition", eventId, "ns=2;s=number"), "AcknowledgeCondition", "Acknowledge of [ns=2;s=number] failed: Bad_")
        assertFails(call("AcknowledgeCondition", eventId, system = "missing"), "AcknowledgeCondition", "The driver [Opc/missing] does not exist")
        assertFalse(alarm.isAcked)

        assertEquals("""{"data":{"AcknowledgeCondition":true}}""", call("AcknowledgeCondition", eventId).encode())
        assertTrue(alarm.isAcked)
        val acked = generateSequence { events.next() }.first { it.getJsonObject("AckedState").getBoolean("Id") }
        assertEquals("by \"me\"", acked.getString("Comment"))
        assertFails(call("AcknowledgeCondition", eventId), "AcknowledgeCondition", "Bad_ConditionBranchAlreadyAcked")

        assertFalse(alarm.isConfirmed)
        assertEquals("""{"data":{"ConfirmCondition":true}}""", call("ConfirmCondition", acked.getString("EventId"), comment = null).encode())
        assertTrue(alarm.isConfirmed)
        assertFails(call("ConfirmCondition", acked.getString("EventId")), "ConfirmCondition", "Bad_ConditionBranchAlreadyConfirmed")

        server.close()
        waitFor("connection loss") { !driver.connectionStatus.isConnected }
        assertFails(call("AcknowledgeCondition", eventId), "AcknowledgeCondition", "Acknowledge of [ns=2;s=alarm] failed: not connected")
    }

    @Test
    fun `the OPC UA server shows the last event as text`() {
        vertx.deployVerticle(OpcUaServer(
            JsonObject().put("Id", "server").put("Port", ports[3])
                .put("BindAddresses", JsonArray().add("127.0.0.1")).put("EndpointAddresses", JsonArray().add("127.0.0.1"))
                .put("Topics", JsonArray().add(JsonObject().put("Topic", "opc/$id/event/ns=2;s=area")).add(JsonObject().put("Topic", "opc/$id/event/Objects/Test/area")))
        )).get()
        waitForTopics(2)
        server.fireEvents("area", listOf("a", "b"))
        vertx.deployVerticle(OpcUaDriver(JsonObject().put("Id", "client$id").put("EndpointUrl", "opc.tcp://127.0.0.1:${ports[3]}/server"))).get()
        fun call(operation: String, request: JsonObject) = vertx.eventBus().request<JsonObject>("Opc/client$id/$operation", request).get().body()
        listOf("Opc/$id/Event/ns=2;s=area", "Opc/$id/Event/Objects/Test/area").forEach { name ->
            waitFor("value") {
                val value = call("Read", JsonObject().put("NodeId", "ns=2;s=$name")).getJsonObject("Result").getValue("value")
                value is String && JsonObject(value).getString("Message") == "b"
            }
            val reply = call("Write", JsonObject().put("NodeId", "ns=2;s=$name").put("Value", "x"))
            assertTrue(reply.getString("Error").contains("Bad_NotWritable")) { reply.encode() }
        }
    }
}
