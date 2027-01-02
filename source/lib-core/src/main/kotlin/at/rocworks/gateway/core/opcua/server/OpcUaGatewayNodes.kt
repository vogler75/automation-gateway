package at.rocworks.gateway.core.opcua.server

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicStatus
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.opcua.OpcUaServer
import at.rocworks.gateway.core.opcua.driver.OpcUaValueConverter
import at.rocworks.gateway.core.opcua.driver.OpcUaValueReader
import at.rocworks.gateway.core.opcua.driver.OpcUaValueType
import at.rocworks.gateway.core.service.ComponentLogger
import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.eclipse.milo.opcua.sdk.core.AccessLevel
import org.eclipse.milo.opcua.sdk.core.Reference
import org.eclipse.milo.opcua.sdk.core.ValueRanks
import org.eclipse.milo.opcua.sdk.server.OpcUaServer as MiloOpcUaServer
import org.eclipse.milo.opcua.sdk.server.ManagedNamespaceWithLifecycle
import org.eclipse.milo.opcua.sdk.server.nodes.UaFolderNode
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode
import org.eclipse.milo.opcua.stack.core.OpcUaDataType
import org.eclipse.milo.opcua.stack.core.NodeIds
import org.eclipse.milo.opcua.stack.core.types.builtin.*
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UNumber
import java.time.Instant
import java.util.UUID


