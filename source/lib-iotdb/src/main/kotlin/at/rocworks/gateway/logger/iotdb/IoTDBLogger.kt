package at.rocworks.gateway.logger.iotdb

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.logger.LimitedLog
import at.rocworks.gateway.core.logger.LoggerBase
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.apache.iotdb.rpc.IoTDBConnectionException
import org.apache.iotdb.rpc.StatementExecutionException
import org.apache.iotdb.rpc.TSStatusCode
import org.apache.iotdb.session.Session
import org.apache.tsfile.enums.TSDataType
import java.sql.SQLException
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.*


class IoTDBLogger(config: JsonObject) : LoggerBase(config) {
    private val host = config.getString("Host", "localhost")
    private val port = config.getInteger("Port", 6667)
    private val username = config.getString("Username", "root")
    private val password = config.getString("Password", "root")
    private val database = config.getString("Database", "root.gateway")

    override val uniqueTimeUnit = ChronoUnit.MILLIS

    private val unhandledTypes = mutableListOf<String>()

    internal var writeSession = getSession()
    internal var readSession = getSession()

    private var enabled = false

    private val skippedValues = LimitedLog(logger, "values were skipped, because IoTDB can not store them", 10)

    private fun getSession() = if (username == null || username == "")
            Session(host, port)
        else
            Session(host, port, username, password)

    override fun open(): Future<Unit> {
        val promise = Promise.promise<Unit>()
        try {
            readSession.open()
            writeSession.open()
            enabled = true
            logger.info("IoTDB connected.")
            promise.complete()
        } catch (e: Exception) {
            logger.severe("IoTDB connect failed! [${e.message}]")
            enabled = false
            promise.fail(e)
        }
        return promise.future()
    }

    override fun close(): Future<Unit> {
        val promise = Promise.promise<Unit>()
        readSession.close()
        writeSession.close()
        enabled = false
        skippedValues.flush()
        promise.complete()
        return promise.future()
    }

    override fun isEnabled(): Boolean {
        return enabled
    }

    private fun nameToPath(path: String) =  path.replace(Regex("[/;:\\.\\-= ]"), "_")
    private fun namesToPath(path: List<String>) = path.joinToString(".") { nameToPath(it) }

    private fun getPath(point: DataPoint) =
        point.topic.systemName + "." +
        when (point.topic.systemType) {
            Topic.SystemType.Opc -> namesToPath(point.topic.getBrowsePathOrNode().toList())
            Topic.SystemType.Mqtt -> namesToPath(point.topic.getBrowsePathOrNode().toList())
            Topic.SystemType.Plc -> "node."+nameToPath(point.topic.topicNode)
            Topic.SystemType.Sys -> TODO()
            Topic.SystemType.Unknown -> TODO()
        }

    internal fun getDataTypeAndValue(point: DataPoint): Pair<TSDataType?, Any?> {
        if (point.value.hasValue()) {
            return when (val value = point.value.valueAsObject()!!) {
                is String -> TSDataType.TEXT to value
                is Double -> if (!value.isNaN()) TSDataType.DOUBLE to value.toDouble() else null to null
                is Float -> if (!value.isNaN()) TSDataType.FLOAT to value.toFloat() else null to null
                is Int -> TSDataType.INT32 to value.toInt()
                is Byte -> TSDataType.INT32 to value.toInt()
                is Short -> TSDataType.INT32 to value.toInt()
                is Long -> TSDataType.INT64 to value.toLong()
                is Boolean -> TSDataType.BOOLEAN to value
                is Date -> TSDataType.INT64 to value.time
                is UUID -> TSDataType.TEXT to value.toString()
                is LinkedHashMap<*, *> -> {
                    val map = value.entries.associate { item -> item.key.toString() to item.value }
                    TSDataType.TEXT to JsonObject(map).toString()
                }
                is JsonObject, is JsonArray -> TSDataType.TEXT to value.toString()
                is Buffer -> TSDataType.TEXT to value.toString()
                else -> {
                    val type=value.javaClass.canonicalName
                    val hash=type+"::"+point.topic.hashCode()
                    if (!unhandledTypes.contains(hash)) {
                        logger.warning("Unhandled value datatype [${type}] for ${point.topic}!")
                        unhandledTypes.add(hash)
                    }
                    null to null
                }
            }
        } else {
            return null to null
        }
    }

