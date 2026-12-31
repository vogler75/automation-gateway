package at.rocworks.gateway.core.opcua.driver

import org.eclipse.milo.opcua.stack.core.NodeIds
import org.eclipse.milo.opcua.stack.core.OpcUaDataType
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId

/** A data type of the server, reduced to the built-in [types] that a value of it can have. An abstract type has several. */
class OpcUaValueType private constructor(val name: String, val types: List<OpcUaDataType>) {
    val isAbstract get() = types.size > 1

    override fun toString() = name

    companion object {
        private val signed = listOf(OpcUaDataType.SByte, OpcUaDataType.Int16, OpcUaDataType.Int32, OpcUaDataType.Int64)
        private val unsigned = listOf(OpcUaDataType.Byte, OpcUaDataType.UInt16, OpcUaDataType.UInt32, OpcUaDataType.UInt64)

        val Any = OpcUaValueType("BaseDataType", OpcUaDataType.entries)
        val Number = OpcUaValueType("Number", signed + unsigned + OpcUaDataType.Float + OpcUaDataType.Double)
        val Integer = OpcUaValueType("Integer", signed)
        val UInteger = OpcUaValueType("UInteger", unsigned)

        fun of(type: OpcUaDataType) = if (type == OpcUaDataType.Variant) Any else OpcUaValueType(type.name, listOf(type))

        /** Returns null for all other types, they are subtypes of one of these. */
        fun of(dataType: NodeId): OpcUaValueType? = when (dataType) {
            NodeIds.Number -> Number
            NodeIds.Integer -> Integer
            NodeIds.UInteger -> UInteger
            NodeIds.Enumeration -> of(OpcUaDataType.Int32)
            NodeIds.Decimal -> of(OpcUaDataType.ExtensionObject) // a subtype of Number, but encoded like a structure
            else -> OpcUaDataType.fromNodeId(dataType)?.let(::of)
        }
    }
}
