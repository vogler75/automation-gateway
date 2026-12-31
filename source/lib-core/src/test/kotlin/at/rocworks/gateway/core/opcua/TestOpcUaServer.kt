package at.rocworks.gateway.core.opcua

import org.eclipse.milo.opcua.sdk.core.AccessLevel
import org.eclipse.milo.opcua.sdk.core.Reference
import org.eclipse.milo.opcua.sdk.server.AddressSpace
import org.eclipse.milo.opcua.sdk.server.AddressSpace.RevisedDataItemParameters
import org.eclipse.milo.opcua.sdk.server.EndpointConfig
import org.eclipse.milo.opcua.sdk.server.ManagedNamespaceWithLifecycle
import org.eclipse.milo.opcua.sdk.server.OpcUaServer
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits
import org.eclipse.milo.opcua.sdk.server.items.DataItem
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem
import org.eclipse.milo.opcua.sdk.server.nodes.UaFolderNode
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode
import org.eclipse.milo.opcua.sdk.server.util.SubscriptionModel
import org.eclipse.milo.opcua.stack.core.NodeIds
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId
import org.eclipse.milo.opcua.stack.core.types.structured.ViewDescription
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** An OPC UA server without security. The variables are in the folder Objects/Test, their node ids are ns=2;s=<name> by default. */
class TestOpcUaServer(port: Int) : AutoCloseable {
    /** New subscriptions are refused when a session has this number of them */
    @Volatile var subscriptionLimit = 10

    /** The name of a variable that can be browsed, but not monitored */
    @Volatile var refused = ""

    /** The ids of the nodes that were browsed, once for each request */
    val browsed = CopyOnWriteArrayList<String>()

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
            })
            .build()
    ) { OpcTcpServerTransport(OpcTcpServerTransportConfig.newBuilder().build()) }

    private inner class Nodes : ManagedNamespaceWithLifecycle(server, "urn:test:nodes") {
        private val subscriptions = SubscriptionModel(server, this)
        private val variables = HashMap<String, UaVariableNode>()

        init {
            lifecycleManager.addLifecycle(subscriptions)
        }

        fun addFolder(name: String, id: String, parent: NodeId) =
            add(UaFolderNode(nodeContext, newNodeId(id), newQualifiedName(name), LocalizedText(name)), parent, NodeIds.HasComponent)

        fun addFolder(name: String, id: String, parent: String) = addFolder(name, id, newNodeId(parent))

        fun addVariable(name: String, value: Any, id: String, parent: String, reference: NodeId) {
            val node = UaVariableNode.UaVariableNodeBuilder(nodeContext)
                .setNodeId(newNodeId(id))
                .setAccessLevel(AccessLevel.toValue(AccessLevel.READ_WRITE))
                .setUserAccessLevel(AccessLevel.toValue(AccessLevel.READ_WRITE))
                .setBrowseName(newQualifiedName(name))
                .setDisplayName(LocalizedText(name))
                .setDataType(NodeIds.Int32)
                .setTypeDefinition(NodeIds.BaseDataVariableType)
                .setValue(DataValue(Variant(value)))
                .build()
            variables[name] = node
            add(node, newNodeId(parent), reference)
        }

        fun set(name: String, value: Any) {
            variables.getValue(name).value = DataValue(Variant(value))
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
            return super.browse(context, view, nodeIds)
        }

        override fun onCreateDataItem(item: ReadValueId, interval: Double, queueSize: UInteger): RevisedDataItemParameters {
            check(item.nodeId != newNodeId(refused))
            return super.onCreateDataItem(item, interval, queueSize)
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
        nodes.addVariable(name, value, id, parent, reference)

    fun addFolder(name: String, id: String = name, parent: String = "Test") = nodes.addFolder(name, id, parent)

    fun addReference(parent: String, id: String, reference: NodeId = NodeIds.Organizes) = nodes.addReference(parent, id, reference)

    fun set(name: String, value: Int) = nodes.set(name, value)

    /** The number of monitored items of all clients */
    fun monitoredItems() = server.subscriptions.values.sumOf { it.monitoredItems.size }

    override fun close() {
        nodes.shutdown()
        server.shutdown().get(10, TimeUnit.SECONDS)
    }
}
