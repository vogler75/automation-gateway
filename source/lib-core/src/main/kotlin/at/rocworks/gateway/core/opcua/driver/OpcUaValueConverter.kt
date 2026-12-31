package at.rocworks.gateway.core.opcua.driver

import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.eclipse.milo.opcua.stack.core.OpcUaDataType
import org.eclipse.milo.opcua.stack.core.StatusCodes
import org.eclipse.milo.opcua.stack.core.types.builtin.*
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.ULong
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.*
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.Date
import java.util.UUID

/** Converts the values of writes (texts, JSON values and Java values) to the type of the node. */
object OpcUaValueConverter {
    /** The message names the value, the type and the reason. */
    class ConversionException(message: String) : Exception(message)

    private class Mismatch(message: String) : Exception(message)

    private val MIN_TIME = Instant.parse("1601-01-01T00:00:00Z")
    private val MAX_TIME = DateTime.MAX_ISO_8601_INSTANT
    private val MIN_TIME_MS = MIN_TIME.toEpochMilli().toBigInteger()
    private val MAX_TIME_MS = MAX_TIME.toEpochMilli().toBigInteger()
    private val MAX_UINT64 = BigInteger(ULong.MAX.toString())
    private const val MAX_TEXT_LENGTH = 100
    private const val MAX_NUMBER_LENGTH = 1000

    val NO_VALUE = DataValue(Variant.NULL_VALUE)

    private val NOT_WRITABLE = setOf(OpcUaDataType.ExtensionObject, OpcUaDataType.DataValue, OpcUaDataType.Variant, OpcUaDataType.DiagnosticInfo)

    private val statusCodes: Map<String, StatusCode> by lazy {
        val codes = HashMap<String, StatusCode>()
        listOf(StatusCode.GOOD, StatusCode.UNCERTAIN, StatusCode.BAD).forEach { quality ->
            for (number in 0L..0xFFF) {
                val code = quality.value or (number shl 16)
                StatusCodes.lookup(code).ifPresent { codes[normalize(it.first())] = StatusCode(code) }
            }
        }
        codes
    }

    private fun normalize(status: String) = status.replace("_", "").lowercase()

    /** The status code of a name like Bad_NotConnected. A name that isn't known is bad. */
    fun toStatusCode(status: String): StatusCode = statusCodes[normalize(status)] ?: StatusCode.BAD

    /**
     * Never returns a null value, throws a [ConversionException] instead.
     * For an abstract type the type of the [current] value is used, or a type that suits the new value.
     */
    fun toVariant(value: Any?, type: OpcUaValueType, valueRank: Int = -1, current: DataValue = NO_VALUE): Variant {
        try {
            if (valueRank >= 0 || current.value.value?.javaClass?.isArray == true || current.value.value is Matrix)
                throw Mismatch("writing arrays is not supported yet")
            return Variant(toScalar(if (value is Buffer) value.toString() else value, type, current))
        } catch (e: Mismatch) {
            throw ConversionException("Can't convert [${shorten(value)}] to $type: ${e.message}")
        }
    }

    fun shorten(value: Any?) = value.toString().let { if (it.length > MAX_TEXT_LENGTH) it.take(MAX_TEXT_LENGTH) + "..." else it }

    private fun toScalar(value: Any?, type: OpcUaValueType, currentValue: DataValue): Any {
        when (value) {
            null -> throw Mismatch("there is no value")
            is JsonArray, is Collection<*> -> throw Mismatch("it is an array")
            is JsonObject, is Map<*, *> -> throw Mismatch("it is an object")
            else -> if (value.javaClass.isArray && value !is ByteArray) throw Mismatch("it is an array")
        }
        if (!type.isAbstract) return toBuiltin(value, type.types.single())
        val current = currentValue.value.dataType.orElse(null)
        if (type === OpcUaValueType.Any && value is String && current == null && !currentValue.statusCode.isGood)
            throw Mismatch("can't read the current value, ${OpcUaVariableTypes.statusText(currentValue.statusCode)}")
        if (current != null && current in type.types) {
            try {
                return toBuiltin(value, current)
            } catch (e: Mismatch) {
                // Any text would be a valid value otherwise, also a number with a typing error
                if (type === OpcUaValueType.Any && (value is String || current in NOT_WRITABLE))
                    throw Mismatch("the current value is of type $current, ${e.message}")
            }
        }
        val ownType = OpcUaDataType.fromBackingClass(value.javaClass)
        if (ownType != null && ownType in type.types) return toBuiltin(value, ownType)
        return toNumber(value, type)
    }

