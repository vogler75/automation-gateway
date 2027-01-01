package at.rocworks.gateway.logger.iotdb

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.logger.LoggerQueueDisk
import at.rocworks.gateway.core.service.ServiceHandler
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.apache.iotdb.common.rpc.thrift.TSStatus
import org.apache.iotdb.rpc.StatementExecutionException
import org.apache.iotdb.rpc.TSStatusCode
import org.apache.iotdb.session.Session
import org.apache.tsfile.enums.TSDataType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.ServerSocket
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

class IoTDBLoggerTest {
    @TempDir
    lateinit var directory: File

    private val topic = Topic.parseTopic("mqtt/demo/path/plant/state")

    private fun point(value: Any?) = DataPoint(topic, TopicValue(value))

    private fun config() = JsonObject()
        .put("Id", "test")
        .put("Host", "127.0.0.1")
        .put("Port", ServerSocket(0).use { it.localPort }) // nothing listens there
        .put("WriteParameters", JsonObject().put("QueueType", "DISK").put("DiskPath", directory.path).put("QueueSize", 65536))

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS)

    private fun queue() = LoggerQueueDisk("test", Logger.getAnonymousLogger(), 65536, 1000, 0, directory.path)

    @Test
    fun writesJsonAsText() {
        val logger = IoTDBLogger(config())
        val json = JsonObject().put("a", 1).put("b", JsonArray().add("x"))
        assertEquals(TSDataType.TEXT to """{"a":1,"b":["x"]}""", logger.getDataTypeAndValue(point(json)))
        assertEquals(TSDataType.TEXT to """[1,{"a":2}]""", logger.getDataTypeAndValue(point(JsonArray("""[1,{"a":2}]"""))))
    }

    @Test
    fun doesNotRepeatABlockWithoutWritableValues() {
        assertEquals(0, write(listOf(point(intArrayOf(1, 2)), point(Double.NaN))))
    }

    /** A database whose series have the type INT32 */
    private class NumberSession(private val code: TSStatusCode) : Session("127.0.0.1", 1) {
        val written = mutableListOf<Any>()
        var requests = 0

        override fun open() {}
        override fun close() {}

        override fun insertRecords(ids: List<String>, times: List<Long>, names: List<List<String>>, types: List<List<TSDataType>>, values: List<List<Any>>) {
            requests++
            ids.indices.forEach { insert(ids[it], types[it], values[it]) }
        }

        override fun insertRecord(id: String, time: Long, names: List<String>, types: List<TSDataType>, values: List<Any>) {
            requests++
            insert(id, types, values)
        }

        private fun insert(id: String, types: List<TSDataType>, values: List<Any>) {
            if (types.first() != TSDataType.INT32)
                throw StatementExecutionException(TSStatus(code.statusCode).setMessage("data type of $id.value is not consistent"))
            written.add(values.first())
        }
    }

    private val mixed = listOf(point(1), point(JsonArray("[1,2]")), point(2))

    @Test
    fun skipsOnlyValuesWithAnotherTypeThanTheirSeries() {
        val session = NumberSession(TSStatusCode.METADATA_ERROR)
        assertEquals(0, write(mixed, session))
        assertEquals(listOf<Any>(1, 1, 2), session.written)
    }

    @Test
    fun findsASkippedValueWithFewRequests() {
        val session = NumberSession(TSStatusCode.METADATA_ERROR)
        val points = (0 until 100).map { point(if (it == 60) JsonArray("[1,2]") else it) }
        assertEquals(0, write(points, session))
        assertEquals((0 until 100).toSet() - 60, session.written.toSet())
        assertTrue(session.requests <= 20) { "${session.requests} requests" }
    }

    /** A value from the history of an OPC UA server, or from a queue that had to wait, can be too old. */
    @Test
    fun skipsOnlyValuesThatAreOlderThanTheTtl() {
        val session = NumberSession(TSStatusCode.OUT_OF_TTL)
        assertEquals(0, write(mixed, session))
        assertEquals(listOf<Any>(1, 1, 2), session.written)
    }

    @Test
    fun repeatsTheBlockAfterOtherErrors() {
        assertTrue(write(mixed, NumberSession(TSStatusCode.SYSTEM_READ_ONLY)) > 0)
    }

    @Test
    fun writesEventsWithTheSameTimeToDifferentTimes() {
        val events = Topic.parseTopic("opc/demo/event/i=2253")
        val start = Instant.parse("2026-01-01T00:00:00Z")
        val written = LinkedBlockingQueue<Pair<Long, Any>>()
        val session = object : Session("127.0.0.1", 1) {
            override fun open() {}
            override fun close() {}
            override fun insertRecords(ids: List<String>, times: List<Long>, names: List<List<String>>, types: List<List<TSDataType>>, values: List<List<Any>>) {
                times.indices.forEach { written.add(times[it] to values[it].first()) }
            }
        }
        val vertx = Vertx.vertx()
        try {
            val subscribed = CompletableFuture<Unit>()
            vertx.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint())
            vertx.eventBus().consumer<JsonObject>("Opc/demo/Subscribe") { it.reply(JsonObject().put("Ok", true)); subscribed.complete(Unit) }
            ServiceHandler(vertx, Logger.getAnonymousLogger()).registerService("Opc", "demo", "Opc/demo").get()
            val config = config().put("WriteParameters", JsonObject()).put("Logging", JsonArray().add(JsonObject().put("Topic", events.topicName)))
            vertx.deployVerticle(IoTDBLogger(config).also { it.writeSession = session; it.readSession = session }).get()
            subscribed.get(20, TimeUnit.SECONDS)
            val values = (0 until 10).map { JsonObject().put("EventId", "$it") }
            values.forEach { vertx.eventBus().publish(events.topicName, DataPoint(events, TopicValue(it, sourceTime = start))) }
            assertEquals(values.mapIndexed { index, value -> start.toEpochMilli() + index to value.encode() }, values.map { written.poll(20, TimeUnit.SECONDS) })
        } finally {
            vertx.close().get()
        }
    }

    /** Returns the size of the queue afterwards. */
    private fun write(points: List<DataPoint>, session: Session? = null): Int {
        queue().let { queue ->
            queue.open()
            points.forEach { queue.add(it) }
            assertTrue(queue.getSize() > 0)
            queue.close()
        }
        val vertx = Vertx.vertx()
        try {
            val logger = IoTDBLogger(config())
            if (session != null) logger.writeSession = session
            val id = vertx.deployVerticle(logger).get()
            logger.writeExecutor() // the writer thread waits for the connection
            vertx.undeploy(id).get()
        } finally {
            vertx.close().get()
        }
        return queue().let { queue ->
            queue.open()
            queue.getSize().also { queue.close() }
        }
    }
}
