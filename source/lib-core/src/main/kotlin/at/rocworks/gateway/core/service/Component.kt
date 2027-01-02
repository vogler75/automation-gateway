package at.rocworks.gateway.core.service

import at.rocworks.gateway.core.graphql.GraphQLServer
import at.rocworks.gateway.core.mqtt.MqttDriver
import at.rocworks.gateway.logger.MqttLogger
import at.rocworks.gateway.core.mqtt.MqttServer
import at.rocworks.gateway.core.opcua.OpcUaDriver
import at.rocworks.gateway.core.opcua.OpcUaServer
import io.vertx.core.AbstractVerticle
import io.vertx.core.json.JsonObject
import java.util.logging.Level

abstract class Component(val config: JsonObject) : AbstractVerticle() {
    enum class ComponentStatus {
        None, Enabled, Disabled
    }

    enum class ComponentGroup {
        None, Server, Driver, Logger
    }

    enum class ComponentType {
        None,
        GraphQLServer, MqttServer, OpcUaServer, BacNetServer,
        OpcUaDriver, MqttDriver, Plc4xDriver,
        InfluxDBLogger,
        QuestDBLogger,
        IoTDBLogger,
        JdbcLogger,
        KafkaLogger,
        MqttLogger,
        Neo4jLogger,
        OpenSearchLogger,
        ImplyLogger
    }

    fun getComponentType() : ComponentType = ComponentType.valueOf(this.javaClass.simpleName)
    abstract fun getComponentGroup(): ComponentGroup
    abstract fun getComponentId(): String
    abstract fun getComponentConfig(): JsonObject

    fun getComponentName() = this.javaClass.simpleName+(if (getComponentId().isNotEmpty()) "/${getComponentId()}" else "")

    open fun getComponentStatus(): ComponentStatus = ComponentStatus.None

    /** Only drivers and loggers have a connection and metrics. */
    open val connectionStatus: ConnectionStatus? get() = null
    open val metrics: ComponentMetrics? get() = null

    /** The one that starts and stops this component */
    @Volatile internal var handler: ComponentHandler? = null

    /** True if this instance is not started again after the stop, then everything that is only in the memory gets lost. */
    @Volatile internal var isFinalStop = false

    /** The start is not needed anymore. Then a component that waits for something must let its start fail and stop waiting. */
    @Volatile internal var isStartCancelled = false
        private set

    internal open fun cancelStart() {
        isStartCancelled = true
    }

    /** To be called before the start of a component that replaces a stopped one with the same configuration. */
    internal fun continueFrom(previous: Component) {
        previous.metrics?.let { metrics?.continueFrom(it) }
        previous.connectionStatus?.let { connectionStatus?.continueFrom(it) }
    }

    // Only checked here. The logger belongs to the running component with this id, also while a new configuration is tried.
    private val logLevel = Level.parse(config.getString("LogLevel", "INFO"))

    /** An attempt to connect can still be going on after the stop. */
    internal open val isConnecting get() = false

    override fun start() {
        super.start()
        ComponentLogger.getLogger(this.javaClass.simpleName, getComponentId()).level = logLevel
        ComponentHandler.componentStarted(this) // TODO: do this via message bus?
    }

    override fun stop() {
        super.stop()
        ComponentHandler.componentStopped(this) // TODO: do this via message bus?
    }

    companion object {
        private val FACTORIES = mapOf<ComponentType, (JsonObject) -> Component>(
            ComponentType.GraphQLServer  to ::GraphQLServer,
            ComponentType.OpcUaServer    to ::OpcUaServer,
            ComponentType.OpcUaDriver    to ::OpcUaDriver,
            ComponentType.MqttServer     to ::MqttServer,
            ComponentType.MqttDriver     to ::MqttDriver,
            ComponentType.MqttLogger     to ::MqttLogger
        )

        /** The types of the [defaultFactory] */
        val DEFAULT_TYPES: Set<ComponentType> = FACTORIES.keys

        fun defaultFactory(type: Component.ComponentType, config: JsonObject): Component? = FACTORIES[type]?.invoke(config)
    }
}
