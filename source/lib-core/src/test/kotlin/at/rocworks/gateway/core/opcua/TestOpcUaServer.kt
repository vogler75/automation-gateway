package at.rocworks.gateway.core.opcua

import org.eclipse.milo.opcua.sdk.core.AccessLevel
import org.eclipse.milo.opcua.sdk.core.Reference
import org.eclipse.milo.opcua.sdk.core.dtd.BinaryDataTypeCodec
import org.eclipse.milo.opcua.sdk.core.types.DynamicStructType
import org.eclipse.milo.opcua.sdk.core.types.DynamicUnionType
import org.eclipse.milo.opcua.sdk.core.types.DynamicUnionType.UnionValue
import org.eclipse.milo.opcua.sdk.core.types.codec.DynamicCodecFactory
import org.eclipse.milo.opcua.sdk.core.typetree.DataType
import org.eclipse.milo.opcua.sdk.server.AddressSpace
import org.eclipse.milo.opcua.sdk.server.AddressSpace.RevisedDataItemParameters
import org.eclipse.milo.opcua.sdk.server.AddressSpace.RevisedEventItemParameters
import org.eclipse.milo.opcua.sdk.server.EndpointConfig
import org.eclipse.milo.opcua.sdk.server.ManagedNamespaceWithLifecycle
import org.eclipse.milo.opcua.sdk.server.OpcUaServer
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits
import org.eclipse.milo.opcua.sdk.server.ServiceSets
import org.eclipse.milo.opcua.sdk.server.conditions.AlarmCondition
import org.eclipse.milo.opcua.sdk.server.dtd.BinaryDataTypeDictionaryManager
import org.eclipse.milo.opcua.sdk.server.items.DataItem
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem
import org.eclipse.milo.opcua.sdk.server.methods.MethodInvocationHandler
import org.eclipse.milo.opcua.sdk.server.nodes.UaDataTypeNode
import org.eclipse.milo.opcua.sdk.server.nodes.UaFolderNode
import org.eclipse.milo.opcua.sdk.server.nodes.UaMethodNode
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectNode
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode
import org.eclipse.milo.opcua.sdk.server.servicesets.impl.DefaultAttributeServiceSet
import org.eclipse.milo.opcua.sdk.server.util.SubscriptionModel
import org.eclipse.milo.opcua.stack.core.AttributeId
import org.eclipse.milo.opcua.stack.core.NodeIds
import org.eclipse.milo.opcua.stack.core.StatusCodes
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort
import org.eclipse.milo.opcua.stack.core.types.enumerated.StructureType
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn
import org.eclipse.milo.opcua.stack.core.types.structured.CallMethodResult
import org.eclipse.milo.opcua.stack.core.types.structured.EnumDefinition
import org.eclipse.milo.opcua.stack.core.types.structured.EnumDescription
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryData
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryReadDetails
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryReadRequest
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryReadResponse
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryReadResult
import org.eclipse.milo.opcua.stack.core.types.structured.HistoryReadValueId
import org.eclipse.milo.opcua.stack.core.types.structured.ReadRawModifiedDetails
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId
import org.eclipse.milo.opcua.stack.core.types.structured.StructureDefinition
import org.eclipse.milo.opcua.stack.core.types.structured.StructureDescription
import org.eclipse.milo.opcua.stack.core.types.structured.StructureField
import org.eclipse.milo.opcua.stack.core.types.structured.ViewDescription
import org.eclipse.milo.opcua.stack.core.types.structured.WriteValue
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** An OPC UA server without security. The variables are in the folder Objects/Test, their node ids are ns=2;s=<name> by default. */
class TestOpcUaServer(port: Int) : AutoCloseable {
    /** New subscriptions are refused when a session has this number of them */
    @Volatile var subscriptionLimit = 10

    /** The name of a variable that can be browsed, but not monitored */
    @Volatile var refused = ""

    /** The id of a node that can't be browsed */
    @Volatile var hidden = ""

    /** The ids of the nodes that were browsed, once for each request */
    val browsed = CopyOnWriteArrayList<String>()

    /** The ids of the nodes whose data type was read */
    val typesRead = CopyOnWriteArrayList<String>()

    /** Requests to read the definition of a data type wait for it */
    @Volatile var typeGate = CountDownLatch(0)

    /** The ids of the data types whose definition was read */
    val definitionsRead = CopyOnWriteArrayList<String>()

    /** The definitions of the data types can't be read */
    @Volatile var definitionsFail = false

    /** The type dictionaries can't be read */
    @Volatile var dictionariesFail = false

