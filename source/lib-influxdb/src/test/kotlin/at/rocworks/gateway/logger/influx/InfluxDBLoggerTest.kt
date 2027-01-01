package at.rocworks.gateway.logger.influx

import at.rocworks.gateway.core.service.ConnectionStatus.State
import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.service.ComponentLogger
import at.rocworks.gateway.core.service.ServiceHandler
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.net.InetSocketAddress
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

@Timeout(60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class InfluxDBLoggerTest {
    companion object {
        init {
            // Otherwise each response with a body takes 40 ms
            System.setProperty("sun.net.httpserver.nodelay", "true")
        }
    }

    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val topic = Topic.parseTopic("opc/demo/node/i=1")
    private val subscriptions = AtomicInteger()
    private val startTime = Instant.parse("2026-01-01T00:00:00Z")

    private val id = "influx-${UUID.randomUUID()}"
    private val influx = FakeInfluxDB()
    private val log = CopyOnWriteArrayList<String>()
    private val logHandler = object : Handler() {
        override fun publish(record: LogRecord) { log.add(record.message) }
        override fun flush() {}
        override fun close() {}
    }
    private val componentLoggers = listOf("InfluxDBLoggerV1", "InfluxDBLoggerV2").map { ComponentLogger.getLogger(it, id) }

    private class Reply(val status: Int, val body: String = "", val headers: Map<String, String> = mapOf())

    /** Plays InfluxDB 1 and 2, and can be stopped and started again on the same port */
    private inner class FakeInfluxDB {
        private var server: HttpServer? = null
        private var threads: ExecutorService? = null
        var port = 0
        val lines: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val requests = CopyOnWriteArrayList<Pair<Long, Int>>() // time and number of lines of the write requests
        val queries = CopyOnWriteArrayList<String>()
        val signIns = AtomicInteger()
        val released = CountDownLatch(1)
        @Volatile var isRejected: (String) -> Boolean = { false }
        /** Null writes the lines */
        @Volatile var fault: (HttpExchange, List<String>) -> Reply? = { _, _ -> null }
        @Volatile var onPing: () -> Unit = {}

        fun start() {
            threads = Executors.newCachedThreadPool()
            server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0).also {
                it.executor = threads
                it.createContext("/", ::handle)
                it.start()
                port = it.address.port
            }
        }

        fun stop() {
            server?.stop(0)
            threads?.shutdownNow()
            server = null
        }

        private fun handle(exchange: HttpExchange) = exchange.use {
            val body = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
            val path = exchange.requestURI.path
            val reply = when {
                path == "/ping" -> { onPing(); Reply(204) }
                path == "/query" -> { queries.add(exchange.requestURI.query + body); Reply(200, """{"results":[{"statement_id":0}]}""") }
                path == "/api/v2/signin" -> Reply(204, headers = mapOf("Set-Cookie" to "session=${signIns.incrementAndGet()}"))
                path == "/write" || path == "/api/v2/write" -> write(exchange, body.split("\n"), path == "/write")
                else -> Reply(204)
            }
            reply.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
            val bytes = reply.body.toByteArray()
            if (reply.status > 0) exchange.sendResponseHeaders(reply.status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (reply.status > 0 && bytes.isNotEmpty()) exchange.responseBody.write(bytes)
        }

        private fun write(exchange: HttpExchange, received: List<String>, isV1: Boolean): Reply {
            requests.add(System.nanoTime() to received.size)
            fault(exchange, received)?.let { return it }
            val (rejected, accepted) = received.partition(isRejected)
            lines.addAll(accepted)
            val message = "partial write: field type conflict: input field \"value\" dropped=${rejected.size}"
            return when {
                rejected.isEmpty() -> Reply(204)
                isV1 -> Reply(400, JsonObject().put("error", message).encode())
                else -> Reply(422, JsonObject().put("code", "unprocessable entity").put("message", message).encode())
            }
        }

        fun texts() = lines.mapNotNull { Regex("text=\"(.*)\" ").find(it)?.groupValues?.get(1) }.toSet()
    }

    @BeforeEach
    fun before() {
        componentLoggers.forEach { it.addHandler(logHandler) }
        vertx.eventBus().consumer<JsonObject>("Opc/demo/Subscribe") { subscriptions.incrementAndGet(); it.reply(JsonObject().put("Ok", true)) }
        vertx.eventBus().consumer<JsonObject>("Opc/demo/Unsubscribe") { it.reply(JsonObject().put("Ok", true)) }
        ServiceHandler(vertx, Logger.getAnonymousLogger()).registerService("Opc", "demo", "Opc/demo").get()
        influx.start()
    }

    @AfterEach
    fun after() {
        influx.released.countDown()
        vertx.close().get()
        influx.stop()
        componentLoggers.forEach { it.removeHandler(logHandler) }
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS)

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "$what, ${influx.lines.size} lines, log: ${log.takeLast(10)}" }
            Thread.sleep(10)
        }
    }

    private fun point(number: Int, value: Any = "v$number", time: Instant = startTime.plusSeconds(number.toLong())) =
        DataPoint(topic, TopicValue(value, "Good", time, startTime))

    private fun points(numbers: Iterable<Int>) = numbers.map { point(it) }

    private fun names(numbers: Iterable<Int>) = numbers.map { "v$it" }.toSet()

    private fun publish(points: List<DataPoint>) {
        points.forEach { vertx.eventBus().publish(it.topic.topicName, it) }
        val received = CountDownLatch(1)
        val consumer = vertx.eventBus().consumer<DataPoint>("end") { received.countDown() }
        vertx.eventBus().publish("end", points.first())
        assertTrue(received.await(5, TimeUnit.SECONDS))
        consumer.unregister().get()
        Thread.sleep(50)
    }

    private fun start(version: Int, config: JsonObject = JsonObject(), change: (InfluxDBLoggerBase<*>) -> Unit = {}): String {
        val logger = InfluxDBLogger.create(
            JsonObject()
                .put("Id", id)
                .put("Version", version)
                .put("Url", "http://127.0.0.1:${influx.port}")
                .put("Database", "plant")
                .put("Org", "example")
                .put("Bucket", "plant")
                .put("Token", "secret")
                .put("Logging", JsonArray().add(JsonObject().put("Topic", topic.topicName)))
                .mergeIn(config)
        ) as InfluxDBLoggerBase<*>
        logger.retryPause = 20
        logger.maxRetryPause = 100
        logger.connectRetryPause = 50
        change(logger)
        influxLogger = logger
        val before = subscriptions.get()
        val deployment = vertx.deployVerticle(logger).get()
        waitFor("subscription") { subscriptions.get() > before }
        return deployment
    }

    private lateinit var influxLogger: InfluxDBLoggerBase<*>

    private fun skipped() = log.filter { it.contains("skipped, it can not be written") }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun keepsTheValuesWhileTheDatabaseIsUnreachable(version: Int) {
        start(version)
        publish(points(0 until 10))
        waitFor("values before") { influx.texts() == names(0 until 10) }
        influx.stop()
        publish(points(10 until 60))
        waitFor("failure") { log.any { it.contains("Error writing batch") } }
        publish(points(60 until 110))
        Thread.sleep(300)
        influx.start()
        publish(points(110 until 120))
        waitFor("all values") { influx.texts() == names(0 until 120) }
        assertEquals(listOf<String>(), skipped())
        assertEquals(1, log.count { it.contains("Error writing batch") }, log.toString())
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun writesWhenTheDatabaseIsStartedLater(version: Int) {
        influx.stop()
        start(version)
        publish(points(0 until 10))
        waitFor("failed attempts") { log.count { it.contains("connect failed") } >= 2 }
        influx.start()
        waitFor("values") { influx.texts() == names(0 until 10) }
    }

    @ParameterizedTest
    @CsvSource(
        "1,500", "1,429", "1,403", "1,404",
        "2,503", "2,401", "2,404", "2,502"
    )
    fun keepsTheValuesWhenTheServerCanNotWrite(version: Int, status: Int) {
        val open = CountDownLatch(1)
        influx.fault = { _, _ -> if (open.count > 0) Reply(status, """{"error":"not now","message":"not now"}""") else null }
        start(version)
        publish(points(0 until 20))
        waitFor("attempts") { influx.requests.size >= 8 }
        open.countDown()
        waitFor("values") { influx.texts() == names(0 until 20) }
        assertEquals(listOf<String>(), skipped())
        assertTrue(log.any { it.contains("HTTP $status not now") }, log.toString())
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun keepsTheValuesWhenSomethingElseAnswers(version: Int) {
        val open = CountDownLatch(1)
        influx.fault = { _, _ -> if (open.count > 0) Reply(400, "Client sent an HTTP request to an HTTPS server.") else null }
        start(version)
        publish(points(0 until 20))
        waitFor("attempts") { influx.requests.size >= 8 }
        open.countDown()
        waitFor("values") { influx.texts() == names(0 until 20) }
        assertEquals(listOf<String>(), skipped())
    }

    @Test
    fun waitsAsLongAsTheServerDemands() {
        influx.fault = { _, _ -> if (influx.requests.size == 1) Reply(429, headers = mapOf("Retry-After" to "1")) else null }
        start(2)
        publish(points(0 until 1))
        waitFor("values") { influx.texts() == names(0 until 1) }
        assertTrue(influx.requests[1].first - influx.requests[0].first >= 1_000_000_000)
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun skipsOnlyTheValuesWhichTheDatabaseRejects(version: Int) {
        val bad = setOf(0, 57, 58, 199)
        influx.isRejected = { line -> bad.any { line.contains("\"v$it\"") } }
        influx.onPing = { influx.released.await() }
        start(version)
        publish(points(0 until 200))
        influx.released.countDown() // the values are written as one block
        waitFor("values") { influx.texts() == names((0 until 200) - bad) && skipped().size == 4 }
        publish(points(200 until 210))
        waitFor("next values") { influx.texts() == names((0 until 210) - bad) }
        assertEquals(200, influx.requests.first().second)
        assertTrue(skipped().all { it.contains(topic.topicName) && it.contains("field type conflict") }, skipped().toString())
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun doesNotSplitABlockWhichIsRejectedCompletely(version: Int) {
        influx.isRejected = { true }
        influx.onPing = { influx.released.await() }
        start(version)
        publish(points(0 until 200))
        influx.released.countDown()
        waitFor("skipped") { skipped().isNotEmpty() }
        Thread.sleep(100)
        assertEquals(listOf(200), influx.requests.map { it.second })
        assertEquals(10, skipped().size)
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun splitsRequestsWhichAreTooLarge(version: Int) {
        influx.fault = { _, lines -> if (lines.sumOf { it.length } > 2000) Reply(413, "<html>too large</html>") else null }
        start(version)
        publish(points(0 until 100) + point(100, "x".repeat(3000)) + points(101 until 110))
        waitFor("values") { influx.texts() == names((0 until 110) - 100) && skipped().size == 1 }
    }

    @ParameterizedTest
    @CsvSource("1,500", "2,500", "1,0", "2,0") // 0 closes the connection
    fun skipsAValueWhichAlwaysFailsWhileOthersAreWritten(version: Int, status: Int) {
        influx.fault = { _, lines -> if (lines.any { it.contains("poison") }) Reply(status, "crash") else null }
        start(version)
        publish(points(0 until 50) + point(50, "poison") + points(51 until 100))
        var next = 100
        waitFor("skipped") {
            publish(points(next until ++next))
            skipped().isNotEmpty()
        }
        waitFor("values") { influx.texts() == names((0 until next) - 50) }
        assertEquals(1, skipped().size)
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun skipsManyValuesWhichAlwaysFail(version: Int) {
        influx.fault = { _, lines -> if (lines.any { it.contains("poison") }) Reply(500, "crash") else null }
        start(version)
        publish((0 until 30).map { point(it, "poison$it") } + points(30 until 60))
        var next = 60
        waitFor("end of the block") {
            publish(points(next until ++next))
            log.any { it.contains("Values are written again") }
        }
        waitFor("values") { influx.texts() == names(30 until next) }
        assertEquals(10, skipped().size)
    }

    @ParameterizedTest
    @CsvSource("1,502", "2,502", "1,500", "2,500", "1,0", "2,0")
    fun keepsAValueWhichFailsOftenButNotAlways(version: Int, status: Int) {
        influx.fault = { _, lines ->
            if (lines.any { it.contains("\"v0\"") } && influx.lines.size < 15) Reply(status, "Bad Gateway") else null
        }
        start(version)
        publish(points(0..0))
        waitFor("failure") { influx.requests.isNotEmpty() }
        var next = 1
        waitFor("value") {
            publish(points(next until ++next))
            influx.texts().contains("v0")
        }
        waitFor("values") { influx.texts() == names(0 until next) }
        assertEquals(listOf<String>(), skipped())
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun keepsTheValuesWhenEverySecondRequestFails(version: Int) {
        influx.fault = { _, _ -> if (influx.requests.size % 2 == 1) Reply(502, "Bad Gateway") else null }
        start(version)
        for (number in 0 until 60) publish(points(number..number))
        waitFor("values") { influx.texts() == names(0 until 60) }
        assertEquals(listOf<String>(), skipped())
        assertEquals(1, log.count { it.contains("Error writing batch") }, log.toString())
        assertTrue(log.count { it.contains("Values are written again") } <= 1, log.toString())
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun writesNumbersWhichAreNotFiniteAsText(version: Int) {
        start(version)
        publish(listOf(point(0, Double.NaN), point(1, Double.POSITIVE_INFINITY), point(2, Float.NEGATIVE_INFINITY), point(3, 1.5)))
        waitFor("values") { influx.lines.size == 4 }
        assertEquals(setOf("NaN", "Infinity", "-Infinity"), influx.texts())
        assertTrue(influx.lines.any { it.contains(" value=1.5 ") })
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun survivesATimeWhichCanNotBeConverted(version: Int) {
        start(version)
        publish(listOf(point(0), point(1, time = Instant.MAX), point(2)))
        waitFor("values") { influx.texts().containsAll(names(listOf(0, 2))) }
        publish(points(3..3))
        waitFor("next value") { influx.texts().containsAll(names(listOf(0, 2, 3))) }
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun keepsAllEventsWithTheSameTime(version: Int) {
        val events = Topic.parseTopic("opc/demo/event/i=2253")
        start(version, JsonObject().put("Logging", JsonArray().add(JsonObject().put("Topic", events.topicName))))
        publish((0 until 100).map { DataPoint(events, TopicValue(JsonObject().put("EventId", "$it"), "Good", startTime.plusNanos(it * 1000L), startTime)) })
        waitFor("events") { influx.lines.size == 100 }
        val times = influx.lines.associate { line ->
            val (event, time) = Regex("EventId\\W+(\\d+).* (\\d+)$").find(line)!!.destructured
            event.toInt() to time.take(13).toLong() // some requests have nanoseconds
        }
        assertEquals((0 until 100).associateWith { startTime.toEpochMilli() + it }, times)
    }

    @Test
    fun createsADeletedDatabaseAgain() {
        influx.fault = { _, _ -> if (influx.queries.size < 2) Reply(404, """{"error":"database not found: \"plant\""}""") else null }
        start(1)
        publish(points(0 until 10))
        waitFor("values") { influx.texts() == names(0 until 10) }
        assertTrue(influx.queries.all { it.contains("CREATE+DATABASE+plant") })
    }

    @Test
    fun signsInAgainWhenTheSessionHasExpired() {
        var valid = "session=1"
        influx.fault = { exchange, _ ->
            if (exchange.requestHeaders.getFirst("Cookie") == valid) null else Reply(401, """{"message":"unauthorized access"}""")
        }
        start(2, JsonObject().put("Username", "gateway").put("Password", "secret"))
        publish(points(0 until 10))
        waitFor("values") { influx.texts() == names(0 until 10) }
        valid = "session=2"
        publish(points(10 until 20))
        waitFor("next values") { influx.texts() == names(0 until 20) }
        assertEquals(2, influx.signIns.get())
    }

    @Test
    fun reportsMissingSettings() {
        val deployment = start(2, JsonObject().put("Bucket", ""))
        waitFor("message") { log.count { it.contains("Org and Bucket are required") } >= 2 }
        vertx.undeploy(deployment).get()
    }

    @Test
    fun reportsAnEmptyDatabaseName() {
        start(1, JsonObject().put("Database", ""))
        publish(points(0 until 10))
        waitFor("message") { log.count { it.contains("The option Database is empty") } >= 2 }
        assertEquals(listOf<String>(), skipped())
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun stopsWhileItConnects(version: Int) {
        val connecting = CountDownLatch(1)
        influx.onPing = { connecting.countDown(); influx.released.await() }
        val deployment = start(version)
        assertTrue(connecting.await(5, TimeUnit.SECONDS))
        assertStopsPromptly(deployment)
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun stopsDuringAPause(version: Int) {
        influx.fault = { _, _ -> Reply(503, headers = mapOf("Retry-After" to "30")) }
        val deployment = start(version)
        publish(points(0 until 10))
        waitFor("failure") { log.any { it.contains("Error writing batch") } }
        assertStopsPromptly(deployment)
        assertEquals(1, influx.requests.size)
    }

    private fun assertStopsPromptly(deployment: String) {
        val begin = System.nanoTime()
        vertx.undeploy(deployment).get()
        assertTrue(System.nanoTime() - begin < 2_000_000_000)
        assertFalse(log.any { it.contains("still busy") })
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun keepsTheValuesInADiskQueueOverARestart(version: Int, @TempDir directory: File) {
        val config = JsonObject().put("WriteParameters", JsonObject()
            .put("QueueType", "DISK").put("DiskPath", directory.path).put("QueueSize", 1_000_000))
        influx.fault = { _, _ -> Reply(503) }
        val deployment = start(version, config)
        publish(points(0 until 50))
        waitFor("failure") { influx.requests.isNotEmpty() }
        vertx.undeploy(deployment).get()
        influx.fault = { _, _ -> null }
        start(version, config)
        waitFor("values") { influx.texts() == names(0 until 50) }
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun reportsConnectionAndCounters(version: Int) {
        start(version)
        influx.isRejected = { it.contains("\"v3\"") }
        publish(points(0 until 10))
        val metrics = influxLogger.metrics
        waitFor("counters") { metrics.valuesOut.get() == 9L && metrics.valuesLost.get() == 1L }
        assertEquals(10, metrics.valuesIn.get())
        assertEquals(State.Connected, influxLogger.connectionStatus.current.state)
        influx.stop()
        publish(points(10 until 20))
        waitFor("connection loss") { influxLogger.connectionStatus.current.state == State.Disconnected }
        assertTrue(metrics.writeFailures.get() > 0)
        influx.start()
        waitFor("connection") { influxLogger.connectionStatus.isConnected }
        waitFor("values") { metrics.valuesOut.get() == 19L }
    }

}
