package at.rocworks.gateway.logger.influx

import at.rocworks.gateway.core.data.DataPoint
import com.influxdb.client.InfluxDBClient
import com.influxdb.client.InfluxDBClientFactory
import com.influxdb.client.InfluxDBClientOptions
import com.influxdb.client.domain.WritePrecision
import com.influxdb.client.internal.InfluxDBClientImpl
import com.influxdb.client.write.Point

import io.vertx.core.json.JsonObject
import java.util.logging.Level
import java.util.logging.Logger

class InfluxDBLoggerV2(config: JsonObject) : InfluxDBLoggerBase<InfluxDBClient>(config) {
    private val token = config.getString("Token") ?: ""
    private val org = config.getString("Org") ?: ""
    private val bucket = config.getString("Bucket") ?: ""
    private val measurement = config.getString("Measurement") ?: ""

    companion object {
        // It logs a stack trace for each attempt to sign in while the server is not reachable
        private val clientLogger = Logger.getLogger(InfluxDBClientImpl::class.java.name).also { it.level = Level.SEVERE }
    }

    override fun createClient(http: InfluxDBHttp): InfluxDBClient {
        require(url.isNotEmpty()) { "The option Url is missing" }
        val builder = InfluxDBClientOptions.builder().okHttpClient(http.clientBuilder()).url(url)
        if (username.isNotEmpty())
            builder.authenticate(username, password.toCharArray())
        else if (token.isNotEmpty())
            builder.authenticateToken(token.toCharArray())
        // The URL can contain them too
        if (org.isNotEmpty()) builder.org(org)
        if (bucket.isNotEmpty()) builder.bucket(bucket)
        val options = builder.build()
        require(!options.org.isNullOrEmpty() && !options.bucket.isNullOrEmpty()) { "The options Org and Bucket are required" }
        return InfluxDBClientFactory.create(options)
    }

    override fun closeClient(client: InfluxDBClient) = client.close()

    // In contrast to ping it fails without a response. Every response is fine, a proxy can refuse this path.
    override fun checkConnection(client: InfluxDBClient): String = client.version()

    // The client does not sign in again when its session has expired
    override fun repairAccess(status: Int) {
        if (status == 401 && username.isNotEmpty()) replaceClient()
    }

    private fun influxPointOf(dp: DataPoint): Point {
        val point = Point.measurement(if (measurement.isNotEmpty()) measurement else dp.topic.systemName)
            .time(dp.value.sourceTime(), WritePrecision.MS)
            .addTag("tag", dp.topic.getBrowsePathOrNode().toString()) // TODO: add topicName, topicType, topicNode, ...
            .addTag("address", dp.topic.topicNode)
            .addTag("status", dp.value.statusAsString())

        val numeric: Double? = numberOf(dp)
        if (numeric != null) {
            //logger.debug("topic [$topic] numeric [$numeric]")
            point.addField("value", numeric)
        } else {
            //logger.debug("topic [$topic] text [${value.valueAsString()}]")
            point.addField("text", dp.value.valueAsString())
        }

        return point
    }

    override fun lineOf(dp: DataPoint): String = influxPointOf(dp).toLineProtocol()

    override fun writeLines(client: InfluxDBClient, lines: String) =
        client.writeApiBlocking.writeRecord(WritePrecision.MS, lines)

    override fun queryExecutor(
        system: String,
        nodeId: String,
        fromTimeMS: Long,
        toTimeMS: Long,
        result: (Boolean, List<List<Any?>>?) -> Unit
    ) {
        val fromTimeNano = fromTimeMS * 1_000_000
        val toTimeNano = toTimeMS * 1_000_000
        try {
            session?.queryApi?.let { api ->
                val data = api.query(
                    """
                    from(bucket: "$bucket")
                        |> range(start: $fromTimeNano, stop: $toTimeNano)
                        |> filter(fn: (r) => r["_measurement"] == "$system")
                        |> filter(fn: (r) => r["address"] == "$nodeId")
                        |> keep(columns: ["_time", "servertime", "_value", "text", "status"])
                    """.trimIndent()
                ).firstOrNull()?.let { table ->
                    table.records.map { record ->
                        listOf(
                            record.getValueByKey("_time"),
                            record.getValueByKey("servertime"),
                            record.getValueByKey("_value"),
                            record.getValueByKey("text"),
                            record.getValueByKey("status")
                        )
                    }
                }
                result(data != null, data)
            } ?: result(false, null)
        } catch (e: Exception) {
            logger.severe("Error executing query [${e.message}]")
            result(false, null)
        }
    }
}