    /** How often the values of the nodes were read, also by the subscriptions of the server itself */
    private val valuesRead = ConcurrentHashMap<String, Int>()

    /** The ids and values of all requests to write */
    val written = CopyOnWriteArrayList<Pair<String, DataValue>>()

    /** The number of requests to subscribe to events that fail */
    @Volatile var refusedEventItems = 0

    /** The size of the event queue of a node that a client gets at most */
    @Volatile var eventQueueSize = 100_000

    /** Can be given to another server, like the history of a server that is started again */
    var history = TestHistory()

    /** Milliseconds that the server keeps a new subscription without its client at most */
    @Volatile var maxSubscriptionLifetime = 3_600_000.0

    private val server = OpcUaServer(
        OpcUaServerConfig.builder()
            .setApplicationUri("urn:test:server")
            .setApplicationName(LocalizedText.english("test"))
            .setCertificateManager(DefaultCertificateManager())
            .setEndpoints(setOf(
                EndpointConfig.newBuilder().setBindAddress("127.0.0.1").setHostname("127.0.0.1").setBindPort(port)
                    .addTokenPolicies(OpcUaServerConfig.USER_TOKEN_POLICY_ANONYMOUS).build()
            ))
            .setLimits(object : OpcUaServerConfigLimits {
                override fun getMaxSubscriptionsPerSession() = uint(subscriptionLimit)
                override fun getMinSubscriptionLifetime() = minOf(10_000.0, maxSubscriptionLifetime)
                override fun getMaxSubscriptionLifetime() = this@TestOpcUaServer.maxSubscriptionLifetime
            })
            .build(),
        { OpcTcpServerTransport(OpcTcpServerTransportConfig.newBuilder().build()) },
        object : ServiceSets {
            override fun createAttributeServiceSet(server: OpcUaServer) = object : DefaultAttributeServiceSet(server) {
                // Milo doesn't tell an address space that it should release continuation points
                override fun onHistoryRead(context: ServiceRequestContext, request: HistoryReadRequest): HistoryReadResponse {
                    if (!request.releaseContinuationPoints) return super.onHistoryRead(context, request)
                    val results = request.nodesToRead!!.map { history.release(it.continuationPoint) }
                    return HistoryReadResponse(createResponseHeader(request), results.toTypedArray(), emptyArray())
                }
            }
        }
    )

