package at.rocworks.gateway.logger.iotdb

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.logger.LoggerQueueDisk
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.apache.tsfile.enums.TSDataType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.ServerSocket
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
        queue().let { queue ->
            queue.open()
            queue.add(point(intArrayOf(1, 2)))
            queue.add(point(Double.NaN))
            assertTrue(queue.getSize() > 0)
            queue.close()
        }
        val vertx = Vertx.vertx()
        try {
            val logger = IoTDBLogger(config())
            val id = vertx.deployVerticle(logger).get()
            logger.writeExecutor() // the writer thread waits for the connection
            vertx.undeploy(id).get()
        } finally {
            vertx.close().get()
        }
        queue().let { queue ->
            queue.open()
            assertEquals(0, queue.getSize())
            queue.close()
        }
    }
}