class OpcUaGatewayNodes(
    private val config: OpcUaServer,
    server: MiloOpcUaServer
) : ManagedNamespaceWithLifecycle(server, "urn:rocworks:automation-gateway:opcua:server") {
    private val logger = ComponentLogger.getLogger(this::class.java.simpleName, config.getComponentId())

    private fun inverseReferenceTo(node: UaNode, targetNodeId: NodeId, typeId: NodeId) {
        node.addReference(
            Reference(
                node.nodeId,
                typeId,
                targetNodeId.expanded(),
                Reference.Direction.INVERSE
            )
        )
    }

    private val folderNodes = mutableMapOf<String, NodeId>()
    private val variableTopics = mutableMapOf<String, Topic>()
    private val variableNodesID = mutableMapOf<String, UaVariableNode>()
    private val variableNodesTS = mutableMapOf<String, DateTime?>()

    fun setDataPoint(data: DataPoint)  {
        val id = data.topic.getFQN() //Integer.toHexString(data.topic.hashCode())
        val node = variableNodesID[id]
        val value = getDataValue(data.value, node)
        if (node != null) {
            setVariableValue(id, node, value)
        } else {
            newVariableValue(id, data.topic, value)
        }
    }

    private fun newVariableValue(id: String, topic: Topic, dataValue: DataValue) {
        addVariableFolder(topic)?.let { (name, folder) ->
            val dataTypeId = dataValue.value.dataType.orElse(OpcUaDataType.Variant).nodeId
            val variableNode = addVariableNode(
                folder,
                name,
                dataTypeId = dataTypeId,
                dataValue = dataValue,
                nodeId = NodeId(namespaceIndex, id),
                accessLevel = if (topic.topicType == Topic.TopicType.Event) AccessLevel.READ_ONLY else AccessLevel.READ_WRITE
            )

            variableTopics[id] = topic
            variableNodesID[id] = variableNode
            variableNodesTS[id] = dataValue.serverTime

            variableNode.addAttributeObserver { node, _, data ->
                if (node is UaVariableNode && data is DataValue) {
                    variableHasChanged(id, node, data)
                }
            }
        }
    }

    private fun addVariableFolder(topic: Topic): Pair<String, NodeId>? {
        val parts = when (topic.topicType) {
            Topic.TopicType.Node -> listOf(
                topic.systemType.toString(),
                topic.systemName,
                "Nodes",
                topic.topicNode
            )

            Topic.TopicType.Path -> listOf(
                topic.systemType.toString(),
                topic.systemName
            ) + topic.getBrowsePathOrNode().toList()

            Topic.TopicType.Event -> listOf(
                topic.systemType.toString(),
                topic.systemName,
                "Events"
            ) + topic.getBrowsePathOrNode().toList()

            Topic.TopicType.Unknown -> TODO()
        }
        return if (parts.size < 3)
            null
        else {
            val name = parts.last()
            val node = parts.dropLast(1).fold(NodeIds.ObjectsFolder) { parent, item ->
                val path = "${parent.identifier}/${item}"
                if (folderNodes[path] == null) {
                    val folder = addFolderNode(parent, item)
                    folderNodes[path] = folder.nodeId
                    folder.nodeId
                } else {
                    folderNodes[path]
                }
            }
            name to node
        }
    }

    private fun addVariableNode(
        parent: NodeId,
        name: String,
        dataTypeId: NodeId,
        dataValue: DataValue,
        nodeId: NodeId = NodeId(namespaceIndex, parent.identifier.toString()+"/"+name),
        referenceTypeId: NodeId = NodeIds.HasComponent,
        accessLevel: Set<AccessLevel> = AccessLevel.READ_WRITE
    ): UaVariableNode {
        val variableNode = UaVariableNode.UaVariableNodeBuilder(nodeContext).run {
            setNodeId(nodeId)
            setAccessLevel(AccessLevel.toValue(accessLevel))
            setUserAccessLevel(AccessLevel.toValue(accessLevel))
            setBrowseName(QualifiedName(parent.namespaceIndex, name))
            setDisplayName(LocalizedText.english(name))
            setDataType(dataTypeId)
            setValueRank(valueRankOf(dataValue))
            setTypeDefinition(NodeIds.BaseDataVariableType)
            setMinimumSamplingInterval(100.0)
            setValue(dataValue)
            build()
        }

        nodeManager.addNode(variableNode)

        inverseReferenceTo(
            variableNode,
            parent,
            referenceTypeId
        )

        return variableNode
    }

    private fun setVariableValue(
        id: String,
        variableNode: UaVariableNode,
        dataValue: DataValue
    ) {
        variableNodesTS[id] = dataValue.serverTime // so that we know in the observer that it was set by us
        val valueRank = valueRankOf(dataValue)
        if (valueRank != ValueRanks.Scalar || variableNode.valueRank != ValueRanks.Scalar) { // the elements can have another type now
            val dataTypeId = dataValue.value.dataType.orElse(OpcUaDataType.Variant).nodeId
            if (variableNode.valueRank != valueRank) variableNode.valueRank = valueRank
            if (variableNode.dataType != dataTypeId) variableNode.dataType = dataTypeId
        }
        variableNode.value = dataValue
    }

    private fun valueRankOf(dataValue: DataValue): Int = dataValue.value.value.let {
        if (it is Matrix) it.valueRank else if (it is Array<*>) ValueRanks.OneDimension else ValueRanks.Scalar
    }

    private fun variableHasChanged(id: String, variableNode: UaVariableNode, dataValue: DataValue)
    {
        val tsOld = variableNodesTS[id]?.javaTime
        val tsNew = dataValue.serverTime?.javaTime
        if (tsOld != tsNew) { // check if it was changed by a client (not by our server itself)
            logger.finest {"variableHasChanged: ${variableNode.nodeId}" }
            publishVariableValue(id, dataValue)
        }
    }

    private fun publishVariableValue(id: String, dataValue: DataValue) {
        variableTopics[id]?.let { topic ->
            val data = TopicValue(
                value = toJsonValue(dataValue.value.value),
                statusCode = if (dataValue.statusCode.isGood) TopicStatus.GOOD else TopicStatus.BAD,
                sourceTime = dataValue.sourceTime?.javaInstant ?: Instant.now(),
                serverTime = dataValue.serverTime?.javaInstant ?: Instant.now()
            )
            config.writeValue(DataPoint(topic, data))
        }
    }

    /** The value is sent to the driver as JSON, which can't contain the other types of OPC UA. */
    private fun toJsonValue(value: Any?): Any? = when (value) {
        is DateTime -> value.javaInstant
        is ByteString -> value.bytesOrEmpty()
        is UUID -> value.toString()
        is LocalizedText -> value.text
        is QualifiedName -> value.toParseableString()
        is NodeId -> value.toParseableString()
        is ExpandedNodeId -> value.toParseableString()
        is XmlElement -> value.fragment
        is StatusCode -> value.value
        is UNumber -> value.toString().toBigInteger()
        is Variant -> toJsonValue(value.value)
        null -> null
        else -> OpcUaValueReader.toJsonArray(value, ::toJsonElement) ?: value
    }

    /** JSON has no infinite numbers, the driver would take them for too large ones. */
    private fun toJsonElement(value: Any?): Any? = toJsonValue(value).let {
        if (it is Double && it.isInfinite() || it is Float && it.isInfinite()) it.toString() else it
    }

    /** The type comes from the elements. An array that OPC UA doesn't know, for example with objects, becomes text. */
    private fun toArray(value: JsonArray, current: DataValue?): Variant {
        // A list of numbers keeps its type, also when all of them happen to be integers
        val known = current?.takeIf { value.isEmpty || it.value.dataType.orElse(null) in OpcUaValueType.Number.types }
        listOfNotNull(known, OpcUaValueConverter.NO_VALUE).forEach {
            try {
                return OpcUaValueConverter.toVariant(value.list, OpcUaValueType.Any, ValueRanks.Any, it)
            } catch (_: OpcUaValueConverter.ConversionException) {
                // the type of the current value doesn't fit
            }
        }
        return Variant(value.encode())
    }

    private fun getDataValue(data: TopicValue, node: UaVariableNode?): DataValue {
        val value = when (data.value) {
            is Buffer -> Variant(data.value.toString()) // MQTT Driver with RAW Format sends a Buffer
            is JsonArray -> toArray(data.value, node?.value)
            is JsonObject -> Variant(data.value.encode()) // a structure, the clients don't know its type
            else -> Variant(data.value)
        }
        return DataValue(
            value,
            if (data.isStatusGood()) StatusCode.GOOD else OpcUaValueConverter.toStatusCode(data.statusCode),
            DateTime(data.sourceTime),
            DateTime(data.serverTime)
        )
    }


    private fun addFolderNode(parentNodeId: NodeId, name: String): UaFolderNode {
        val folderNode = UaFolderNode(
            nodeContext,
            NodeId(namespaceIndex, parentNodeId.identifier.toString()+"/"+name),
            QualifiedName(parentNodeId.namespaceIndex, name),
            LocalizedText(name)
        )

        nodeManager.addNode(folderNode)

        inverseReferenceTo(
            folderNode,
            parentNodeId,
            NodeIds.HasComponent
        )

        return folderNode
    }
}