package at.rocworks.gateway.core.opcua.driver

import io.vertx.core.buffer.Buffer
import io.vertx.core.json.DecodeException
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.eclipse.milo.opcua.sdk.core.ValueRanks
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

    private open class Mismatch(message: String) : Exception(message)

    /** The [index] is the position of the element without the dimensions. */
    private class ElementMismatch(val index: Int, message: String) : Mismatch(message)

    private val MIN_TIME = Instant.parse("1601-01-01T00:00:00Z")
    private val MAX_TIME = DateTime.MAX_ISO_8601_INSTANT
    private val MIN_TIME_MS = MIN_TIME.toEpochMilli().toBigInteger()
    private val MAX_TIME_MS = MAX_TIME.toEpochMilli().toBigInteger()
    private val MAX_UINT64 = BigInteger(ULong.MAX.toString())
    private const val MAX_TEXT_LENGTH = 100
    private const val MAX_NUMBER_LENGTH = 1000

    val NO_VALUE = DataValue(Variant.NULL_VALUE)

    private val NUMBER_TYPES = listOf(OpcUaDataType.Int32, OpcUaDataType.Int64, OpcUaDataType.UInt32, OpcUaDataType.UInt64, OpcUaDataType.Double)
    private const val NOT_SUPPORTED = "writing this type is not supported yet"
    private const val STRUCTURE_NOT_SUPPORTED = "writing structures is not supported yet"
    private const val TOO_LARGE = "the number is too large"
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
     * With a [valueRank] for arrays the value is a JSON array, or the text of one. A [List] has Java values, they can be infinite.
     */
    fun toVariant(value: Any?, type: OpcUaValueType, valueRank: Int = ValueRanks.Scalar, current: DataValue = NO_VALUE): Variant {
        val input = if (value is Buffer) value.toString() else value
        val hasArray = current.value.value.let { it is Matrix || it?.javaClass?.isArray == true }
        val takesArray = valueRank != ValueRanks.Scalar || hasArray
        val takesSingleValue = if (hasArray) valueRank < ValueRanks.Scalar else valueRank < ValueRanks.OneOrMoreDimensions
        try {
            val elements = if (takesArray) toListOrNull(input) else null
            return Variant(when {
                elements != null -> toArray(elements, type, valueRank, current, isJson = input !is List<*>)
                !takesSingleValue -> throw Mismatch("the node has an array, but this is not a JSON array")
                else -> toScalar(input, type, current)
            })
        } catch (e: Mismatch) {
            val reason = if (!takesArray && toListOrNull(input) != null) "it is an array, but the node has a single value" else e.message
            throw ConversionException("Can't convert [${shorten(value)}] to $type${if (takesSingleValue) "" else " array"}: $reason")
        }
    }

    private fun toListOrNull(value: Any?): List<Any?>? = when (value) {
        is JsonArray -> value.list
        is List<*> -> value
        is String -> if (value.trimStart().startsWith("[")) try { JsonArray(value).list } catch (_: DecodeException) { null } else null
        else -> null
    }

    private fun toArray(list: List<Any?>, type: OpcUaValueType, valueRank: Int, current: DataValue, isJson: Boolean): Any {
        val sizes = dimensionsOf(list)
        // Below an empty array the other dimensions are unknown
        val dimensions = if (sizes.last() == 0 && sizes.size < valueRank) sizes.copyOf(valueRank) else sizes
        val expected = if (valueRank == ValueRanks.ScalarOrOneDimension) 1 else valueRank
        if (expected > 0 && dimensions.size != expected) throw Mismatch("the node has an array with [$expected] dimensions, this one has [${dimensions.size}]")
        val values = ArrayList<Any?>()
        flatten(list, sizes, 0, "", values)
        try {
            // The JSON parser turns a number like 1e400 into an infinite one
            val tooLarge = if (isJson) values.indexOfFirst { it is Double && it.isInfinite() || it is Float && it.isInfinite() } else -1
            if (tooLarge >= 0) throw ElementMismatch(tooLarge, TOO_LARGE)
            val elementType = if (type.isAbstract) null else type.types.single()
            val (array, arrayType) = if (elementType != null) Pair(toElements(values, elementType), elementType) else toElements(values, type, current)
            return if (dimensions.size == 1) array else Matrix(array, dimensions, arrayType)
        } catch (e: ElementMismatch) {
            throw Mismatch("element ${positionOf(e.index, dimensions)} is [${shorten(values[e.index])}], ${e.message}")
        }
    }

    private fun dimensionsOf(list: List<Any?>): IntArray =
        generateSequence(list) { nestedListOrNull(it.firstOrNull()) }.map { it.size }.toList().toIntArray()

    private fun nestedListOrNull(value: Any?): List<Any?>? = if (value is String) null else toListOrNull(value)

    private fun flatten(list: List<Any?>, dimensions: IntArray, depth: Int, position: String, result: MutableList<Any?>) {
        if (list.size != dimensions[depth]) throw Mismatch("element $position has [${list.size}] elements, but the first one has [${dimensions[depth]}]")
        list.forEachIndexed { index, element ->
            val nested = nestedListOrNull(element)
            when {
                depth == dimensions.lastIndex -> if (nested == null) result.add(element) else throw Mismatch("element $position[$index] is an array, but the first one is not")
                nested == null -> throw Mismatch("element $position[$index] is not an array, but the first one is")
                else -> flatten(nested, dimensions, depth + 1, "$position[$index]", result)
            }
        }
    }

    private fun positionOf(index: Int, dimensions: IntArray): String {
        var rest = index
        return dimensions.foldRight("") { size, text -> "[${rest % size}]$text".also { rest /= size } }
    }

    private fun toElements(values: List<Any?>, type: OpcUaDataType): Array<Any?> {
        if (type != OpcUaDataType.Variant && type in NOT_WRITABLE) throw Mismatch(notSupported(type))
        @Suppress("UNCHECKED_CAST")
        val result = java.lang.reflect.Array.newInstance(type.backingClass, values.size) as Array<Any?>
        values.forEachIndexed { index, value ->
            try {
                result[index] = if (type.backingClass.isInstance(value)) value else toElement(value, type)
            } catch (e: Mismatch) {
                throw ElementMismatch(index, e.message!!)
            }
        }
        return result
    }

    private fun toElement(value: Any?, type: OpcUaDataType): Any? = when {
        type == OpcUaDataType.Variant -> if (value == null) Variant.NULL_VALUE else Variant(toScalar(value, OpcUaValueType.Any, NO_VALUE))
        value == null -> when (type) {
            OpcUaDataType.String -> null
            OpcUaDataType.ByteString -> ByteString.NULL_VALUE
            OpcUaDataType.XmlElement -> XmlElement(null)
            OpcUaDataType.LocalizedText -> LocalizedText.NULL_VALUE
            else -> throw Mismatch("there is no value")
        }
        type == OpcUaDataType.ByteString && value == "" -> ByteString.of(ByteArray(0))
        value is JsonObject || value is Map<*, *> -> throw Mismatch("it is an object")
        else -> toBuiltin(value, type)
    }

    /** All elements get the same type. Only an array of any type can have different ones. */
    private fun toElements(values: List<Any?>, type: OpcUaValueType, currentValue: DataValue): Pair<Array<Any?>, OpcUaDataType> {
        val current = currentValue.value.dataType.orElse(null)
        val hasText = values.any { it is String }
        if (type === OpcUaValueType.Any && hasText && current == null) checkReadable(currentValue)
        if (current != null && current in type.types) {
            try {
                return Pair(toElements(values, current), current)
            } catch (e: Mismatch) {
                if (type === OpcUaValueType.Any && (hasText || current in NOT_WRITABLE)) {
                    val reason = "the current value has elements of type $current, ${e.message}"
                    throw if (e is ElementMismatch) ElementMismatch(e.index, reason) else Mismatch(reason)
                }
            }
        }
        val isAny = type === OpcUaValueType.Any
        val ownType = values.filterNotNull().map { it.javaClass }.distinct().singleOrNull()?.let(OpcUaDataType::fromBackingClass)
        val types = ArrayList<OpcUaDataType>()
        if (ownType != null) types.add(ownType)
        if (!isAny || values.isNotEmpty() && values.all { it is Number }) types.addAll(NUMBER_TYPES)
        if (isAny) types.add(OpcUaDataType.Variant)
        var error: Mismatch? = null
        types.filter { it in type.types }.forEach {
            try {
                return Pair(toElements(values, it), it)
            } catch (e: Mismatch) {
                error = e
            }
        }
        throw error!!
    }

    fun shorten(value: Any?) = value.toString().let { if (it.length > MAX_TEXT_LENGTH) it.take(MAX_TEXT_LENGTH) + "..." else it }

    private fun toScalar(value: Any?, type: OpcUaValueType, currentValue: DataValue): Any {
        when (value) {
            null -> throw Mismatch("there is no value")
            is JsonArray, is Collection<*> -> throw Mismatch("it is an array")
            is JsonObject, is Map<*, *> ->
                throw Mismatch(if (type.types.singleOrNull() == OpcUaDataType.ExtensionObject) STRUCTURE_NOT_SUPPORTED else "it is an object")
            else -> if (value.javaClass.isArray && value !is ByteArray) throw Mismatch("it is an array")
        }
        if (!type.isAbstract) return toBuiltin(value, type.types.single())
        // An array with different types of elements says nothing about the type of a single value
        val current = currentValue.value.dataType.orElse(null).takeIf { it != OpcUaDataType.Variant }
        if (type === OpcUaValueType.Any && value is String && current == null) checkReadable(currentValue)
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

    private fun checkReadable(current: DataValue) {
        if (!current.statusCode.isGood) throw Mismatch("can't read the current value, ${OpcUaVariableTypes.statusText(current.statusCode)}")
    }

    /** The first type that has room for the value */
    private fun toNumber(value: Any, type: OpcUaValueType): Any {
        var error: Mismatch? = null
        NUMBER_TYPES.filter { it in type.types }.forEach {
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
        else -> throw Mismatch(notSupported(type))
    }

    private fun notSupported(type: OpcUaDataType) = if (type == OpcUaDataType.ExtensionObject) STRUCTURE_NOT_SUPPORTED else NOT_SUPPORTED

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
        if (infinite && !value.toString().contains("Infinity")) throw Mismatch(TOO_LARGE)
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