    private inner class Nodes : ManagedNamespaceWithLifecycle(server, "urn:test:nodes") {
        private val subscriptions = SubscriptionModel(server, this)
        private val variables = HashMap<String, UaVariableNode>()

        init {
            lifecycleManager.addLifecycle(subscriptions)
        }

        fun addFolder(name: String, id: String, parent: NodeId): UaFolderNode =
            UaFolderNode(nodeContext, newNodeId(id), newQualifiedName(name), LocalizedText(name)).also { add(it, parent, NodeIds.HasComponent) }

        fun addFolder(name: String, id: String, parent: String) = addFolder(name, id, newNodeId(parent))

        fun addVariable(name: String, value: Any?, id: String, parent: String, reference: NodeId, dataType: NodeId, valueRank: Int, access: Set<AccessLevel>) {
            val node = UaVariableNode.UaVariableNodeBuilder(nodeContext)
                .setNodeId(newNodeId(id))
                .setAccessLevel(AccessLevel.toValue(access))
                .setUserAccessLevel(AccessLevel.toValue(access))
                .setBrowseName(newQualifiedName(name))
                .setDisplayName(LocalizedText(name))
                .setDataType(dataType)
                .setValueRank(valueRank)
                .setTypeDefinition(NodeIds.BaseDataVariableType)
                .setValue(DataValue(Variant(value)))
                .build()
            variables[name] = node
            add(node, newNodeId(parent), reference)
        }

        fun addDataType(name: String, parent: NodeId) = add(
            UaDataTypeNode(nodeContext, newNodeId(name), newQualifiedName(name), LocalizedText(name), LocalizedText.NULL_VALUE, uint(0), uint(0), false),
            parent, NodeIds.HasSubtype
        )

        /** With a type [dictionary] only that one has the fields, as in servers before OPC UA 1.04. */
        fun addStructure(name: String, kind: StructureType, fields: List<StructureField>, abstract: Boolean, parent: NodeId, dictionary: BinaryDataTypeDictionaryManager?) {
            val typeId = newNodeId(name)
            val encodingId = newNodeId("$name.Binary")
            val definition = StructureDefinition(encodingId, parent, kind, fields.toTypedArray())
            val type = UaDataTypeNode(nodeContext, typeId, newQualifiedName(name), LocalizedText(name), LocalizedText.NULL_VALUE,
                uint(0), uint(0), null, null, null, abstract, definition)
            add(type, parent, NodeIds.HasSubtype)
            if (abstract) return
            val tree = server.updateDataTypeTree()
            val dataType = object : DataType {
                override fun getBrowseName() = type.browseName
                override fun getNodeId() = typeId
                override fun getBinaryEncodingId() = encodingId
                override fun getXmlEncodingId() = null
                override fun getJsonEncodingId() = null
                override fun getDataTypeDefinition() = definition
                override fun isAbstract() = false
            }
            structures[name] = dataType
            val codec = DynamicCodecFactory.create(dataType, tree)
            if (dictionary != null) {
                dictionary.registerStructure(name, typeId, encodingId, BinaryDataTypeCodec.from(codec), StructureDescription(typeId, newQualifiedName(name), definition))
                type.dataTypeDefinition = null
            } else {
                server.dynamicDataTypeManager.registerType(typeId, codec, encodingId, null, null)
                add(UaObjectNode(nodeContext, encodingId, QualifiedName(0, "Default Binary"), LocalizedText("Default Binary"), LocalizedText.NULL_VALUE, uint(0), uint(0)),
                    typeId, NodeIds.HasEncoding)
            }
        }

        val structures = HashMap<String, DataType>()

        val dictionary by lazy { BinaryDataTypeDictionaryManager(nodeContext, namespaceUri).also { it.startup() } }

        fun set(name: String, value: Any?) {
            variables.getValue(name).value = DataValue(Variant(value))
        }

        fun set(name: String, value: DataValue) {
            variables.getValue(name).value = value
        }

        fun setBad(name: String, status: Long) {
            variables.getValue(name).value = DataValue(Variant.NULL_VALUE, StatusCode(status))
        }

        fun get(name: String): DataValue = variables.getValue(name).value

        fun setDataType(name: String, dataType: NodeId) {
            variables.getValue(name).dataType = dataType
        }

        fun addReference(parent: String, id: String, reference: NodeId) {
            val node = nodeManager.getNode(newNodeId(id)).get()
            node.addReference(Reference(node.nodeId, reference, newNodeId(parent).expanded(), Reference.Direction.INVERSE))
        }

        private fun add(node: UaNode, parent: NodeId, reference: NodeId) {
            nodeManager.addNode(node)
            node.addReference(Reference(node.nodeId, reference, parent.expanded(), Reference.Direction.INVERSE))
        }

        override fun browse(context: AddressSpace.BrowseContext, view: ViewDescription, nodeIds: List<NodeId>): List<AddressSpace.ReferenceResult> {
            nodeIds.forEach { browsed.add(it.identifier.toString()) }
            return super.browse(context, view, nodeIds).zip(nodeIds) { result, nodeId ->
                if (nodeId.identifier == hidden) AddressSpace.ReferenceResult.unknown() else result
            }
        }

        override fun read(context: AddressSpace.ReadContext, maxAge: Double, timestamps: TimestampsToReturn, ids: List<ReadValueId>): List<DataValue> {
            ids.filter { it.attributeId == AttributeId.DataType.uid() }.forEach { typesRead.add(it.nodeId.identifier.toString()) }
            ids.filter { it.attributeId == AttributeId.Value.uid() }.forEach { valuesRead.merge(it.nodeId.identifier.toString(), 1, Int::plus) }
            val definitions = ids.filter { it.attributeId == AttributeId.DataTypeDefinition.uid() }
            definitions.forEach { definitionsRead.add(it.nodeId.identifier.toString()) }
            if (definitions.isNotEmpty()) typeGate.await(20, TimeUnit.SECONDS)
            return super.read(context, maxAge, timestamps, ids).zip(ids) { value, id ->
                // Only dictionaries are read in parts
                if (definitionsFail && id in definitions || dictionariesFail && !id.indexRange.isNullOrEmpty()) DataValue(StatusCode(StatusCodes.Bad_Timeout)) else value
            }
        }

        override fun write(context: AddressSpace.WriteContext, values: List<WriteValue>): List<StatusCode> {
            values.forEach { written.add(Pair(it.nodeId.identifier.toString(), it.value)) }
            return super.write(context, values)
        }

        override fun historyRead(context: AddressSpace.HistoryReadContext, details: HistoryReadDetails, timestamps: TimestampsToReturn, ids: List<HistoryReadValueId>) =
            ids.map { history.read(it, details as ReadRawModifiedDetails, server.staticEncodingContext) }

        override fun onCreateDataItem(item: ReadValueId, interval: Double, queueSize: UInteger): RevisedDataItemParameters {
            check(item.nodeId != newNodeId(refused))
            return super.onCreateDataItem(item, interval, queueSize)
        }

        override fun onCreateEventItem(item: ReadValueId, queueSize: UInteger): RevisedEventItemParameters {
            check(refusedEventItems-- <= 0)
            return RevisedEventItemParameters(uint(minOf(queueSize.toInt(), eventQueueSize)))
        }

        fun addArea(name: String) = registerEventNotifier(addFolder(name, name, "Test"))

        fun addAlarm(name: String, area: String): AlarmCondition = AlarmCondition.create(nodeContext) {
            it.nodeId(newNodeId(name)).browseName(newQualifiedName(name)).severity(ushort(700)).withConfirm()
                .conditionSource(nodeManager.getNode(newNodeId(area)).get())
        }.also(server.conditionManager::register)

        fun fireEvents(source: String, type: NodeId, time: Instant, messages: Iterable<String>) {
            val event = server.eventInstantiator.createEvent(newNodeId("event" + System.nanoTime()), type)
            event.eventType = type
            event.sourceNode = newNodeId(source)
            event.sourceName = source
            event.time = DateTime(time)
            event.receiveTime = DateTime(time.plusMillis(5))
            event.severity = ushort(500)
            messages.forEach {
                event.eventId = ByteString.of(it.toByteArray())
                event.message = LocalizedText(it)
                server.eventNotifier.fire(event)
            }
            event.delete()
        }

        override fun onDataItemsCreated(items: List<DataItem>) = subscriptions.onDataItemsCreated(items)
        override fun onDataItemsModified(items: List<DataItem>) = subscriptions.onDataItemsModified(items)
        override fun onDataItemsDeleted(items: List<DataItem>) = subscriptions.onDataItemsDeleted(items)
        override fun onMonitoringModeChanged(items: List<MonitoredItem>) = subscriptions.onMonitoringModeChanged(items)
    }

