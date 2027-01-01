package at.rocworks.gateway.core.opcua.driver

import io.vertx.core.json.JsonArray
import org.eclipse.milo.opcua.stack.core.types.builtin.*
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.ULong
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UNumber
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort
import java.util.Base64
import java.util.UUID

/** Turns the values of an OPC UA server into the values of the gateway. */
object OpcUaValueReader {
    /** Arrays become a [JsonArray], whose elements are only JSON types. */
    fun toValue(value: Any?): Any? = when (value) {
        null -> null
        is UInteger -> value.toLong()
        is ULong -> value.toLong()
        is UByte -> value.toInt()
        is UShort -> value.toInt()
        is UNumber -> value.toLong()
        is DateTime -> value.javaDate
        is NodeId -> value.toParseableString()
        is ExpandedNodeId -> value.toParseableString()
        is LocalizedText -> value.text
        is Variant -> value.toString()
        is QualifiedName -> value.toString()
        is StatusCode -> value.toString()
        is ExtensionObject -> value.toString()
        is ByteString -> value.bytes?.let(Base64.getEncoder()::encodeToString)
        is DiagnosticInfo -> value.toString()
        is XmlElement -> value.toString()
        is DataValue -> value.toString()
        is Matrix -> if (value.isNull) null else toJsonArray(value, ::toElement)
        else -> toJsonArray(value, ::toElement) ?: value
    }

    private fun toElement(value: Any?): Any? = when (value) {
        is DateTime -> value.javaInstant.toString()
        is UUID -> value.toString()
        is XmlElement -> value.fragment?.let { toValue(value) }
        is Variant -> toElement(value.value)
        else -> toValue(value)
    }

    /** A matrix becomes nested arrays. Returns null if the [value] is not an array. */
    fun toJsonArray(value: Any, toElement: (Any?) -> Any?): JsonArray? {
        if (value is Matrix) return value.elements?.let { JsonArray(nest(toList(it, toElement), value.dimensions)) }
        return if (value.javaClass.isArray) JsonArray(toList(value, toElement)) else null
    }

    private fun toList(array: Any, toElement: (Any?) -> Any?): List<Any?> {
        if (array is Array<*>) return array.mapTo(ArrayList(array.size), toElement)
        return List(java.lang.reflect.Array.getLength(array)) { toElement(java.lang.reflect.Array.get(array, it)) }
    }

    private fun nest(elements: List<Any?>, dimensions: IntArray): List<Any?> =
        dimensions.drop(1).foldRight(elements) { size, list ->
            if (size > 0) list.chunked(size).map(::JsonArray) else emptyList()
        }
}
