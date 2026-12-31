package at.rocworks.gateway.core.opcua.driver

import com.google.common.cache.CacheBuilder
import org.eclipse.milo.opcua.sdk.client.OpcUaClient
import org.eclipse.milo.opcua.stack.core.AttributeId
import org.eclipse.milo.opcua.stack.core.NodeIds
import org.eclipse.milo.opcua.stack.core.StatusCodes
import org.eclipse.milo.opcua.stack.core.types.builtin.*
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseDirection
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseResultMask
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseDescription
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId
import java.util.concurrent.ConcurrentHashMap

/** Reads the types of variables and keeps them. The calls to the server block. */
class OpcUaVariableTypes {
    class VariableType(val type: OpcUaValueType, val valueRank: Int)

    private class Types {
        val variables = CacheBuilder.newBuilder().maximumSize(MAX_VARIABLES).build<NodeId, VariableType>()
        val dataTypes = ConcurrentHashMap<NodeId, OpcUaValueType>()
    }

    @Volatile private var types = Types()

    /** Results of requests that are still running are not kept either. */
    fun clear() {
        types = Types()
    }

    fun contains(nodeId: NodeId) = types.variables.getIfPresent(nodeId) != null

    fun remove(nodeId: NodeId) = types.variables.invalidate(nodeId)

    /** Has a result for each node, it is a failure if the node isn't a variable. Failures are not kept. */
    fun get(client: OpcUaClient, nodeIds: Collection<NodeId>): Map<NodeId, Result<VariableType>> {
        val types = types
        val known = nodeIds.distinct().associateWith { types.variables.getIfPresent(it) }
        val unknown = known.filterValues { it == null }.keys.toList()
        val attributes = read(client, unknown.flatMap { nodeId -> ATTRIBUTES.map { Pair(nodeId, it) } }).chunked(ATTRIBUTES.size)
        val added = unknown.zip(attributes).associate { (nodeId, values) ->
            nodeId to runCatching { toVariableType(client, types, values) }.onSuccess { types.variables.put(nodeId, it) }
        }
        return known.mapValues { (nodeId, type) -> if (type != null) Result.success(type) else added.getValue(nodeId) }
    }

    fun readValues(client: OpcUaClient, nodeIds: List<NodeId>): Map<NodeId, DataValue> =
        nodeIds.zip(read(client, nodeIds.map { Pair(it, AttributeId.Value) })).associate { it.first to it.second }

    private fun read(client: OpcUaClient, attributes: List<Pair<NodeId, AttributeId>>): List<DataValue> {
        if (attributes.isEmpty()) return emptyList()
        val limit = runCatching { client.operationLimits.maxNodesPerRead().map { it.toInt() }.orElse(0) }.getOrDefault(0)
        return attributes.chunked(if (limit > 0) limit else MAX_NODES_PER_READ).flatMap { part ->
            val request = part.map { (nodeId, attribute) -> ReadValueId(nodeId, attribute.uid(), null, QualifiedName.NULL_VALUE) }
            val results = client.read(0.0, TimestampsToReturn.Neither, request).results.orEmpty().toList()
            check(results.size == part.size) { "The server returned ${results.size} instead of ${part.size} results" }
            results
        }
    }

    private fun toVariableType(client: OpcUaClient, types: Types, attributes: List<DataValue>): VariableType {
        val (nodeClass, dataType, valueRank) = attributes
        if (!nodeClass.statusCode.isGood) throw Exception(statusText(nodeClass.statusCode))
        if (nodeClass.value.value != NodeClass.Variable.value) throw Exception("The node is not a variable")
        val dataTypeId = dataType.value.value as? NodeId ?: throw Exception("Can't read the data type: ${statusText(dataType.statusCode)}")
        val type = types.dataTypes[dataTypeId] ?: findValueType(client, dataTypeId)?.also { types.dataTypes[dataTypeId] = it }
            ?: OpcUaValueType.Any // the type of the current value helps then
        return VariableType(type, valueRank.value.value as? Int ?: -1)
    }

    /** Returns null if the server doesn't tell it. */
    private fun findValueType(client: OpcUaClient, dataType: NodeId): OpcUaValueType? {
        val visited = HashSet<NodeId>()
        var next: NodeId? = dataType
        while (next != null && visited.add(next)) {
            OpcUaValueType.of(next)?.let { return it }
            next = getSuperType(client, next)
        }
        return null
    }

    private fun getSuperType(client: OpcUaClient, dataType: NodeId): NodeId? {
        val browse = BrowseDescription(
            dataType,
            BrowseDirection.Inverse,
            NodeIds.HasSubtype,
            true,
            uint(NodeClass.DataType.value),
            uint(BrowseResultMask.None.value)
        )
        val result = client.browse(browse)
        if (!result.statusCode.isGood && result.statusCode.value != StatusCodes.Bad_NodeIdUnknown)
            throw Exception("Can't read the parent of the data type ${dataType.toParseableString()}: ${statusText(result.statusCode)}")
        return result.references.orEmpty().firstOrNull()?.nodeId?.toNodeId(client.namespaceTable)?.orElse(null)
    }

    companion object {
        private const val MAX_VARIABLES = 100_000L
        private const val MAX_NODES_PER_READ = 100
        private val ATTRIBUTES = listOf(AttributeId.NodeClass, AttributeId.DataType, AttributeId.ValueRank)

        fun statusText(code: StatusCode): String = StatusCodes.lookup(code.value).map { it.first() }.orElse(code.toString())
    }
}