    private val nodes = Nodes().also {
        it.startup()
        it.addFolder("Test", "Test", NodeIds.ObjectsFolder)
    }

    fun start() = apply { server.startup().get(10, TimeUnit.SECONDS) }

    fun add(name: String, value: Int, id: String = name, parent: String = "Test", reference: NodeId = NodeIds.HasComponent) =
        nodes.addVariable(name, value, id, parent, reference, NodeIds.Int32, -1, AccessLevel.READ_WRITE)

    fun addTyped(name: String, dataType: NodeId, value: Any? = null, valueRank: Int = -1, access: Set<AccessLevel> = AccessLevel.READ_WRITE) =
        nodes.addVariable(name, value, name, "Test", NodeIds.HasComponent, dataType, valueRank, access)

    fun addDataType(name: String, parent: NodeId) = nodes.addDataType(name, parent)

    fun addStructure(name: String, vararg fields: StructureField, kind: StructureType = StructureType.Structure,
                     abstract: Boolean = false, parent: NodeId = NodeIds.Structure, inDictionary: Boolean = false) =
        nodes.addStructure(name, kind, fields.toList(), abstract, parent, if (inDictionary) nodes.dictionary else null)

    /** An enumeration without definition has to be registered for the dictionary */
    fun addEnumToDictionary(name: String) =
        nodes.dictionary.registerEnum(EnumDescription(NodeId(2, name), QualifiedName(2, name), EnumDefinition(emptyArray()), ubyte(6)))

    /** A value of a structure that was added with [addStructure] */
    fun structure(type: String, vararg fields: Pair<String, Any?>): UaStructuredType {
        val dataType = nodes.structures.getValue(type)
        return if ((dataType.dataTypeDefinition as StructureDefinition).structureType == StructureType.Union) DynamicUnionType(dataType, fields.singleOrNull()?.let { UnionValue(it.first, it.second) })
        else @Suppress("UNCHECKED_CAST") DynamicStructType(dataType, linkedMapOf(*fields) as LinkedHashMap<String, Any>)
    }

    fun encode(value: UaStructuredType): ExtensionObject = ExtensionObject.encode(server.encodingContext, value)

    fun addFolder(name: String, id: String = name, parent: String = "Test") = nodes.addFolder(name, id, parent)

    /** A folder with events */
    fun addArea(name: String) = nodes.addArea(name)

    fun addAlarm(name: String, area: String) = nodes.addAlarm(name, area)

    fun removeNode(nodeId: NodeId) = server.addressSpaceManager.getManagedNode(nodeId).get().delete()

