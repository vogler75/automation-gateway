package at.rocworks.gateway.core.data

import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import java.io.Serializable
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.util.Date

data class TopicValue (
    val value: Any?,
    val statusCode: String = "",
    val sourceTime: Instant = Instant.now(),
    val serverTime: Instant = Instant.now()
    //val sourcePicoseconds: Int = 0,
    //val serverPicoseconds: Int = 0
) : Serializable {
    // default constructor needed for json to object mapping
    fun hasValue() = value!=null
    fun hasNoValue() = value==null

    fun valueAsObject() = value
    fun statusAsString() = statusCode
    fun valueAsString() = value?.toString() ?: ""
    fun valueAsDouble(): Double? = when (value) {
        is Number -> value.toDouble()
        is JsonArray, is JsonObject -> null
        else -> valueAsString().toDoubleOrNull()
    }
    fun stringValue(): String = if (value is String || value is Buffer) value.toString() else ""

    /** A missing status is good, and also Good_Clamped and the like. */
    fun isStatusGood() = statusCode.isBlank() || statusCode.startsWith(TopicStatus.GOOD, ignoreCase = true)

    fun serverTime() = serverTime
    fun sourceTime() = sourceTime
    fun sourceTimeMs(): Long = sourceTime.toEpochMilli()
    fun serverTimeMs(): Long = serverTime.toEpochMilli()
    fun serverTimeAsISO(): String = serverTime.toString()
    fun sourceTimeAsISO(): String = sourceTime.toString()

    fun dataTypeName(): String = valueAsObject()?.javaClass?.simpleName ?: ""

    override fun toString(): String = encodeToJson().toString()

    /** A value without a JSON form becomes text, for example a duration. The event bus doesn't deliver a JSON object that contains one. */
    fun withJsonValue() = copy(value = toJsonValue(value))

    fun encodeToJson(): JsonObject {
        //JsonObject.mapFrom(this)
        return JsonObject()
            .put("value", value)
            .put("dataType", dataTypeName())
            .put("statusCode", statusCode)
            .put("sourceTime", sourceTimeAsISO())
            .put("serverTime", serverTimeAsISO())
            .put("sourceTimeMs", sourceTimeMs())
            .put("serverTimeMs", serverTimeMs())
            //.put("sourcePicoseconds", sourcePicoseconds)
            //.put("serverPicoseconds", serverPicoseconds)
    }

    companion object {
        // The value of the released versions, disk queues of the loggers can contain serialized objects
        private const val serialVersionUID = 1872719485448747789L

        private fun toJsonValue(value: Any?): Any? = when (value) {
            null, is Boolean, is String, is ByteArray, is Instant, is Buffer, is JsonObject, is JsonArray,
            is Byte, is Short, is Int, is Long, is Float, is Double, is BigInteger, is BigDecimal -> value
            is Number -> value.toString().toBigDecimalOrNull() ?: value.toString()
            is Date -> value.toInstant()
            is Array<*> -> JsonArray(value.map(::toJsonValue))
            is ShortArray -> JsonArray(value.toList())
            is IntArray -> JsonArray(value.toList())
            is LongArray -> JsonArray(value.toList())
            is FloatArray -> JsonArray(value.toList())
            is DoubleArray -> JsonArray(value.toList())
            is BooleanArray -> JsonArray(value.toList())
            is Collection<*> -> JsonArray(value.map(::toJsonValue))
            else -> value.toString()
        }

        fun decodeFromJson(json: JsonObject): TopicValue {
            //json.mapTo(TopicValue::class.java)
            fun getTime(name: String) : Instant {
                val ms = json.getLong("${name}Ms")
                return if (ms != null) Instant.ofEpochMilli(ms)
                else {
                    val iso = json.getString(name)
                    if (iso == null) Instant.now()
                    else Instant.parse(iso)
                }
            }

            return TopicValue(
                json.getValue("value", null),
                json.getString("statusCode") ?: "",
                getTime("sourceTime"),
                getTime("serverTime")
                //json.getInteger("sourcePicoseconds", 0),
                //json.getInteger("serverPicoseconds", 0)
            )
        }
    }
}