    /** The first type that has room for the value */
    private fun toNumber(value: Any, type: OpcUaValueType): Any {
        var error: Mismatch? = null
        listOf(OpcUaDataType.Int32, OpcUaDataType.Int64, OpcUaDataType.UInt32, OpcUaDataType.UInt64, OpcUaDataType.Double).filter { it in type.types }.forEach {
            try {
                return toBuiltin(value, it)
            } catch (e: Mismatch) {
                error = e
            }
        }
        throw error!!
    }

    private fun toBuiltin(value: Any, type: OpcUaDataType): Any = when (type) {
        OpcUaDataType.Boolean -> toBoolean(value)
        OpcUaDataType.SByte -> toInteger(value, Byte.MIN_VALUE, Byte.MAX_VALUE).toByte()
        OpcUaDataType.Int16 -> toInteger(value, Short.MIN_VALUE, Short.MAX_VALUE).toShort()
        OpcUaDataType.Int32 -> toInteger(value, Int.MIN_VALUE, Int.MAX_VALUE).toInt()
        OpcUaDataType.Int64 -> toInteger(value, Long.MIN_VALUE, Long.MAX_VALUE).toLong()
        OpcUaDataType.Byte -> ubyte(toInteger(value, 0, 0xFF).toInt())
        OpcUaDataType.UInt16 -> ushort(toInteger(value, 0, 0xFFFF).toInt())
        OpcUaDataType.UInt32 -> uint(toInteger(value, 0, UInteger.MAX_VALUE).toLong())
        OpcUaDataType.UInt64 -> ulong(toInteger(value, BigInteger.ZERO, MAX_UINT64))
        OpcUaDataType.Float -> toFloat(value)
        OpcUaDataType.Double -> toDouble(value)
        OpcUaDataType.String -> toText(value)
        OpcUaDataType.LocalizedText -> value as? LocalizedText ?: LocalizedText(toText(value))
        OpcUaDataType.DateTime -> toDateTime(value)
        OpcUaDataType.Guid -> value as? UUID ?: toGuid(toNotEmptyText(value))
        OpcUaDataType.ByteString -> toByteString(value)
        OpcUaDataType.XmlElement -> value as? XmlElement ?: XmlElement(toNotEmptyText(value))
        OpcUaDataType.QualifiedName -> value as? QualifiedName ?: toQualifiedName(toNotEmptyText(value))
        OpcUaDataType.NodeId -> value as? NodeId ?: NodeId.parseOrNull(toNotEmptyText(value)) ?: throw Mismatch("not a valid node id")
        OpcUaDataType.ExpandedNodeId -> value as? ExpandedNodeId ?: toExpandedNodeId(toNotEmptyText(value))
        OpcUaDataType.StatusCode -> value as? StatusCode ?: statusCodes[normalize(value.toString())] ?: StatusCode(toInteger(value, 0, UInteger.MAX_VALUE).toLong())
        else -> throw Mismatch("writing this type is not supported yet")
    }

    private fun toBoolean(value: Any): Boolean = when {
        value is Boolean -> value
        value.toString().trim().equals("true", ignoreCase = true) -> true
        value.toString().trim().equals("false", ignoreCase = true) -> false
        else -> toDecimalOrNull(value)?.let { it.signum() != 0 } ?: throw Mismatch("not true, false, 1 or 0")
    }

