package at.rocworks.gateway.logger

import at.rocworks.gateway.core.service.ConnectionStatus.State
import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.service.Common
import at.rocworks.gateway.core.service.ComponentLogger
import at.rocworks.gateway.core.service.ServiceHandler
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.Driver
import java.sql.DriverManager
import java.sql.DriverPropertyInfo
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.Statement
import java.time.Instant
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

@Timeout(30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // a table lock would block the queries of the tests
class JdbcLoggerTest {
    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val topic = Topic.parseTopic("opc/demo/node/i=1")
    private val subscriptions = AtomicInteger()
    private val start = Instant.parse("2026-01-01T00:00:00Z")

    private val id = "jdbc-${UUID.randomUUID()}"
    private val databaseUrl = "jdbc:hsqldb:mem:$id"
    private val database = DriverManager.getConnection(databaseUrl)
    private val driver = FaultDriver()
    private val log = CopyOnWriteArrayList<String>()
    private val logHandler = object : Handler() {
        override fun publish(record: LogRecord) { log.add(record.message) }
        override fun flush() {}
        override fun close() {}
    }
    private val componentLogger = ComponentLogger.getLogger("JdbcLogger", id)

    /** Passes everything on to HSQLDB, but can fail instead */
    private inner class FaultDriver : Driver {
        val prefix = "jdbc:fault:$id"
        val opened = CountDownLatch(1)
        val connections = AtomicInteger()
        @Volatile var isReachable = true
        @Volatile var productName: String? = null
        /** A batch leaves this text out and only reports it in the result, like the driver of CrateDB */
        @Volatile var rejectedInBatch: String? = null
        /** This text is not written and has the result 0, like a duplicate with ON CONFLICT DO NOTHING */
        @Volatile var ignored: String? = null
        /** Gets the texts of the rows which are written. A returned exception is thrown, null executes the statement. */
        @Volatile var fault: (Connection, List<String?>) -> SQLException? = { _, _ -> null }

        override fun acceptsURL(url: String) = url == prefix
        override fun getMajorVersion() = 1
        override fun getMinorVersion() = 0
        override fun jdbcCompliant() = false
        override fun getParentLogger(): Logger = Logger.getAnonymousLogger()
        override fun getPropertyInfo(url: String, info: Properties) = arrayOf<DriverPropertyInfo>()

        override fun connect(url: String, info: Properties): Connection? {
            if (!acceptsURL(url)) return null
            assertTrue(opened.await(10, TimeUnit.SECONDS))
            if (!isReachable) throw SQLException("unreachable with secret-1", "08001")
            connections.incrementAndGet()
            val connection = DriverManager.getConnection(databaseUrl)
            return proxy(connection) { name, _, result ->
                when {
                    name == "isValid" -> isReachable
                    name == "prepareStatement" -> statement(connection, result() as PreparedStatement)
                    name == "getMetaData" && productName != null -> proxy(result() as DatabaseMetaData) { method, _, value ->
                        if (method == "getDatabaseProductName") productName else value()
                    }
                    else -> result()
                }
            }
        }

        private fun statement(connection: Connection, statement: PreparedStatement): PreparedStatement {
            val texts = mutableListOf<String?>()
            var text: String? = null
            return proxy(statement) { name, args, result ->
                if (name == "setString" && args[0] == 7) text = args[1] as String?
                if (name == "addBatch") texts.add(text)
                if (name == "executeUpdate") texts.add(text)
                if (name == "executeUpdate" || name == "executeBatch") fault(connection, texts)?.let { throw it }
                if (name == "executeUpdate" && text != null && text == ignored) return@proxy 0
                if (name == "executeBatch" && ignored != null && texts.all { it == ignored }) return@proxy IntArray(texts.size)
                val rejected = texts.indexOf(rejectedInBatch)
                if (name == "executeBatch" && rejectedInBatch != null && rejected >= 0) {
                    result()
                    connection.createStatement().use { it.execute("DELETE FROM history WHERE stringvalue = '$rejectedInBatch'") }
                    IntArray(texts.size) { if (it == rejected) Statement.EXECUTE_FAILED else 1 }
                } else result()
            }
        }

        private inline fun <reified T : Any> proxy(target: T, crossinline handler: (String, Array<Any?>, () -> Any?) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
                handler(method.name, args ?: arrayOf()) {
                    try {
                        method.invoke(target, *(args ?: arrayOf()))
                    } catch (e: InvocationTargetException) {
                        throw e.targetException
                    }
                }
            } as T
    }

    @BeforeEach
    fun before() {
        DriverManager.registerDriver(driver)
        componentLogger.addHandler(logHandler)
        vertx.eventBus().consumer<JsonObject>("Opc/demo/Subscribe") { subscriptions.incrementAndGet(); it.reply(JsonObject().put("Ok", true)) }
        vertx.eventBus().consumer<JsonObject>("Opc/demo/Unsubscribe") { it.reply(JsonObject().put("Ok", true)) }
        ServiceHandler(vertx, Logger.getAnonymousLogger()).registerService("Opc", "demo", "Opc/demo").get()
    }

    @AfterEach
    fun after() {
        driver.opened.countDown()
        vertx.close().get()
        componentLogger.removeHandler(logHandler)
        DriverManager.deregisterDriver(driver)
        database.createStatement().use { it.execute("SHUTDOWN") }
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "$what, table: ${texts().take(20)}, log: ${log.takeLast(10)}" }
            Thread.sleep(10)
        }
    }

    private fun createTable(length: Int) = execute("""
        CREATE TABLE history (sys varchar($length) NOT NULL, nodeid varchar($length) NOT NULL, address longvarchar,
        sourcetime timestamp with time zone NOT NULL, servertime timestamp with time zone NOT NULL,
        numericvalue double, stringvalue longvarchar, status varchar($length), PRIMARY KEY (sys, nodeid, sourcetime))
    """)

    private fun execute(sql: String) = database.createStatement().use { it.execute(sql) }

    private fun query(sql: String): List<String?> = database.createStatement().use { statement ->
        statement.executeQuery(sql).use { rows -> generateSequence { if (rows.next()) listOf(rows.getString(1)) else null }.flatten().toList() }
    }

    private fun texts() = try { query("SELECT stringvalue FROM history ORDER BY sourcetime") } catch (e: SQLException) { listOf(e.message) }

    private fun point(number: Int, value: Any = "v$number", status: String = "Good", topic: Topic = this.topic) =
        DataPoint(topic, TopicValue(value, status, start.plusSeconds(number.toLong()), start))

    private fun publish(points: List<DataPoint>) = points.forEach { vertx.eventBus().publish(topic.topicName, it) }

    /** The values are in the queue before the logger is connected, so they are written as one block. */
    private fun start(points: List<DataPoint>, config: JsonObject = JsonObject(), change: (JdbcLogger) -> Unit = {}) {
        val logger = JdbcLogger(
            JsonObject()
                .put("Id", id)
                .put("Url", driver.prefix)
                .put("SqlTableName", "history")
                .put("Logging", JsonArray().add(JsonObject().put("Topic", topic.topicName)))
                .mergeIn(config)
        )
        logger.maxRetryPause = 0
        jdbcLogger = logger
        change(logger)
        vertx.deployVerticle(logger).get()
        waitFor("subscription") { subscriptions.get() > 0 }
        publish(points)
        val received = CountDownLatch(1)
        vertx.eventBus().consumer<DataPoint>("end") { received.countDown() }
        vertx.eventBus().publish("end", points.first())
        assertTrue(received.await(5, TimeUnit.SECONDS))
        Thread.sleep(50)
        driver.opened.countDown()
    }

    private lateinit var jdbcLogger: JdbcLogger

    private fun names(numbers: Iterable<Int>) = numbers.map { "v$it" }

    private fun skipped() = log.filter { it.contains("the database rejected it") }

    @Test
    fun skipsOnlyTheRowsWhichTheDatabaseRejects() {
        createTable(30)
        val bad = setOf(0, 57, 58, 199)
        start((0 until 200).map { point(it, status = if (it in bad) "Uncertain_NoCommunicationLastUsableValue" else "Good") })
        waitFor("values") { texts().size == 196 }
        publish(listOf(point(200)))
        waitFor("next value") { texts().size == 197 }
        assertEquals(names((0..200) - bad), texts())
        assertEquals(4, skipped().size)
        assertTrue(skipped().all { it.contains("Column sizes") && it.contains(topic.topicName) }, skipped().toString())
        assertEquals(2, driver.connections.get())
    }

    @Test
    fun doesNotBlockOtherConnectionsAfterAnError() {
        createTable(30)
        start(listOf(point(1, status = "x".repeat(31))))
        waitFor("skipped") { skipped().isNotEmpty() }
        val history = vertx.eventBus().request<JsonObject>("${Common.BUS_ROOT_URI_LOG}/$id/QueryHistory", JsonObject()
            .put("System", "demo").put("NodeId", "i=1").put("T1", 0L).put("T2", start.toEpochMilli() * 2)).get()
        assertEquals(true, history.body().getBoolean("Ok"))
        database.createStatement().use {
            it.queryTimeout = 5
            it.execute("INSERT INTO history (sys, nodeid, sourcetime, servertime) VALUES ('a', 'b', NOW(), NOW())")
        }
        publish(listOf(point(2)))
        waitFor("next value") { texts().contains("v2") }
    }

    @Test
    fun skipsValuesWithTheSameTimestamp() {
        val points = (0 until 100).map { point(it) }
        start(points + points.map { DataPoint(it.topic, it.value.copy(value = "second")) } + point(100))
        waitFor("values") { texts().size == 101 }
        assertEquals(names(0..100), texts())
        assertEquals(1, log.count { it.contains("same key") }, log.toString())
        assertEquals(0, skipped().size)
    }

    @Test
    fun limitsTheMessages() {
        createTable(30)
        start((0 until 500).map { point(it, status = "x".repeat(31)) } + point(500))
        waitFor("values") { texts().size == 1 }
        assertEquals(10, skipped().size)
        vertx.close().get()
        assertTrue(log.any { it.startsWith("[490] more values were skipped") }, log.toString())
    }

    @ParameterizedTest
    @ValueSource(strings = ["MEMORY", "DISK"])
    fun writesArraysAsJsonText(queueType: String, @TempDir directory: File) {
        createTable(30)
        val arrays = listOf(JsonArray("""[1.5,null,"a"]"""), JsonArray("[[1,2],[3,4]]"), JsonArray(), JsonArray((1..20000).toList()))
        start(arrays.mapIndexed { index, array -> point(index, array) } + point(4),
            JsonObject().put("WriteParameters", JsonObject().put("QueueType", queueType).put("QueueSize", 1000000).put("DiskPath", directory.path)))
        waitFor("values") { texts().size == 5 }
        assertEquals(arrays.map { it.encode() } + "v4", texts())
        assertEquals(listOf<String?>(null), query("SELECT DISTINCT numericvalue FROM history"))
        assertEquals(0, skipped().size)
    }

    @Test
    fun createsATableForLongNames() {
        val status = "s".repeat(255)
        val longTopic = Topic.parseTopic("opc/demo/node/ns=2;s=${"n".repeat(900)}")
        start(listOf(point(1, status = status, topic = longTopic)))
        waitFor("value") { texts() == listOf("v1") }
        assertEquals(listOf(status), query("SELECT status FROM history"))
        assertEquals(listOf(longTopic.topicNode), query("SELECT nodeid FROM history"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["MEMORY", "DISK"])
    fun writesTheRestAfterAConnectionLoss(queueType: String, @TempDir directory: File) {
        createTable(30)
        execute("ALTER TABLE history DROP PRIMARY KEY") // every repetition would be visible
        val lost = AtomicInteger()
        driver.fault = { connection, texts ->
            if ("v60" in texts && texts.size <= 50 && lost.getAndIncrement() < 2) {
                connection.close()
                SQLException("connection lost", "08006")
            } else null
        }
        start((0 until 100).map { point(it, status = if (it == 10) "x".repeat(31) else "Good") },
            JsonObject().put("WriteParameters", JsonObject().put("QueueType", queueType).put("QueueSize", 1000000).put("DiskPath", directory.path)))
        waitFor("values") { texts().size >= 99 }
        publish(listOf(point(100)))
        waitFor("next value") { texts().size >= 100 }
        assertEquals(names((0..100) - 10), texts())
        assertEquals(1, skipped().size)
        assertEquals(6, driver.connections.get())
    }

    // Deadlock, disk full, read-only, lock timeout
    @ParameterizedTest
    @ValueSource(strings = ["40P01", "53100", "25006", "55P03"])
    fun repeatsTheBlockWhenTheValuesAreNotTheReason(state: String) {
        createTable(30)
        val attempts = CopyOnWriteArrayList<Int>()
        driver.fault = { _, texts ->
            attempts.add(texts.size)
            if (attempts.size <= 2) SQLException("not now", state) else null
        }
        start((0 until 50).map { point(it) })
        waitFor("values") { texts().size == 50 }
        assertEquals(listOf(50, 50, 50), attempts)
        assertEquals(0, skipped().size)
    }

    @Test
    fun waitsForAMissingTable() {
        start((0 until 20).map { point(it) }, JsonObject().put("SqlCreateTable", false))
        waitFor("attempt") { log.any { it.startsWith("Error writing batch") } }
        createTable(30)
        waitFor("values") { texts().size == 20 }
        assertEquals(0, skipped().size)
    }

    // Without a state, permission or a policy for single rows
    @ParameterizedTest
    @ValueSource(strings = ["", "42501"])
    fun skipsARowWithAnUnclearErrorWhenOthersAreWritten(state: String) {
        createTable(30)
        val bad = listOf("v0", "v5", "v6", "v19", "v21")
        driver.fault = { _, texts -> if (texts.any { it in bad }) SQLException("strange", state) else null }
        start((0 until 20).map { point(it) })
        waitFor("values") { texts().size == 16 }
        publishUntil(20) { skipped().size == 4 }
        assertEquals(names((0 until 20)) - bad, texts().take(16))
    }

    /** One value after another, until the condition is true */
    private fun publishUntil(first: Int, condition: () -> Boolean) {
        var number = first
        waitFor("skipped") {
            publish(listOf(point(number++, "next")))
            Thread.sleep(100)
            condition()
        }
        waitFor("all values") { texts().count { it == "next" } == number - first }
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "42501", "08006"])
    fun aSingleRowDoesNotBlockTheLogger(state: String) {
        createTable(30)
        driver.fault = { connection, texts ->
            if ("v0" in texts) {
                if (state == "08006") connection.close()
                SQLException("strange", state)
            } else null
        }
        start(listOf(point(0)))
        waitFor("attempt") { log.any { it.startsWith("Error writing batch") } }
        publishUntil(1) { skipped().size == 1 }
        assertTrue("v0" !in texts())
    }

    /** A server that accepts the connection but does not answer would block the logger, and it could not be stopped. */
    @ParameterizedTest
    @CsvSource("postgresql,20", "mysql,20000")
    fun limitsTheTimeOfTheLoginOnly(type: String, timeout: String) {
        val url = "jdbc:$type://$id/test"
        val events = CopyOnWriteArrayList<String>()
        val other = object : Driver by driver {
            override fun acceptsURL(url: String) = url.contains(id)
            override fun connect(url: String, info: Properties): Connection? {
                if (!acceptsURL(url)) return null
                events.add("login with ${info["user"]}/${info["password"]} and ${info["socketTimeout"]}")
                return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
                    if (method.name == "setNetworkTimeout") null.also { events.add("open with ${args[1]}") } else throw SQLException("end of the test")
                } as Connection
            }
        }
        DriverManager.registerDriver(other)
        try {
            fun open(url: String) = JdbcLogger(JsonObject().put("Id", id).put("Url", url).put("Username", "u").put("Password", "p")).open()
            open(url)
            assertEquals(listOf("login with u/p and $timeout", "open with 0"), events)
            events.clear()
            open("$url?socketTimeout=5")
            assertEquals(listOf("login with u/p and null"), events)
        } finally {
            DriverManager.deregisterDriver(other)
        }
    }

    @Test
    fun skipsARowWhichClosesTheConnection() {
        createTable(30)
        driver.fault = { connection, texts ->
            if ("v1" in texts) {
                connection.close()
                SQLException("An I/O error occurred", "08006")
            } else null
        }
        start((0 until 4).map { point(it) })
        waitFor("values") { texts().size == 3 }
        publishUntil(4) { skipped().size == 1 }
        assertEquals(names((0 until 4) - 1), texts().take(3))
        assertTrue(skipped().single().contains("I/O error"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "42501"])
    fun keepsTheRowsWhenNoneIsWritten(state: String) {
        createTable(30)
        val attempts = AtomicInteger()
        driver.fault = { _, _ -> if (attempts.incrementAndGet() <= 300) SQLException("strange", state) else null }
        start((0 until 50).map { point(it) })
        waitFor("attempts") { attempts.get() > 100 }
        publish((50 until 60).map { point(it) })
        waitFor("values") { texts().size == 60 }
        assertEquals(names(0 until 60), texts())
        assertEquals(0, skipped().size)
    }

    @Test
    fun anIgnoredDuplicateDoesNotShowThatTheDatabaseCanWrite() {
        createTable(30)
        var broken = true
        driver.ignored = "duplicate"
        driver.fault = { _, texts -> if (broken && texts.any { it != "duplicate" }) SQLException("trigger failed", "P0001") else null }
        start(listOf(point(0)))
        waitFor("attempt") { log.any { it.startsWith("Error writing batch") } }
        repeat(6) {
            publish(listOf(point(1, "duplicate")))
            Thread.sleep(700)
        }
        broken = false
        publish(listOf(point(2)))
        waitFor("values") { texts() == names(listOf(0, 2)) }
        assertEquals(0, skipped().size)
    }

    @Test
    fun logsRowsWhichTheDriverRejectsWithoutAnException() {
        createTable(30)
        driver.fault = { _, texts -> if (texts == listOf("v7")) SQLException("immense term", "22000") else null }
        driver.rejectedInBatch = "v7"
        start((0 until 20).map { point(it) })
        waitFor("skipped") { skipped().size == 1 }
        assertTrue(skipped().single().contains("immense term"))
        assertEquals(names((0 until 20) - 7), texts())
    }

    @Test
    fun replacesZeroCharactersForPostgreSQL() {
        createTable(30)
        driver.productName = "PostgreSQL"
        val insert = "INSERT INTO history (sys, nodeid, address, sourcetime, servertime, numericvalue, stringvalue, status) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
        val name = topic.copy(topicNode = "a\u0000b")
        start(listOf(point(1, "c\u0000d", "e\u0000f", name)), JsonObject().put("SqlCreateTable", false).put("SqlInsertStatement", insert))
        waitFor("value") { texts().size == 1 }
        assertEquals(listOf("a\uFFFDb|a\uFFFDb|c\uFFFDd|e\uFFFDf"), query("SELECT nodeid || '|' || address || '|' || stringvalue || '|' || status FROM history"))
    }

    @Test
    fun writesNumbersWhichAreNotFiniteAsText() {
        createTable(30)
        start(listOf(point(0, Double.POSITIVE_INFINITY), point(1, Float.NEGATIVE_INFINITY), point(2, Double.NaN), point(3, "1e999"), point(4, 1.5)))
        waitFor("values") { texts().size == 5 }
        assertEquals(listOf("Infinity", "-Infinity", "NaN", "1e999", null), texts())
        assertEquals(listOf(null, null, null, null, 1.5), query("SELECT numericvalue FROM history ORDER BY sourcetime").map { it?.toDouble() })
    }

    @Test
    fun countsWrittenAndRejectedValues() {
        createTable(30)
        start((0 until 20).map { point(it, status = if (it == 7) "x".repeat(31) else "Good") })
        waitFor("values") { texts().size == 19 }
        waitFor("counters") { jdbcLogger.metrics.valuesLost.get() == 1L && jdbcLogger.metrics.valuesOut.get() == 19L }
        assertEquals(20, jdbcLogger.metrics.valuesIn.get())
        assertTrue(jdbcLogger.metrics.writeFailures.get() > 0)
        assertEquals(State.Connected, jdbcLogger.connectionStatus.current.state)
    }

    @Test
    fun noticesALostConnectionWithoutValues() {
        createTable(30)
        start(listOf(point(1)), JsonObject().put("Password", "secret-1").put("Username", "SA")) {
            it.idleCheckTime = 20
            it.connectRetryPause = 50
        }
        waitFor("connection") { jdbcLogger.connectionStatus.isConnected }
        Thread.sleep(200)
        assertTrue(jdbcLogger.connectionStatus.isConnected) // an idle logger stays connected
        repeat(2) {
            driver.isReachable = false
            waitFor("connection loss") { jdbcLogger.connectionStatus.current.let { it.state == State.Disconnected && it.lastError!!.contains("unreachable") } }
            assertTrue(!jdbcLogger.connectionStatus.current.lastError!!.contains("secret-1"))
            driver.isReachable = true
            waitFor("connection") { jdbcLogger.connectionStatus.isConnected }
        }
        publish(listOf(point(2)))
        waitFor("value") { texts() == names(1..2) }
    }

}
