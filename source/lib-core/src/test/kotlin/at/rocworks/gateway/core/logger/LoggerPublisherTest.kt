package at.rocworks.gateway.core.logger

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.eclipse.milo.opcua.stack.core.types.builtin.Matrix
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

class LoggerPublisherTest {
    @TempDir
    lateinit var directory: File

    private val values = listOf(1.5, Matrix(arrayOf(arrayOf(1, 2), arrayOf(3, 4))), arrayOf(Variant(1)), "last")

    private class TestPublisher(config: JsonObject) : LoggerPublisher(config) {
        val payloads = mutableListOf<Buffer>()
        override fun open(): Future<Unit> = Future.succeededFuture()
        override fun close(): Future<Unit> = Future.succeededFuture()
        override fun isEnabled() = false // the test calls the writer
        override fun publish(topic: Topic, payload: Buffer) { payloads.add(payload) }
        override fun publish(topics: List<Topic>, payload: Buffer) { payloads.add(payload) }
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)

    private fun queue() = LoggerQueueDisk("test", Logger.getAnonymousLogger(), 65536, 1000, 0, directory.path)

    private fun publish(format: String, bulk: Boolean): List<JsonObject> {
        queue().let { queue ->
            queue.open()
            values.forEach { queue.add(DataPoint(Topic.parseTopic("opc/demo/node/i=1"), TopicValue(it))) }
            queue.close()
        }
        val logger = TestPublisher(
            JsonObject().put("Id", "test").put("Format", format).put("BulkMessages", bulk)
                .put("WriteParameters", JsonObject().put("QueueType", "DISK").put("DiskPath", directory.path).put("QueueSize", 65536))
        )
        val vertx = Vertx.vertx()
        try {
            val id = vertx.deployVerticle(logger).get()
            logger.writeExecutor()
            vertx.undeploy(id).get()
        } finally {
            vertx.close().get()
        }
        queue().let { queue ->
            queue.open()
            assertEquals(0, queue.getSize(), "the block must be committed")
            queue.close()
        }
        return if (bulk) JsonArray(logger.payloads.single()).map { it as JsonObject } else logger.payloads.map { JsonObject(it) }
    }

    @Test
    fun sendsValuesWithoutAJsonFormAsText() {
        for (bulk in listOf(false, true)) {
            for (format in listOf("JSON", "JSONSIMPLE")) {
                val sent = publish(format, bulk).map { if (format == "JSON") it.getJsonObject("Value").getValue("value") else it.getValue("value") }
                assertEquals(listOf(1.5, values[1].toString(), "[${Variant(1)}]", "last"), sent, "$format $bulk")
            }
        }
    }
}