    private fun toDecimalOrNull(value: Any): BigDecimal? {
        if (value !is Number && value !is String) return null
        val text = value.toString().trim()
        if (text.length > MAX_NUMBER_LENGTH) throw Mismatch("longer than $MAX_NUMBER_LENGTH characters") // the time to parse it grows with the square of the length
        return text.toBigDecimalOrNull()
    }

    private fun toInteger(value: Any, min: Number, max: Number) = toInteger(value, min.toLong().toBigInteger(), max.toLong().toBigInteger())

    private fun toInteger(value: Any, min: BigInteger, max: BigInteger): BigInteger {
        val number = toDecimalOrNull(value)?.stripTrailingZeros() ?: throw Mismatch("not a number")
        // The range first, an integer with a huge exponent would need too much memory
        if (number < min.toBigDecimal() || number > max.toBigDecimal()) throw Mismatch("not in the range from $min to $max")
        if (number.scale() > 0) throw Mismatch("not an integer")
        return number.toBigInteger()
    }

    private fun toFloat(value: Any): Float {
        val number = if (value is Number || value is String) value.toString().toFloatOrNull() else null
        return number?.also { checkOverflow(value, it.isInfinite()) } ?: throw Mismatch("not a number")
    }

    private fun toDouble(value: Any): Double {
        val number = if (value is Number || value is String) value.toString().toDoubleOrNull() else null
        return number?.also { checkOverflow(value, it.isInfinite()) } ?: throw Mismatch("not a number")
    }

    private fun checkOverflow(value: Any, infinite: Boolean) {
        if (infinite && !value.toString().contains("Infinity")) throw Mismatch("the number is too large")
    }

    private fun toText(value: Any): String = when (value) {
        is ByteArray -> throw Mismatch("it is binary")
        is LocalizedText -> value.text ?: ""
        else -> value.toString()
    }

    private fun toNotEmptyText(value: Any): String = toText(value).trim().ifEmpty { throw Mismatch("the value is empty") }

    private fun toDateTime(value: Any): DateTime {
        val time = when (value) {
            is DateTime -> return value
            is Instant -> value
            is Date -> value.toInstant()
            else -> if (toDecimalOrNull(value) != null) Instant.ofEpochMilli(toInteger(value, MIN_TIME_MS, MAX_TIME_MS).toLong())
            else try {
                OffsetDateTime.parse(toNotEmptyText(value)).toInstant()
            } catch (_: DateTimeParseException) {
                throw Mismatch("not an ISO 8601 time with time zone, like 2026-01-31T12:00:00Z, or the milliseconds since 1970")
            }
        }
        if (time < MIN_TIME || time > MAX_TIME) throw Mismatch("not in the range from $MIN_TIME to $MAX_TIME")
        return DateTime(time)
    }

    private fun toGuid(text: String): UUID = try {
        UUID.fromString(text).takeIf { it.toString().equals(text, ignoreCase = true) } // it accepts missing digits
    } catch (_: IllegalArgumentException) {
        null
    } ?: throw Mismatch("not a valid GUID")

    private fun toByteString(value: Any): ByteString = when (value) {
        is ByteString -> value
        is ByteArray -> ByteString(value)
        is String -> try {
            // Vert.x uses the URL alphabet for binary values in JSON
            ByteString(Base64.getDecoder().decode(toNotEmptyText(value).replace('-', '+').replace('_', '/')))
        } catch (_: IllegalArgumentException) {
            throw Mismatch("not valid Base64")
        }
        else -> throw Mismatch("not a Base64 text")
    }

    private fun toQualifiedName(text: String): QualifiedName {
        val index = text.substringBefore(':', "").takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } } ?: return QualifiedName(0, text)
        val namespace = index.toIntOrNull()?.takeIf { it <= 0xFFFF } ?: throw Mismatch("not a valid namespace index")
        return QualifiedName(namespace, text.substringAfter(':'))
    }

    private fun toExpandedNodeId(text: String): ExpandedNodeId = try {
        ExpandedNodeId.parse(text)
    } catch (_: Exception) {
        throw Mismatch("not a valid node id")
    }
}
