package at.rocworks.gateway.core.logger

import at.rocworks.gateway.core.data.BrowsePath
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import io.vertx.core.buffer.Buffer
import io.vertx.core.json.EncodeException
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.eclipse.tahu.message.SparkplugBPayloadEncoder
import org.eclipse.tahu.message.model.Metric
import org.eclipse.tahu.message.model.MetricDataType
import org.eclipse.tahu.message.model.SparkplugBPayload
import java.util.*
import kotlin.collections.LinkedHashMap

abstract class LoggerPublisher(config: JsonObject) : LoggerBase(config) {
    private fun getMessageFormat(): String = config.getString("Format", "JSON")
    private fun isBulkMessages(): Boolean = config.getBoolean("BulkMessages", false)

    private val usedWriteExecutor : () -> Unit

    // Receivers often take the last message as the current value
    override val fillGaps: Boolean get() = config.getBoolean("FillGaps", false)

    companion object {
        const val RAW = "RAW"
        const val JSON = "JSON"
        const val JSONSIMPLE = "JSONSIMPLE"
        const val SPARKPLUGB = "SPARKPLUGB"
    }

    private val soloPublisher: (DataPoint) -> Unit

    private val bulkPublisher: (List<DataPoint>) -> Unit

    init {
        soloPublisher = when (getMessageFormat().uppercase()) {
            RAW -> ::publishRawSolo
            JSON -> ::publishJsonDefaultSolo
            JSONSIMPLE -> ::publishJsonSimpleSolo
            SPARKPLUGB -> ::publishSpbSolo
            else -> ::unknownSoloFormat
        }

        bulkPublisher = when (getMessageFormat().uppercase()) {
            JSON -> ::publishJsonDefaultBulk
            JSONSIMPLE -> ::publishJsonSimpleBulk
            SPARKPLUGB -> ::publishSpbBulk
            else -> ::unknownBulkFormat
        }

        usedWriteExecutor = when(isBulkMessages()) {
            true -> ::writeExecutorBulk
            false -> ::writeExecutorSolo
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun unknownSoloFormat(points: DataPoint) {
        throw Exception("Unknown message format!")
    }

    @Suppress("UNUSED_PARAMETER")
    private fun unknownBulkFormat(points: List<DataPoint>) {
        throw Exception("Unknown bulk message format!")
    }

    abstract fun publish(topic: Topic, payload: Buffer)
    abstract fun publish(topics: List<Topic>, payload: Buffer)

    /** Called after all messages of a block are published. The block is repeated when it returns false. */
    protected open fun flush(): Boolean = true

    private fun writeExecutorSolo() {
        try {
            pollDatapointBlock(soloPublisher)
            if (flush()) commitDatapointBlock()
        } catch (e: Exception) {
            logger.severe("Error writing batch [${e.message}]")
            writeFailed()
            connectionStatus.error(e)
        }
    }

    private fun writeExecutorBulk() {
        val points = mutableListOf<DataPoint>()
        val size = pollDatapointBlock(points::add)
        if (size>0) {
            try {
                bulkPublisher(points)
                if (flush()) commitDatapointBlock()
            } catch (e: Exception) {
                logger.severe("Error writing batch [${e.message}]")
                writeFailed()
                connectionStatus.error(e)
            }
        }
    }

    override fun writeExecutor() {
        try {
            usedWriteExecutor()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // Format Raw
    private fun publishRawSolo(point: DataPoint) {
        val buffer = Buffer.buffer(point.value.value.toString())
        publish(point.topic, buffer)
    }

    // Some OPC UA types have no JSON form, for example matrices. They are sent as text, because an
    // exception would repeat the block forever.
    private fun encodeSolo(point: DataPoint, formatter: (DataPoint) -> JsonObject): Buffer = try {
        formatter(point).toBuffer()
    } catch (e: EncodeException) {
        formatter(withTextValue(point)).toBuffer()
    }

    private fun encodeBulk(points: List<DataPoint>, formatter: (DataPoint) -> JsonObject): Buffer = try {
        JsonArray(points.map(formatter)).toBuffer()
    } catch (e: EncodeException) {
        JsonArray(points.map { JsonObject(encodeSolo(it, formatter)) }).toBuffer()
    }

    private fun withTextValue(point: DataPoint): DataPoint {
        val value = point.value.value
        val text = if (value is Array<*>) value.contentDeepToString() else value.toString()
        return point.copy(value = point.value.copy(value = text))
    }

    // Format Json
    private fun formatterJsonDefaultObject(point: DataPoint): JsonObject =
        JsonObject()
            .put("Topic", point.topic.encodeToJson())
            .put("Value", point.value.encodeToJson())

    private fun publishJsonDefaultSolo(point: DataPoint) {
        publish(point.topic, encodeSolo(point, ::formatterJsonDefaultObject))
    }

    private fun publishJsonDefaultBulk(points: List<DataPoint>) {
        publish(points.map { it.topic }, encodeBulk(points, ::formatterJsonDefaultObject))
    }

    // Format JsonSimple
    private fun formatterJsonSimpleSoloObject(point: DataPoint): JsonObject {
        val payload = JsonObject()
        payload.put("nodeId", point.topic.topicNode)
        payload.put("systemName", point.topic.systemName)
        payload.put("topicName", point.topic.topicName)
        payload.put("browsePath", point.topic.getBrowsePathOrNode().toString())
        payload.put("sourceTime", point.value.sourceTimeAsISO())
        payload.put("serverTime", point.value.serverTimeAsISO())
        payload.put("sourceTimeMs", point.value.sourceTimeMs())
        payload.put("serverTimeMs", point.value.serverTimeMs())
        payload.put("value", point.value.valueAsObject())
        payload.put("valueAsString", point.value.valueAsString())
        payload.put("valueAsDouble", point.value.valueAsDouble())
        payload.put("statusCode", point.value.statusAsString())
        return payload
    }

    private fun publishJsonSimpleSolo(point: DataPoint) {
        publish(point.topic, encodeSolo(point, ::formatterJsonSimpleSoloObject))
    }

    private fun publishJsonSimpleBulk(points: List<DataPoint>) {
        publish(points.map { it.topic }, encodeBulk(points, ::formatterJsonSimpleSoloObject))
    }

    // Format SparkplugB
    private var spbSeq = 0
    private fun publishSpbSolo(point: DataPoint) {
        val payload = SparkplugBPayload.SparkplugBPayloadBuilder(spbSeq.toLong())
            .setTimestamp(Date())
            .setUuid(UUID.randomUUID().toString())
            .createPayload()
        formatterSpbMetric(point)?.let { payload.addMetric(it) }
        if (spbSeq++ == 255) spbSeq=0
        val buffer = Buffer.buffer(SparkplugBPayloadEncoder().getBytes(payload, false))
        publish(point.topic.copy(browsePath = BrowsePath(point.topic.getBrowsePathOrNode().toList().dropLast(1))), buffer)
    }

    private fun publishSpbBulk(points: List<DataPoint>) {
        val payload = SparkplugBPayload.SparkplugBPayloadBuilder(spbSeq.toLong())
            .setTimestamp(Date())
            .setUuid(UUID.randomUUID().toString())
            .createPayload()
        points.forEach { point -> formatterSpbMetric(point)?.let { payload.addMetric(it) } }
        if (spbSeq++ == 255) spbSeq=0
        val buffer = Buffer.buffer(SparkplugBPayloadEncoder().getBytes(payload, false))
        publish(points.map { point ->
            point.topic.copy(browsePath = BrowsePath(point.topic.getBrowsePathOrNode().toList().dropLast(1)))
        }, buffer)
    }

    private fun formatterSpbMetric(point: DataPoint): Metric? {
        try {
            if (point.value.value != null) {
                if (point.value.value is LinkedHashMap<*, *>) {
                    val map = point.value.value.entries.associate { item -> item.key.toString() to item.value }
                    return Metric.MetricBuilder(
                        point.topic.getMetricName(),
                        MetricDataType.String,
                        JsonObject(map).toString()
                    )
                        .timestamp(Date(point.value.sourceTime.toEpochMilli()))
                        .createMetric()
                } else {
                    val (type, value) = when (val value = point.value.value) {
                        is Boolean -> MetricDataType.Boolean to value
                        is Byte -> MetricDataType.Int8 to value
                        is Short -> MetricDataType.Int16 to value
                        is Int -> MetricDataType.Int32 to value
                        is Long -> MetricDataType.Int64 to value
                        is Float -> MetricDataType.Float to value
                        is Double -> MetricDataType.Double to value
                        is String -> MetricDataType.String to value
                        is Date -> MetricDataType.DateTime to value
                        is UUID -> MetricDataType.UUID to value.toString()
                        is JsonArray -> MetricDataType.String to value.encode()
                        is JsonObject -> MetricDataType.String to value.encode()
                        else -> MetricDataType.Unknown to null
                    }
                    if (type != MetricDataType.Unknown) {
                        return Metric.MetricBuilder(point.topic.getMetricName(), type, value)
                            .timestamp(Date(point.value.sourceTime.toEpochMilli()))
                            .createMetric()
                    } else {
                        logger.warning("Unhandled datatype ${point.value.dataTypeName()} for ${point.topic.getBrowsePathOrNode()}! value: ${point.value.value}")
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return null
    }
}