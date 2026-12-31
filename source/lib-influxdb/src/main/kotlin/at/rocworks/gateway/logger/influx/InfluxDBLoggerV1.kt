package at.rocworks.gateway.logger.influx

import at.rocworks.gateway.core.data.DataPoint

import io.vertx.core.json.JsonObject
import java.util.concurrent.TimeUnit

import org.influxdb.InfluxDB
import org.influxdb.InfluxDBException
import org.influxdb.InfluxDBFactory
import org.influxdb.InfluxDBIOException
import org.influxdb.dto.*


class InfluxDBLoggerV1(config: JsonObject) : InfluxDBLoggerBase<InfluxDB>(config) {
    private val database = config.getString("Database") ?: "test"

    override fun createClient(http: InfluxDBHttp): InfluxDB {
        require(database.isNotEmpty()) { "The option Database is empty" }
        val client = if (username.isEmpty())
            InfluxDBFactory.connect(url, http.clientBuilder())
        else
            InfluxDBFactory.connect(url, username, password, http.clientBuilder())
        client.setLogLevel(InfluxDB.LogLevel.NONE)
        client.setDatabase(database)
        return client
    }

    override fun closeClient(client: InfluxDB) = client.close()

    override fun checkConnection(client: InfluxDB): String {
        val version = client.ping().version
        // The database can exist already, and the user is only allowed to write
        createDatabase(client)?.let { logger.warning("Create database failed [$it]") }
        return version
    }

    /** Returns the error if the server refuses it. */
    private fun createDatabase(client: InfluxDB): String? =
        try {
            val result = client.query(Query("CREATE DATABASE $database"))
            result.error ?: result.results?.firstNotNullOfOrNull { it.error }
        } catch (e: InfluxDBIOException) {
            throw e
        } catch (e: InfluxDBException) {
            e.message
        }

    // The database was deleted, or it could not be created before
    override fun repairAccess(status: Int) {
        if (status == 404) session?.let(::createDatabase)
    }

    private fun influxPointOf(dp: DataPoint): Point {
        val point = Point.measurement(dp.topic.systemName) // TODO: configurable measurement name
            .time(dp.value.sourceTime().toEpochMilli(), TimeUnit.MILLISECONDS)
            .tag("tag", dp.topic.getBrowsePathOrNode().toString()) // TODO: add topicName, topicType, topicNode, ...
            .tag("address", dp.topic.topicNode)
            .tag("status", dp.value.statusAsString())

        val numeric: Double? = numberOf(dp)
        if (numeric != null) {
            //logger.debug("topic [$topic] numeric [$numeric]")
            point.addField("value", numeric)
        } else {
            //logger.debug("topic [$topic] text [${value.valueAsString()}]")
            point.addField("text", dp.value.valueAsString())
        }

        return point.build()
    }

    override fun lineOf(dp: DataPoint): String = influxPointOf(dp).lineProtocol()

    override fun writeLines(client: InfluxDB, lines: String) =
        client.write(database, null, InfluxDB.ConsistencyLevel.ONE, TimeUnit.NANOSECONDS, lines)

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
            val data = session?.let { s ->
                val sql = """
                SELECT time, servertime, value, text, status 
                FROM "$system" 
                WHERE "address" = '$nodeId' 
                AND time >= $fromTimeNano AND time <= $toTimeNano 
                """.trimIndent()
                s.query(Query(sql)).let { query ->
                    query.results.getOrNull(0)
                        ?.series?.getOrNull(0)
                        ?.values?.map {
                            listOf(
                                it.component1(),
                                it.component2(),
                                it.component3() ?: it.component4(),
                                it.component5()
                            )
                        }
                }
            }
            result(data != null, data)
        } catch (e: Exception) {
            logger.severe("Error executing query [${e.message}]")
            result(false, null)
        }
    }
}