    /**
     * A series keeps the type of its first value, for example a number. A text or an array can't be written to it.
     * Values from the history of a server, or from a queue that had to wait, can be older than the TTL of the database.
     */
    private fun isRejected(e: StatementExecutionException) = when (e.statusCode) {
        TSStatusCode.DATA_TYPE_MISMATCH.statusCode, TSStatusCode.OUT_OF_TTL.statusCode -> true
        TSStatusCode.METADATA_ERROR.statusCode -> e.message?.contains("data type", ignoreCase = true) == true
        else -> false
    }

    override fun writeExecutor() {
        skippedValues.flushAfterInterval()
        val deviceIds = mutableListOf<String>()
        val times = mutableListOf<Long>()
        val measurementList = mutableListOf<List<String>>()
        val typesList = mutableListOf<List<TSDataType>>()
        val valuesList = mutableListOf<List<Any>>()

        /** Returns false if only this value can not be stored. */
        fun writeValue(index: Int): Boolean = try {
            writeSession.insertRecord(deviceIds[index], times[index], measurementList[index], typesList[index], valuesList[index])
            true
        } catch (e: StatementExecutionException) {
            if (!isRejected(e)) throw e
            skippedValues.add { "Value of [${deviceIds[index]}] with source time [${Instant.ofEpochMilli(times[index])}] skipped, it can not be stored [${e.message}]" }
            false
        }

        /**
         * Returns the number of written values. The error of a block doesn't say which values were refused, so it is divided
         * until they are found. The values that the block has already written are only replaced.
         */
        fun writeValues(from: Int, to: Int): Int = try {
            writeSession.insertRecords(deviceIds.subList(from, to), times.subList(from, to), measurementList.subList(from, to), typesList.subList(from, to), valuesList.subList(from, to))
            to - from
        } catch (e: StatementExecutionException) {
            logger.fine { "The server has refused values of a block [${e.message}]" }
            val middle = (from + to) / 2
            if (to - from == 1) { if (writeValue(from)) 1 else 0 }
            else writeValues(from, middle) + writeValues(middle, to)
        }

        fun addValue(point: DataPoint) {
            try {
                val time = point.value.sourceTime().toEpochMilli()
                val path = getPath(point)

                val (dataType, value) = getDataTypeAndValue(point)
                if (dataType != null && value != null) {
                    deviceIds.add("${database}.${path}")
                    times.add(time)
                    measurementList.add(listOf("value", "status", "servertime"))
                    typesList.add(listOf(dataType, TSDataType.TEXT, TSDataType.TEXT))
                    valuesList.add(listOf(value, point.value.statusAsString(), point.value.serverTimeAsISO()))
                }
            } catch (e: Exception) {
                logger.severe(e.message)
            }
        }

        val size = pollDatapointBlock {
            addValue(it)
        }

        if (deviceIds.size > 0) {
            try {
                val written = writeValues(0, deviceIds.size)
                commitDatapointBlock()
                valuesWritten(written)
                valuesLost(size - written)
                connectionStatus.connected()
            } catch (e: Exception) {
                logger.severe("Error writing batch [${e.message}]")
                writeFailed()
                if (e is IoTDBConnectionException) connectionStatus.disconnected(e) else connectionStatus.error(e)
            }
        } else if (size > 0) {
            valuesLost(size)
            commitDatapointBlock() // nothing in this block can be written, don't repeat it forever
        }
    }

    override fun checkConnection(): Boolean {
        try {
            writeSession.executeQueryStatement("SHOW VERSION").close()
        } catch (e: StatementExecutionException) {
            logger.fine { "The server has refused the check of the connection [${e.message}]" }
        } catch (e: NullPointerException) {
            throw IoTDBConnectionException("Connection lost") // the client fails like this when it can not connect again
        }
        return true
    }

    override fun queryExecutor(
        system: String,
        nodeId: String,
        fromTimeMS: Long,
        toTimeMS: Long,
        result: (Boolean, List<List<Any?>>?) -> Unit // [[source time, server time, value, status code]]
    ) {
        val path = "$database.$system.**.${nameToPath(nodeId)}"
        val paths = listOf("$path.servertime", "$path.value", "$path.status")
        try {
            readSession.executeRawDataQuery(paths, fromTimeMS, toTimeMS).use { dataSet ->
                val data = mutableListOf<List<Any>>()
                dataSet.fetchSize = 1024
                while (dataSet.hasNext()) {
                    val row = dataSet.next()
                    data.add(
                        listOf(
                            Instant.ofEpochMilli(row.timestamp), // source time
                            Instant.parse(row.fields[0].toString()), // server time
                            row.fields[1].toString(), // value
                            row.fields[2].toString() // status
                        )
                    )
                }
                result(true, data)
            }
        } catch (e: SQLException) {
            logger.severe("Error executing query [${e.message}]")
            result(false, null)
        }
    }
}