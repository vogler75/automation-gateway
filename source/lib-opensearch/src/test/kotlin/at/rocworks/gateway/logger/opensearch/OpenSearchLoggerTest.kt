package at.rocworks.gateway.logger.opensearch

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.service.ServiceHandler
import com.sun.net.httpserver.HttpServer
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

class OpenSearchLoggerTest {
    @Volatile private var status = 200
    @Volatile private var gate = CountDownLatch(0) // the connection waits for it
    @Volatile private var failures = 0 // number of requests that fail
    private val maxBytes = 5000
    private val written = CopyOnWriteArrayList<String>()
    private val sizes = CopyOnWriteArrayList<Int>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also {
        it.createContext("/") { exchange ->
            gate.await(20, TimeUnit.SECONDS)
            exchange.sendResponseHeaders(status, -1)
            exchange.close()
        }
        it.createContext("/_bulk") { exchange ->
            val body = exchange.requestBody.readBytes()
            sizes.add(body.size)
            val documents = body.decodeToString().lines().filter { line -> "valueAsString" in line }.map { line -> JsonObject(line).getString("valueAsString") }
            val (code, answer) = when {
                body.size > maxBytes -> Pair(413, tooLarge)
                written.isNotEmpty() && failures-- > 0 -> Pair(503, """{"error":{"type":"unavailable","reason":"test"},"status":503}""")
                else -> {
                    written.addAll(documents)
                    val items = documents.map { """{"index":{"_index":"i","_id":"1","status":201}}""" }
                    Pair(200, """{"took":1,"errors":false,"items":[${items.joinToString(",")}]}""")
                }
            }
            exchange.responseHeaders.add("Content-Type", "application/json")
            if (answer.isEmpty()) exchange.sendResponseHeaders(code, -1) else {
                exchange.sendResponseHeaders(code, answer.length.toLong())
                exchange.responseBody.write(answer.toByteArray())
            }
            exchange.close()
        }
        it.start()
    }
    private var tooLarge = ""

    @AfterEach
    fun close() {
        server.stop(0)
    }

    private fun config() = JsonObject().put("Id", "test").put("Host", "http://127.0.0.1").put("Port", server.address.port)

    @Test
    fun `a refused login or a failing server is not a connection`() {
        val logger = OpenSearchLogger(config().put("Username", "u").put("Password", "wrong"))
        // 403: the user can be allowed to write only
        mapOf(200 to true, 401 to false, 403 to true, 404 to true, 503 to false).forEach { (code, connected) ->
            status = code
            assertEquals(connected, logger.open().succeeded()) { "$code" }
            assertEquals(connected, logger.isEnabled()) { "$code" }
            logger.close()
        }
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS)

    /** Writes the values in one block. */
    private fun write(values: List<String>): OpenSearchLogger {
        val topic = Topic.parseTopic("mqtt/demo/path/a")
        val vertx = Vertx.vertx()
        try {
            val subscribed = CompletableFuture<Unit>()
            vertx.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint())
            vertx.eventBus().consumer<JsonObject>("Mqtt/demo/Subscribe") { it.reply(JsonObject().put("Ok", true)); subscribed.complete(Unit) }
            ServiceHandler(vertx, Logger.getAnonymousLogger()).registerService("Mqtt", "demo", "Mqtt/demo").get()
            gate = CountDownLatch(1)
            val logger = OpenSearchLogger(config().put("Logging", JsonArray().add(JsonObject().put("Topic", topic.topicName))))
            vertx.deployVerticle(logger).get()
            subscribed.get(20, TimeUnit.SECONDS)
            values.forEach { vertx.eventBus().publish(topic.topicName, DataPoint(topic, TopicValue(it, sourceTime = Instant.now()))) }
            waitFor("queue") { logger.metrics.queue!!.getSize() == values.size }
            gate.countDown()
            waitFor("values, written $written") { logger.metrics.run { valuesOut.get() + valuesLost.get() } >= values.size }
            waitFor("commit") { logger.metrics.queue!!.getUnsavedCount() == 0 }
            return logger
        } finally {
            vertx.close().get()
        }
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: $what" }
            Thread.sleep(10)
        }
    }

    @Test
    fun `a block that is too large is sent in parts and only a value that is too large is skipped`() {
        val values = (0 until 50).map { if (it == 20) "x".repeat(maxBytes) else "$it".padEnd(500, '.') }
        // The error of OpenSearch itself, of a proxy, and an answer without a text
        listOf("""{"error":{"type":"too_large","reason":"test"},"status":413}""", "<html>Too large</html>", "").forEach {
            tooLarge = it
            written.clear()
            sizes.clear()
            val logger = write(values)
            assertEquals(values - values[20], written)
            assertEquals(listOf(49L, 1L), logger.metrics.run { listOf(valuesOut.get(), valuesLost.get()) })
            assertTrue(sizes.size < 50) { "${sizes.size} requests" }
        }
    }

    @Test
    fun `parts that are written are not sent again after an error`() {
        failures = 2
        val values = (0 until 20).map { "$it".padEnd(500, '.') }
        write(values)
        assertEquals(values, written)
        assertTrue(failures < 0)
    }
}
