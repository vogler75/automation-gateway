package at.rocworks.gateway.core.opcua

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.graphql.GraphQLServer
import at.rocworks.gateway.core.logger.LoggerBase
import at.rocworks.gateway.core.mqtt.MqttServer
import at.rocworks.gateway.core.service.SubscribeRetry
import at.rocworks.gateway.logger.JdbcLogger
import at.rocworks.gateway.logger.MqttLogger
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.http.HttpMethod
import io.vertx.core.http.WebSocketConnectOptions
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.core.net.NetServer
import io.vertx.core.net.NetSocket
import io.vertx.mqtt.MqttClient
import org.eclipse.milo.opcua.sdk.core.AccessLevel
import org.eclipse.milo.opcua.stack.core.NodeIds
import org.eclipse.milo.opcua.stack.core.StatusCodes
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant
import org.eclipse.milo.opcua.stack.core.types.structured.StructureField
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint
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
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

/** The history of a real OPC UA server: read through GraphQL, and used to fill the gaps of the loggers. */
class OpcUaHistoryTest {
    companion object {
        @TempDir
        @JvmStatic
        lateinit var directory: Path

        @BeforeAll
        @JvmStatic
        fun loadKeyStore() {
            KeyStoreLoader.keyStoreLoader = KeyStoreLoader().load(directory)
        }

        private val HISTORY = AccessLevel.READ_WRITE + AccessLevel.HistoryRead
    }

    /** Writes each value into a list, as soon as the [gate] is open. */
    private class TestLogger(config: JsonObject, private val gate: CountDownLatch = CountDownLatch(0)) : LoggerBase(config) {
        val points = CopyOnWriteArrayList<DataPoint>()
        override fun open(): Future<Unit> = Future.succeededFuture()
        override fun close(): Future<Unit> = Future.succeededFuture()
        override fun isEnabled() = gate.count == 0L
        override fun writeExecutor() {
            pollDatapointBlock { points.add(it) }
            commitDatapointBlock()
        }

        fun values(node: String) = points.filter { it.topic.topicNode == "ns=2;s=$node" }.map { it.value.value }
    }

    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val http = vertx.createHttpClient()
    private val webSockets = vertx.createWebSocketClient()
    private val ports = List(4) { ServerSocket(0) }.onEach { it.close() }.map { it.localPort }
    private val id = "opc" + System.nanoTime()
    private val time: Instant = Instant.now().minusSeconds(3600).truncatedTo(ChronoUnit.SECONDS)
    private val history = TestHistory()
    private var server = startServer()
    private lateinit var driver: OpcUaDriver

    private val log = CopyOnWriteArrayList<String>()
    private val handler = object : Handler() {
        override fun publish(record: LogRecord) { log.add(record.message) }
        override fun flush() {}
        override fun close() {}
    }

    @BeforeEach
    fun start() {
        Logger.getLogger("").addHandler(handler)
    }

    @AfterEach
    fun close() {
        history.onRead = {}
        vertx.close().get()
        server.close()
        Logger.getLogger("").removeHandler(handler)
    }

    private fun startServer(prepare: TestOpcUaServer.() -> Unit = {}) = TestOpcUaServer(ports[0]).also {
        it.history = history
        listOf("a", "b").forEach { name -> it.addTyped(name, NodeIds.Int32, access = HISTORY) }
        it.addTyped("none", NodeIds.Int32)
        it.prepare()
        it.start()
    }

