package at.rocworks.gateway.logger

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.service.ConnectionStatus.State
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonObject
import io.vertx.core.net.NetServer
import io.vertx.core.parsetools.RecordParser
import org.apache.kafka.common.message.ApiVersionsResponseData
import org.apache.kafka.common.message.MetadataResponseData
import org.apache.kafka.common.protocol.ApiKeys
import org.apache.kafka.common.protocol.MessageUtil
import org.apache.kafka.common.requests.RequestHeader
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

/** Runs the logger against a server that only answers the requests for the connection and the topic. */
class KafkaLoggerTest {
    private companion object {
        const val METADATA_VERSION: Short = 8
    }

    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }

    @AfterEach
    fun close() {
        vertx.close().get()
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: $what" }
            Thread.sleep(5)
        }
    }

    private fun startBroker(port: Int = 0): NetServer = vertx.createNetServer().connectHandler { socket ->
        val parser = RecordParser.newFixed(4)
        var size = -1
        parser.handler { buffer ->
            if (size < 0) {
                size = buffer.getInt(0)
                parser.fixedSizeMode(size)
            } else {
                size = -1
                parser.fixedSizeMode(4)
                answer(buffer, socket.localAddress().port())?.let { socket.write(it) }
            }
        }
        socket.handler(parser)
    }.listen(port, "127.0.0.1").get()

    private fun answer(request: Buffer, port: Int): Buffer? {
        val header = RequestHeader.parse(ByteBuffer.wrap(request.bytes))
        val answer = when (header.apiKey()) {
            ApiKeys.API_VERSIONS -> ApiVersionsResponseData().also { data ->
                fun add(key: ApiKeys, version: Short) = data.apiKeys().add(
                    ApiVersionsResponseData.ApiVersion().setApiKey(key.id).setMinVersion(version).setMaxVersion(version))
                add(ApiKeys.METADATA, METADATA_VERSION)
                add(ApiKeys.PRODUCE, ApiKeys.PRODUCE.latestVersion())
                add(ApiKeys.API_VERSIONS, header.apiVersion())
            }
            ApiKeys.METADATA -> MetadataResponseData().setControllerId(1).also { data ->
                data.brokers().add(MetadataResponseData.MetadataResponseBroker().setNodeId(1).setHost("127.0.0.1").setPort(port))
                data.topics().add(MetadataResponseData.MetadataResponseTopic().setName("values").setPartitions(listOf(
                    MetadataResponseData.MetadataResponsePartition().setPartitionIndex(0).setLeaderId(1)
                        .setReplicaNodes(listOf(1)).setIsrNodes(listOf(1)))))
            }
            else -> return null
        }
        val response = header.toResponseHeader()
        val head = MessageUtil.toByteBufferAccessor(response.data(), response.headerVersion()).buffer()
        val body = MessageUtil.toByteBufferAccessor(answer, header.apiVersion()).buffer()
        return Buffer.buffer().appendInt(head.remaining() + body.remaining()).appendBytes(MessageUtil.byteBufferToArray(head))
            .appendBytes(MessageUtil.byteBufferToArray(body))
    }

    @Test
    fun `an idle logger is connected again although the brokers were unknown for a while`() {
        val broker = startBroker()
        val port = broker.actualPort()
        val configs = JsonObject().put("bootstrap.servers", "127.0.0.1:$port").put("linger.ms", 0)
            .put("request.timeout.ms", 200).put("delivery.timeout.ms", 300).put("max.block.ms", 300)
            .put("reconnect.backoff.max.ms", 50)
        val logger = KafkaLogger(
            JsonObject().put("Id", "kafka" + System.nanoTime()).put("TopicName", "values").put("Configs", configs)
        )
        logger.connectRetryPause = 100
        vertx.deployVerticle(logger).get()
        waitFor("connection") { logger.connectionStatus.isConnected }

        broker.close().get()
        configs.put("bootstrap.servers", "unknown") // the next producer can't be created
        val topic = Topic.parseTopic("opc/demo/node/i=1")
        logger.publish(topic, Buffer.buffer(TopicValue(1).valueAsString()))
        waitFor("connection loss") { logger.connectionStatus.current.state == State.Disconnected }
        waitFor("failed check") { logger.connectionStatus.current.lastError!!.contains("bootstrap.servers") }
        assertEquals(1, logger.metrics.valuesLost.get())

        startBroker(port)
        configs.put("bootstrap.servers", "127.0.0.1:$port")
        waitFor("connection") { logger.connectionStatus.isConnected }
        vertx.undeploy(logger.deploymentID()).get()
        assertEquals(State.Stopped, logger.connectionStatus.current.state)
    }

    @Test
    fun `the last stop waits for the values that are on their way`() {
        val configs = JsonObject().put("bootstrap.servers", "127.0.0.1:${startBroker().actualPort()}").put("linger.ms", 0)
            .put("request.timeout.ms", 200).put("delivery.timeout.ms", 300)
        val logger = KafkaLogger(
            JsonObject().put("Id", "kafka" + System.nanoTime()).put("TopicName", "values").put("Configs", configs)
        )
        vertx.deployVerticle(logger).get()
        waitFor("connection") { logger.connectionStatus.isConnected }
        logger.publish(Topic.parseTopic("opc/demo/node/i=1"), Buffer.buffer("1"))
        logger.isFinalStop = true
        vertx.undeploy(logger.deploymentID()).get()
        assertEquals(1, logger.metrics.valuesLost.get()) // the server never confirms it
    }

    @Test
    fun `the last stop does not wait forever`() {
        val configs = JsonObject().put("bootstrap.servers", "127.0.0.1:${startBroker().actualPort()}").put("linger.ms", 0)
        val logger = KafkaLogger(
            JsonObject().put("Id", "kafka" + System.nanoTime()).put("TopicName", "values").put("Configs", configs)
        )
        logger.closeTime = 300
        vertx.deployVerticle(logger).get()
        waitFor("connection") { logger.connectionStatus.isConnected }
        logger.publish(Topic.parseTopic("opc/demo/node/i=1"), Buffer.buffer("1"))
        logger.isFinalStop = true
        vertx.undeploy(logger.deploymentID()).get()
        waitFor("lost value") { logger.metrics.valuesLost.get() == 1L }
    }

    @Test
    fun `nothing goes on after the last stop without brokers`() {
        val port = ServerSocket(0).use { it.localPort }
        mapOf("values wait for the topic" to (60_000 to 300L), "a value fails during the stop" to (1_000 to 5_000L)).forEach { (name, times) ->
            val id = "kafka" + System.nanoTime()
            val configs = JsonObject().put("bootstrap.servers", "127.0.0.1:$port").put("client.id", id).put("max.block.ms", times.first)
            val logger = KafkaLogger(JsonObject().put("Id", id).put("TopicName", "values").put("Configs", configs))
            fun threads() = Thread.getAllStackTraces().keys.filter { it.name.endsWith(id) || it.name.endsWith("$id-check") }
            logger.closeTime = times.second
            logger.connectRetryPause = 100
            vertx.deployVerticle(logger).get()
            waitFor("producers") { threads().size == 2 }
            repeat(3) { logger.publish(Topic.parseTopic("opc/demo/node/i=1"), Buffer.buffer("1")) }
            logger.isFinalStop = true
            vertx.undeploy(logger.deploymentID()).get()
            waitFor("lost values: $name") { logger.metrics.valuesLost.get() == 3L }
            Thread.sleep(300)
            waitFor("end of the producers: $name") { threads().isEmpty() }
        }
    }
}