    /** Calls of the method get the result of the [handler], or the one of the server if it is null. */
    fun interceptMethod(nodeId: NodeId, handler: () -> StatusCode?) {
        val node = server.addressSpaceManager.getManagedNode(nodeId).get() as UaMethodNode
        val original = node.invocationHandler
        node.invocationHandler = MethodInvocationHandler { context, request ->
            handler()?.let { CallMethodResult(it, null, null, null) } ?: original.invoke(context, request)
        }
    }

    /** The message of an event is also its id. */
    fun fireEvents(source: String, messages: Iterable<String>, type: NodeId = NodeIds.BaseEventType, time: Instant = Instant.now()) =
        nodes.fireEvents(source, type, time, messages)

    fun addReference(parent: String, id: String, reference: NodeId = NodeIds.Organizes) = nodes.addReference(parent, id, reference)

    fun set(name: String, value: Any?) = nodes.set(name, value)
    fun set(name: String, value: DataValue) = nodes.set(name, value)

    /** Sets a value with a time and adds it to the history. */
    fun record(name: String, value: Any?, time: Instant) {
        val data = DataValue(Variant(value), StatusCode.GOOD, DateTime(time), DateTime(time))
        history.add(name, data)
        nodes.set(name, data)
    }

    /** Waits until the subscriptions have seen the current value of a node. */
    fun awaitSampled(name: String) {
        val count = valuesRead[name] ?: 0
        val end = System.nanoTime() + 20_000_000_000
        while ((valuesRead[name] ?: 0) < count + 2) {
            check(System.nanoTime() < end) { "[$name] is not sampled" }
            Thread.sleep(5)
        }
    }

    /** Without a value, as servers do when their device fails */
    fun setBad(name: String, status: Long) = nodes.setBad(name, status)

    fun get(name: String) = nodes.get(name)

    fun setDataType(name: String, dataType: NodeId) = nodes.setDataType(name, dataType)

    /** The number of monitored items of all clients */
    fun monitoredItems() = server.subscriptions.values.sumOf { it.monitoredItems.size }

    override fun close() {
        nodes.shutdown()
        server.shutdown().get(10, TimeUnit.SECONDS)
    }
}

/** A history in memory. */
class TestHistory {
    private val values = ConcurrentHashMap<String, CopyOnWriteArrayList<DataValue>>()
    private val continuations = ConcurrentHashMap<ByteString, Int>()

    /** The names of the nodes, once for each request */
    val requests = CopyOnWriteArrayList<String>()

    /** The errors of nodes by name */
    val errors = ConcurrentHashMap<String, Long>()

    /** Is called before each answer with the number of the request, from 1 on */
    @Volatile var onRead: (Int) -> Unit = {}

    /** Like servers that don't tell if there are more values than requested */
    @Volatile var hidesContinuations = false

    /** The most values in an answer, also if more are requested */
    @Volatile var maxValues = Int.MAX_VALUE

    /** The number of continuation points that were neither used nor released */
    val openContinuations get() = continuations.size

    @Volatile var released = 0
        private set

    fun add(name: String, vararg data: DataValue) {
        values.computeIfAbsent(name) { CopyOnWriteArrayList() }.addAll(data)
    }

    fun release(continuation: ByteString): HistoryReadResult {
        if (continuations.remove(continuation) != null) released++
        return HistoryReadResult(StatusCode.GOOD, null, null)
    }

    fun read(id: HistoryReadValueId, details: ReadRawModifiedDetails, context: EncodingContext): HistoryReadResult {
        val name = id.nodeId.identifier.toString()
        requests.add(name)
        onRead(requests.size)
        errors[name]?.let { return HistoryReadResult(StatusCode(it), null, null) }
        val start = if (id.continuationPoint.isNull) 0 else continuations.remove(id.continuationPoint)
            ?: return HistoryReadResult(StatusCode(StatusCodes.Bad_ContinuationPointInvalid), null, null)
        val range = values[name].orEmpty().filter { it.sourceTime!!.utcTime >= details.startTime.utcTime && it.sourceTime!!.utcTime < details.endTime.utcTime }
        val end = minOf(start + minOf(details.numValuesPerNode.toInt(), maxValues), range.size)
        val continuation = if (end < range.size && !hidesContinuations) ByteString.of("$name${requests.size}".toByteArray()).also { continuations[it] = end } else null
        val data = HistoryData(range.subList(start, end).toTypedArray())
        return HistoryReadResult(StatusCode.GOOD, continuation, ExtensionObject.encode(context, data))
    }
}

/** For tests in other packages */
fun loadTestKeyStore(directory: Path) {
    KeyStoreLoader.keyStoreLoader = KeyStoreLoader().load(directory)
}