    private fun startDriver(fillGaps: Boolean = true, port: Int = ports[0], config: JsonObject = JsonObject(), parameters: JsonObject = JsonObject()) {
        driver = OpcUaDriver(
            JsonObject().put("Id", id).put("EndpointUrl", "opc.tcp://127.0.0.1:$port").put("UpdateEndpointUrl", true)
                .put("RequestTimeout", 2000).put("SubscriptionSamplingInterval", 50.0)
                .put("HistoryParameters", JsonObject().put("FillGaps", fillGaps).put("PageSize", 3).mergeIn(parameters)).mergeIn(config)
        ).also { it.subscribeRetry = SubscribeRetry(100, 200) }
        vertx.deployVerticle(driver).get()
        driver.gapFiller?.apply {
            startDelay = 100
            retryDelay = 200
            queueDelay = 10
            lossDelay = 500
        }
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS)

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: $what, log: $log" }
            Thread.sleep(10)
        }
    }

    private fun waitForTopics(count: Int) = waitFor("$count topics") { driver.metrics.subscribedTopics!!() == count }

    private fun loggerConfig(name: String, vararg nodes: String) = JsonObject().put("Id", "$name$id")
        .put("Logging", JsonArray(nodes.map { JsonObject().put("Topic", "opc/$id/$it") }))

    private fun startLogger(vararg nodes: String, config: JsonObject = JsonObject(), gate: CountDownLatch = CountDownLatch(0)): TestLogger {
        val logger = TestLogger(loggerConfig("log", *nodes).mergeIn(config), gate)
        vertx.deployVerticle(logger).get()
        waitForTopics(nodes.size)
        return logger
    }

    private fun startGraphQL() =
        vertx.deployVerticle(GraphQLServer(JsonObject().put("Id", "test").put("Host", "127.0.0.1").put("Port", ports[2]).put("AuthEnabled", false))).get()

    private fun graphQL(query: String): JsonObject =
        http.request(HttpMethod.POST, ports[2], "127.0.0.1", "/graphql")
            .compose { it.putHeader("Content-Type", "application/json").send(JsonObject().put("query", query).encode()) }
            .compose { it.body() }.get().toJsonObject()

    /** The values and the errors */
    private fun query(node: String, arguments: String, system: String = id): Pair<List<JsonObject>?, List<String>> {
        val response = graphQL("""{ NodeHistory(System: "$system", NodeId: "$node", $arguments) { NodeId Value DataType StatusCode SourceTime } }""")
        val values = response.getJsonObject("data").getJsonArray("NodeHistory")?.map { it as JsonObject }
        return Pair(values, response.getJsonArray("errors", JsonArray()).map { (it as JsonObject).getString("message") })
    }

    private fun loseConnection() {
        server.close()
        waitFor("connection loss") { !driver.connectionStatus.isConnected }
    }

    private fun waitForFilling() = waitFor("filling") { log.any { it.startsWith("Filled the gaps") } }

    /** The sum of a number in the messages, because not all nodes have to be filled at once */
    private fun logged(pattern: String) = log.filter { it.startsWith("Filled the gaps") }.sumOf { Regex(pattern).find(it)?.groupValues?.get(1)?.toInt() ?: 0 }

    private fun at(seconds: Int): Instant = time.plusSeconds(seconds.toLong())

    // ---- GraphQL ----

    @Test
    fun `the history is read completely and sorted`() {
        startDriver(fillGaps = false)
        startGraphQL()
        (0..9).forEach { server.record("a", it, at(it)) }
        server.record("a", 100, at(5).plusNanos(100))

        val (values, errors) = query("ns=2;s=a", """From: "${at(2)}", To: "${at(8)}"""")
        assertEquals(emptyList<String>(), errors)
        assertEquals(listOf("2", "3", "4", "5", "100", "6", "7", "8"), values!!.map { it.getString("Value") }) // both ends are included
        assertEquals(at(5).plusNanos(100).toString(), values[4].getString("SourceTime"))
        assertEquals(listOf("ns=2;s=a", "Integer", "Good"), listOf("NodeId", "DataType", "StatusCode").map { values[0].getString(it) })
        assertEquals(3, history.requests.size) // pages of 3 values
        assertEquals(0, history.openContinuations)

        val local = at(8).atZone(ZoneOffset.ofHours(2)).toOffsetDateTime()
        assertEquals(listOf("8"), query("ns=2;s=a", """From: "$local", To: "$local"""").first!!.map { it.getString("Value") })
        assertEquals(11, query("ns=2;s=a", "LastSeconds: 7200").first!!.size)
        assertEquals(Pair(emptyList<JsonObject>(), emptyList<String>()), query("ns=2;s=a", "LastSeconds: 1"))
    }

    @Test
    fun `too many values are cut off with an error`() {
        startDriver(fillGaps = false)
        startGraphQL()
        (0..9).forEach { server.record("a", it, at(it)) }
        val (values, errors) = query("ns=2;s=a", "LastSeconds: 7200, MaxValues: 5")
        assertEquals((0..4).map { "$it" }, values!!.map { it.getString("Value") })
        assertEquals(listOf("History of [ns=2;s=a] is not complete: There are more than [5] values, only the first ones are returned"), errors)
        assertEquals(listOf(1, 0), listOf(history.released, history.openContinuations))
        assertEquals(Pair(10, emptyList<String>()), query("ns=2;s=a", "LastSeconds: 7200, MaxValues: 10").let { Pair(it.first!!.size, it.second) })
    }

    @Test
    fun `a history that can't be read is an error`() {
        startDriver(fillGaps = false)
        startGraphQL()
        fun assertFails(reason: String, node: String = "ns=2;s=a", arguments: String = "LastSeconds: 60", system: String = id) {
            val (values, errors) = query(node, arguments, system)
            assertNull(values)
            assertTrue(errors.single().contains(reason)) { "$errors" }
        }
        assertFails("History of [ns=2;s=none] failed: ", "ns=2;s=none")
        assertFails("History of [ns=2;s=missing] failed: ", "ns=2;s=missing")
        assertFails("Invalid node id", "a")
        assertFails("is after the end", arguments = """From: "${at(2)}", To: "${at(1)}"""")
        assertFails("From [2026-01-31T12:00:00] is not a time with a time zone", arguments = """From: "2026-01-31T12:00:00"""")
        assertFails("From or LastSeconds is missing", arguments = """To: "${at(2)}"""")
        assertFails("MaxValues must be greater than 0", arguments = "LastSeconds: 1, MaxValues: 0")
        assertFails("does not exist", system = "missing")
        history.errors["a"] = StatusCodes.Bad_HistoryOperationUnsupported
        assertFails("History of [ns=2;s=a] failed: Bad_HistoryOperationUnsupported")
        history.errors["a"] = StatusCodes.Bad_UserAccessDenied
        assertFails("Bad_UserAccessDenied")
        history.errors.clear()

        // The values before the error are kept
        (0..9).forEach { server.record("a", it, at(it)) }
        history.requests.clear()
        history.onRead = { if (it == 2) history.errors["a"] = StatusCodes.Bad_TooManyOperations }
        val (values, errors) = query("ns=2;s=a", "LastSeconds: 7200")
        assertEquals(3, values!!.size)
        assertEquals(listOf("History of [ns=2;s=a] is not complete: Bad_TooManyOperations"), errors)

        loseConnection()
        assertFails("not connected")
    }

    @Test
    fun `a slow history doesn't block other requests`() {
        startDriver(fillGaps = false)
        startGraphQL()
        server.record("a", 1, at(1))
        val gate = CountDownLatch(1)
        history.onRead = { gate.await(10, TimeUnit.SECONDS) }
        val answer = vertx.eventBus().request<JsonObject>("Opc/$id/History",
            JsonObject().put("NodeId", "ns=2;s=a").put("From", at(0).toString()).put("To", at(5).toString()))
        waitFor("request") { history.requests.size == 1 }
        val read = vertx.eventBus().request<JsonObject>("Opc/$id/Read", JsonObject().put("NodeId", "i=2258")).get()
        assertEquals(true, read.body().getValue("Ok"))
        assertFalse(answer.isComplete)
        gate.countDown()
        assertEquals(1, answer.get().body().getJsonArray("Result").size())
    }

    @Test
    fun `arrays and structures are JSON`() {
        server.addTyped("list", NodeIds.Int32, arrayOf(1), 1, HISTORY)
        server.addStructure("Point", StructureField("X", LocalizedText.NULL_VALUE, NodeIds.Int32, -1, null, uint(0), false))
        server.addTyped("struct", NodeId(2, "Point"), access = HISTORY)
        startDriver(fillGaps = false)
        startGraphQL()
        server.record("list", arrayOf(1, 2), at(1))
        server.record("struct", server.encode(server.structure("Point", "X" to 7)), at(1))
        assertEquals("[1,2]", query("ns=2;s=list", "LastSeconds: 7200").first!!.single().getString("Value"))
        assertEquals("""{"X":7}""", query("ns=2;s=struct", "LastSeconds: 7200").first!!.single().getString("Value"))
    }

    // ---- Gaps ----

    @Test
    fun `missed values are given to the loggers only and exactly once`() {
        startDriver()
        startGraphQL()
        vertx.deployVerticle(MqttServer(JsonObject().put("Id", "test").put("Host", "127.0.0.1").put("Port", ports[1]))).get()
        vertx.deployVerticle(JdbcLogger(loggerConfig("jdbc", "node/ns=2;s=a").put("Url", "jdbc:hsqldb:mem:$id").put("SqlTableName", "history"))).get()
        val publisher = MqttLogger(loggerConfig("mqtt", "node/ns=2;s=a").put("Host", "127.0.0.1").put("Port", ports[1]).put("Topic", "out"))
        vertx.deployVerticle(publisher).get()
        val logger = startLogger("node/ns=2;s=a", "path/Objects/Test/b", "node/ns=2;s=none")
        waitFor("publisher") { publisher.connectionStatus.isConnected }
        listOf("a", "b", "none").forEach { server.record(it, 0, at(0)) }
        waitFor("first values") { listOf("a", "b", "none").all { 0 in logger.values(it) } }
        listOf("a", "b", "none").forEach { server.record(it, 1, at(1)) }
        waitFor("second values") { listOf("a", "b", "none").all { 1 in logger.values(it) } }

        val mqtt = CopyOnWriteArrayList<String>()
        val client = MqttClient.create(vertx)
        client.publishHandler { mqtt.add(it.payload().toString()) }
        client.connect(ports[1], "127.0.0.1").get()
        client.subscribe("opc/$id/node:value/ns=2;s=a", 0).get()
        val graphQL = CopyOnWriteArrayList<String>()
        val socket = webSockets.connect(WebSocketConnectOptions().setHost("127.0.0.1").setPort(ports[2]).setURI("/graphql").addSubProtocol("graphql-transport-ws")).get()
        socket.textMessageHandler { text ->
            JsonObject(text).getValue("payload")?.let { graphQL.add((it as JsonObject).getJsonObject("data").getJsonObject("NodeValue").getString("Value")) }
        }
        socket.writeTextMessage("""{"type":"connection_init"}""").get()
        socket.writeTextMessage(JsonObject().put("id", "1").put("type", "subscribe").put("payload", JsonObject().put("query", """subscription { NodeValue(System: "$id", NodeId: "ns=2;s=a") { Value } }""")).encode()).get()
        waitFor("clients") { mqtt.isNotEmpty() && graphQL.isNotEmpty() }

        loseConnection()
        server = startServer {
            (2..9).forEach { value -> listOf("a", "b", "none").forEach { record(it, value, at(value)) } }
        }
        waitFor("live value") { 9 in logger.values("a") }
        waitFor("filling") { logged("""\[(\d+)] topics with""") == 3 }
        server.record("a", 10, at(10))
        waitFor("values") { listOf(mqtt, graphQL).all { "10" in it } && logger.values("a").size >= 11 }

        // The current value doesn't wait for the older ones
        assertEquals((0..10).toList(), logger.values("a").map { it as Int }.sorted())
        assertTrue(logger.values("a").run { indexOf(9) < indexOf(2) })
        assertEquals((0..9).toList(), logger.values("b").map { it as Int }.sorted())
        assertEquals(listOf("Test/b"), logger.points.filter { it.topic.topicNode == "ns=2;s=b" }.map { it.topic.getBrowsePathOrNode().toString().substringAfter("/") }.distinct())
        assertEquals(listOf(0, 1, 9), logger.values("none"))
        listOf(mqtt, graphQL).forEach { values -> assertEquals(emptyList<String>(), values.filter { it in listOf("2", "3", "8") }) { "$values" } }
        assertEquals(4, publisher.metrics.valuesIn.get()) // 0, 1, 9, 10

        waitFor("table") {
            DriverManager.getConnection("jdbc:hsqldb:mem:$id").use { connection ->
                connection.createStatement().executeQuery("SELECT COUNT(*), COUNT(DISTINCT numericvalue) FROM history").run { next(); getInt(1) == 11 && getInt(2) == 11 }
            }
        }
        assertEquals(listOf(14, 1), listOf(logged("""with \[(\d+)] values"""), logged("""\[(\d+)] topics have no history""")))
        assertTrue(log.any { it.startsWith("Filled the gaps") && it.contains("period [${at(1)}] to [${at(9)}]") }) { "$log" }
        assertEquals(0, history.openContinuations)
    }

    @Test
    fun `values with the same time as the ends of the gap are not lost`() {
        startDriver()
        server.record("a", 0, at(0))
        server.record("a", 1, at(0))
        val logger = startLogger("node/ns=2;s=a")
        waitFor("first value") { 1 in logger.values("a") }
        loseConnection()
        server = startServer { listOf(2 to 0, 3 to 1, 4 to 2, 5 to 2).forEach { (value, second) -> record("a", value, at(second)) } }
        waitForFilling()
        assertEquals(listOf(1, 5, 2, 3, 4), logger.values("a"))
    }

    @Test
    fun `filling is off by default`() {
        startDriver(fillGaps = false)
        server.record("a", 1, at(1))
        val logger = startLogger("node/ns=2;s=a")
        waitFor("first value") { 1 in logger.values("a") }
        loseConnection()
        server = startServer { (2..5).forEach { record("a", it, at(it)) } }
        waitFor("live value") { 5 in logger.values("a") }
        assertNull(driver.gapFiller)
        Thread.sleep(300)
        assertEquals(listOf(1, 5), logger.values("a"))
        assertEquals(0, history.requests.size)
    }

    @Test
    fun `a connection loss during the filling only interrupts it`() {
        startDriver()
        server.record("a", 0, at(0))
        val logger = startLogger("node/ns=2;s=a")
        waitFor("first value") { 0 in logger.values("a") }
        loseConnection()
        val gate = CountDownLatch(1)
        history.onRead = { if (it == 3) gate.await(10, TimeUnit.SECONDS) }
        server = startServer { (1..11).forEach { record("a", it, at(it)) } }
        waitFor("third page") { history.requests.size == 3 }

        history.onRead = {}
        val closing = Thread { server.close() }.also { it.start() }
        waitFor("connection loss") { !driver.connectionStatus.isConnected }
        gate.countDown()
        closing.join()
        server = startServer { (12..20).forEach { record("a", it, at(it)) } }
        waitFor("all values") { logger.values("a").size >= 21 }
        Thread.sleep(300)
        assertEquals((0..20).toList(), logger.values("a").map { it as Int }.sorted())
    }

    @Test
    fun `structures of a gap are read again if the connection is lost while their type is read`() {
        val names = listOf("s1", "s2", "s3") // their conversions wait for each other
        fun startServer(vararg values: Int, gate: CountDownLatch = CountDownLatch(0)) = startServer {
            addStructure("Point", StructureField("X", LocalizedText.NULL_VALUE, NodeIds.Int32, -1, null, uint(0), false))
            typeGate = gate
            names.forEach { name ->
                addTyped(name, NodeId(2, "Point"), access = HISTORY)
                values.forEach { record(name, encode(structure("Point", "X" to it)), at(it)) }
            }
        }
        server.close()
        server = startServer(1)
        startDriver()
        val logger = startLogger(*names.map { "node/ns=2;s=$it" }.toTypedArray())
        waitFor("first values") { logger.points.size == names.size }
        loseConnection()
        val gate = CountDownLatch(1)
        server = startServer(2, 3, 4, 5, gate = gate)
        waitFor("history") { history.requests.toSet() == names.toSet() && "Point" in server.definitionsRead }
        Thread.sleep(200) // the values of the history wait for the type too

        val closing = Thread { server.close() }.also { it.start() }
        waitFor("connection loss") { !driver.connectionStatus.isConnected }
        gate.countDown()
        closing.join()
        server = startServer(6, 7)
        fun texts(name: String) = logger.values(name).map { it.toString() }
        fun point(value: Int) = """{"X":$value}"""
        waitFor("values") { names.all { name -> texts(name).size >= 7 } }
        names.forEach { name ->
            // Only the live value that was waiting can't be read again
            val (undecoded, decoded) = texts(name).partition { "EncodingId" in it }
            assertEquals(listOf(1, 2, 3, 4, 6, 7).map(::point), decoded.sorted())
            assertEquals(1, undecoded.size)
        }
    }

    @Test
    fun `filling waits for a logger whose queue is rather full`() {
        startDriver(parameters = JsonObject().put("PageSize", 1000))
        server.record("a", 0, at(0))
        val gate = CountDownLatch(1)
        val logger = startLogger("node/ns=2;s=a", config = JsonObject().put("WriteParameters", JsonObject().put("QueueSize", 10)), gate = gate)
        waitFor("first value") { logger.metrics.valuesIn.get() == 1L }
        loseConnection()
        server = startServer { (1..500).forEach { record("a", it, at(it)) } }
        waitFor("half of the queue") { logger.metrics.queue!!.getSize() >= 5 }
        Thread.sleep(200)
        assertEquals(5, logger.metrics.queue!!.getSize())
        server.record("a", 501, at(501)) // there is space for it
        waitFor("live value") { logger.metrics.queue!!.getSize() == 6 }
        gate.countDown()
        waitFor("all values") { logger.values("a").size >= 502 }
        assertEquals((0..501).toList(), logger.values("a").map { it as Int }.sorted())
        assertEquals(0, logger.metrics.valuesLost.get())
    }

    @Test
    fun `a gap ends with the first values, also while another filling waits`() {
        startDriver()
        listOf("a", "b").forEach { server.record(it, 0, at(0)) }
        val gate = CountDownLatch(1)
        val slow = startLogger("node/ns=2;s=a", config = JsonObject().put("WriteParameters", JsonObject().put("QueueSize", 10)), gate = gate)
        val logger = TestLogger(loggerConfig("other", "node/ns=2;s=b"))
        vertx.deployVerticle(logger).get()
        waitForTopics(2)
        waitFor("first values") { slow.metrics.valuesIn.get() == 1L && 0 in logger.values("b") }
        fun TestOpcUaServer.recordSlow(values: IntRange) = values.forEach { record("a", it, at(0).plusMillis(it.toLong())) }
        loseConnection()
        server = startServer {
            recordSlow(1..20)
            (1..3).forEach { record("b", it, at(it)) }
        }
        waitFor("half of the queue") { slow.metrics.queue!!.getSize() >= 5 && logger.values("b").size == 4 }

        loseConnection()
        server = startServer {
            recordSlow(21..21)
            (4..10).forEach { record("b", it, at(it)) }
        }
        waitFor("live value") { 10 in logger.values("b") }
        Thread.sleep(150)
        (11..13).forEach { value ->
            server.record("b", value, at(value))
            waitFor("live value") { value in logger.values("b") }
        }
        gate.countDown()
        waitFor("all values") { slow.values("a").size >= 22 && logger.values("b").size >= 14 }
        waitFor("end of the gap") { log.any { it.startsWith("Filled the gaps") && it.contains("to [${at(10)}]") } }
        assertEquals((0..21).toList(), slow.values("a").map { it as Int }.sorted())
        assertEquals((0..13).toList(), logger.values("b").map { it as Int }.sorted())
    }

    private val badWithoutTime = DataValue(Variant.NULL_VALUE, StatusCode(StatusCodes.Bad_NoCommunication), null, null)

    private val logAll = JsonObject().put("LogLevel", "ALL")

    private fun waitForBadStatus() = waitFor("bad status") { log.any { it.startsWith("Got value") && it.contains("Bad_NoCommunication") } }

    @Test
    fun `a bad status without a time after the connection loss doesn't end the gap`() {
        startDriver(config = logAll)
        server.record("a", 0, at(0))
        val logger = startLogger("node/ns=2;s=a")
        waitFor("first value") { 0 in logger.values("a") }
        loseConnection()
        server = startServer {
            (1..5).forEach { record("a", it, at(it)) }
            set("a", badWithoutTime)
        }
        waitForBadStatus()
        Thread.sleep(300)
        server.record("a", 6, at(6))
        waitFor("values") { logger.values("a").size >= 7 }
        assertEquals(listOf(0, 6, 1, 2, 3, 4, 5), logger.values("a"))
    }

    @Test
    fun `a bad status without a time before the connection loss doesn't start the gap`() {
        startDriver(config = logAll)
        server.record("a", 0, at(0))
        val logger = startLogger("node/ns=2;s=a")
        waitFor("first value") { 0 in logger.values("a") }
        (1..3).forEach { value ->
            server.record("a", value, at(value))
            waitFor("value") { value in logger.values("a") }
        }
        server.set("a", badWithoutTime)
        waitForBadStatus()
        loseConnection()
        server = startServer { (4..7).forEach { record("a", it, at(it)) } }
        waitForFilling()
        assertEquals(listOf(0, 1, 2, 3, 7, 4, 5, 6), logger.values("a"))
    }

    @Test
    fun `only the newest part of a long gap is filled, and failures are logged`() {
        startDriver(parameters = JsonObject().put("MaxGapHours", 1))
        listOf("a", "b").forEach { server.record(it, 0, at(-7200)) }
        val logger = startLogger("node/ns=2;s=a", "node/ns=2;s=b")
        waitFor("first values") { logger.points.size == 2 }
        loseConnection()
        history.errors["b"] = StatusCodes.Bad_UserAccessDenied
        server = startServer { listOf("a", "b").forEach { name -> listOf(-5000, -3600, -10, 0).forEachIndexed { i, second -> record(name, i + 1, at(second)) } } }
        waitFor("filling") { logged("""\[(\d+)] topics with""") == 2 }
        assertEquals(listOf(0, 4, 2, 3), logger.values("a"))
        assertEquals(listOf(0, 4), logger.values("b"))
        assertEquals(2, logged("""newest part of \[(\d+)] gaps"""))
        assertTrue(log.any { it.endsWith("[1] gaps could not be filled: [1] [opc/$id/node/ns=2;s=b] (Bad_UserAccessDenied)") }) { "$log" }
    }

    @Test
    fun `a temporary error is tried again`() {
        startDriver()
        server.record("a", 0, at(0))
        val logger = startLogger("node/ns=2;s=a")
        waitFor("first value") { 0 in logger.values("a") }
        loseConnection()
        history.onRead = { if (it == 2) history.errors["a"] = StatusCodes.Bad_TooManyOperations else history.errors.clear() }
        server = startServer { (1..9).forEach { record("a", it, at(it)) } }
        waitFor("all values") { logger.values("a").size >= 10 }
        assertEquals((0..9).toList(), logger.values("a").map { it as Int }.sorted())
        assertTrue(log.any { it.startsWith("Filled the gaps") && it.endsWith("[1] topics are not complete and are continued later") }) { "$log" }
    }

    // ---- The server keeps the subscription ----

    /** Between the driver and the server, so that the connection can be interrupted without stopping the server */
    private inner class Proxy {
        private val client = vertx.createNetClient()
        private val sockets = CopyOnWriteArrayList<NetSocket>()
        @Volatile private var isOpen = true
        val server: NetServer = vertx.createNetServer().connectHandler { socket ->
            if (!isOpen) return@connectHandler socket.close().let {}
            socket.pause()
            sockets.add(socket)
            client.connect(ports[0], "127.0.0.1").onSuccess { target ->
                sockets.add(target)
                socket.closeHandler { target.close() }
                target.closeHandler { socket.close() }
                socket.pipeTo(target)
                target.pipeTo(socket)
                socket.resume()
            }.onFailure { socket.close() }
        }.listen(ports[3], "127.0.0.1").get()

        fun interrupt() {
            isOpen = false
            sockets.forEach { it.close() }
            sockets.clear()
            waitFor("connection loss") { !driver.connectionStatus.isConnected }
        }

        fun restore() {
            isOpen = true
            waitFor("connection") { driver.connectionStatus.isConnected }
        }
    }

    @Test
    fun `values that the server has queued are not filled again`() {
        val proxy = Proxy()
        startDriver(port = ports[3])
        server.record("a", 0, at(0))
        val logger = startLogger("node/ns=2;s=a")
        waitFor("first value") { 0 in logger.values("a") }
        proxy.interrupt()
        (1..3).forEach { server.record("a", it, at(it)); server.awaitSampled("a") }
        proxy.restore()
        waitFor("queued values") { 3 in logger.values("a") }
        Thread.sleep(300)
        assertEquals(listOf(0, 1, 2, 3), logger.values("a"))
    }

    @Test
    fun `values that the server has lost without telling it are filled`() {
        val proxy = Proxy()
        startDriver(port = ports[3])
        server.record("a", 0, at(0))
        val logger = startLogger("node/ns=2;s=a")
        waitFor("first value") { 0 in logger.values("a") }
        proxy.interrupt()
        (1..3).forEach { history.add("a", DataValue(Variant(it), StatusCode.GOOD, DateTime(at(it)), DateTime(at(it)))) }
        proxy.restore()
        server.record("a", 4, at(4))
        waitFor("values") { logger.values("a").size >= 5 }
        assertEquals(listOf(0, 4, 1, 2, 3), logger.values("a"))
    }

    @Test
    fun `values are also filled if the server has lost them after the first one of its queue`() {
        val proxy = Proxy()
        startDriver(port = ports[3])
        server.record("a", 0, at(0))
        val logger = startLogger("node/ns=2;s=a")
        waitFor("first value") { 0 in logger.values("a") }
        proxy.interrupt()
        server.record("a", 1, at(1))
        server.awaitSampled("a")
        (2..3).forEach { history.add("a", DataValue(Variant(it), StatusCode.GOOD, DateTime(at(it)), DateTime(at(it)))) }
        server.record("a", 4, at(4))
        proxy.restore()
        waitFor("values") { logger.values("a").size >= 5 }
        Thread.sleep(300)
        assertEquals(listOf(0, 1, 4, 2, 3), logger.values("a"))
    }

    @Test
    fun `a server that limits its answers without a continuation point is read completely`() {
        history.hidesContinuations = true
        startDriver()
        startGraphQL()
        (0..9).forEach { server.record("a", it, at(it / 2)) } // always two with the same time
        fun values(arguments: String) = query("ns=2;s=a", "LastSeconds: 7200$arguments").first!!.map { it.getString("Value").toInt() }
        assertEquals((0..9).toList(), values(""))
        assertEquals((0..6).toList(), values(", MaxValues: 7"))

        val logger = startLogger("node/ns=2;s=a")
        waitFor("first value") { 9 in logger.values("a") }
        loseConnection()
        server = startServer { (10..20).forEach { record("a", it, at(it / 2)) } }
        waitFor("values") { logger.values("a").size >= 12 }
        assertEquals((9..20).toList(), logger.values("a").map { it as Int }.sorted())
    }

    @Test
    fun `many values with the same time are read completely without continuation points`() {
        history.hidesContinuations = true
        startDriver()
        startGraphQL()
        fun second(value: Int) = if (value in 3..9) 3 else value // more than a page
        (0..12).forEach { server.record("a", it, at(second(it))) }
        fun query(arguments: String) = query("ns=2;s=a", "LastSeconds: 7200$arguments").let { (values, errors) -> Pair(values!!.map { it.getString("Value").toInt() }, errors.size) }
        assertEquals(Pair((0..12).toList(), 0), query(""))
        assertEquals(Pair((0..12).toList(), 0), query(", MaxValues: 13"))
        (3..12).forEach { assertEquals(Pair((0 until it).toList(), 1), query(", MaxValues: $it")) }

        val logger = startLogger("node/ns=2;s=a")
        waitFor("first value") { 12 in logger.values("a") }
        loseConnection()
        server = startServer { (13..30).forEach { record("a", it, at(if (it in 15..25) 15 else it)) } }
        waitFor("values") { logger.values("a").size >= 19 }
        assertEquals((12..30).toList(), logger.values("a").map { it as Int }.sorted())
    }

    @Test
    fun `a server that returns less than requested without a continuation point is read completely`() {
        history.hidesContinuations = true
        history.maxValues = 3 // the same as the page size
        startDriver(fillGaps = false)
        startGraphQL()
        (0..12).forEach { server.record("a", it, at(it)) }
        assertEquals((0..12).toList(), query("ns=2;s=a", "LastSeconds: 7200").first!!.map { it.getString("Value").toInt() })
    }

    @Test
    fun `values that did not fit into the queue of the server are filled`() {
        val proxy = Proxy()
        startDriver(port = ports[3], config = JsonObject().put("MonitoringParameters", JsonObject().put("BufferSize", 3)))
        server.record("a", 0, at(0))
        val logger = startLogger("node/ns=2;s=a")
        waitFor("first value") { 0 in logger.values("a") }
        proxy.interrupt()
        (1..12).forEach { server.record("a", it, at(it)); server.awaitSampled("a") }
        proxy.restore()
        waitFor("values") { logger.values("a").size >= 13 }
        Thread.sleep(300)
        assertEquals((0..12).toList(), logger.values("a").map { it as Int }.sorted())
    }

    @Test
    fun `a subscription that the server has ended is created again and its gap filled`() {
        server.maxSubscriptionLifetime = 1000.0
        val proxy = Proxy()
        startDriver(port = ports[3])
        server.record("a", 0, at(0))
        val logger = startLogger("node/ns=2;s=a")
        waitFor("first value") { 0 in logger.values("a") }
        proxy.interrupt()
        waitFor("end of the subscription") { server.monitoredItems() == 0 }
        (1..5).forEach { server.record("a", it, at(it)) }
        proxy.restore()
        waitFor("values") { logger.values("a").size >= 6 }
        assertEquals((0..5).toList(), logger.values("a").map { it as Int }.sorted())
    }

    @Test
    fun `lost notifications are filled, also if the node doesn't change anymore`() {
        startDriver()
        val now = Instant.now().minusSeconds(10)
        listOf("a", "b").forEach { server.record(it, 0, now) }
        val logger = startLogger("node/ns=2;s=a", "node/ns=2;s=b")
        waitFor("first values") { logger.points.size == 2 }
        listOf("a", "b").forEach { name ->
            history.add(name, DataValue(Variant(1), StatusCode.GOOD, DateTime(now.plusSeconds(1)), DateTime(now.plusSeconds(1))))
        }
        driver.gapFiller!!.notificationsLost()
        server.record("b", 2, now.plusSeconds(2))
        waitFor("values") { logger.points.size >= 5 }
        Thread.sleep(700)
        assertEquals(listOf(0, 1), logger.values("a"))
        assertEquals(listOf(0, 2, 1), logger.values("b"))
    }
}
