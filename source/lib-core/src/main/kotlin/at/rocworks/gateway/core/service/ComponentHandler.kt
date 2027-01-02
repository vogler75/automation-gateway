package at.rocworks.gateway.core.service

import at.rocworks.gateway.core.dashboard.ComponentSources
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import java.time.Instant
import java.util.*
import java.util.logging.Logger

class ComponentHandler internal constructor(
    private val vertx : Vertx,
    private val config: JsonObject,
    shutdown: GatewayShutdown?,
    private val factory: (Component.ComponentType, JsonObject) -> Component?)
{
    constructor(vertx: Vertx, config: JsonObject, factory: (Component.ComponentType, JsonObject) -> Component?) :
        this(vertx, config, null, factory)

    data class ComponentRecord(
        val id: String,
        val type: Component.ComponentType,
        val config: JsonObject,
        @Volatile var component: Component?
    ) {
        /** False when the component is disabled, also when this was done while the gateway is running */
        @Volatile var isActive = isEnabled()
            internal set(value) {
                if (field != value && deploymentId == null) deploymentSince = Instant.now()
                field = value
            }

        internal var deploymentId: String? = null // null if it is not running
        internal var isDeploymentPending = false // the start or stop has not ended
        internal var owner: ComponentHandler? = null // the list is shared by all handlers
        internal val finalStop: Promise<Void> = Promise.promise()

        private val created = Instant.now()

        /** Time of the last start or stop, also if the start has failed */
        @Volatile internal var deploymentSince: Instant = created

        /** Why the component could not be created or started, drivers and loggers that exist have their own errors */
        @Volatile internal var startError: String? = null
            private set
        @Volatile internal var startErrorTime: Instant? = null
            private set

        internal fun startFailed(error: String) {
            startErrorTime = Instant.now()
            startError = SecretFilter(config).remove(error)
        }

        /** See [ComponentSources]. Kept, because many topics take a while to parse. */
        internal val sources by lazy { ComponentSources.of(this) }

        val isReadinessCheck get() = config.getValue("ReadinessCheck") != false

        /** Null for servers. A driver or logger that could not be started is not connected. */
        fun getConnection(): ConnectionStatus.Snapshot? {
            if (group != Component.ComponentGroup.Driver && group != Component.ComponentGroup.Logger) return null
            val status = component?.connectionStatus?.current ?: ConnectionStatus.Snapshot(ConnectionStatus.State.Stopped, created, startError, startErrorTime)
            return if (isActive && status.state == ConnectionStatus.State.Stopped) status.copy(state = ConnectionStatus.State.Disconnected) else status
        }

        fun isEnabled(): Boolean = config.getBoolean("Enabled", false)
        val group: Component.ComponentGroup
            get() = when (type) {
                Component.ComponentType.GraphQLServer,
                Component.ComponentType.OpcUaServer,
                Component.ComponentType.MqttServer,
                Component.ComponentType.BacNetServer -> Component.ComponentGroup.Server
                Component.ComponentType.OpcUaDriver,
                Component.ComponentType.MqttDriver,
                Component.ComponentType.Plc4xDriver -> Component.ComponentGroup.Driver
                Component.ComponentType.InfluxDBLogger,
                Component.ComponentType.QuestDBLogger,
                Component.ComponentType.IoTDBLogger,
                Component.ComponentType.JdbcLogger,
                Component.ComponentType.KafkaLogger,
                Component.ComponentType.MqttLogger,
                Component.ComponentType.Neo4jLogger,
                Component.ComponentType.OpenSearchLogger,
                Component.ComponentType.ImplyLogger -> Component.ComponentGroup.Logger
                Component.ComponentType.None -> Component.ComponentGroup.None
            }
    }

    /** The process ends, nothing is started anymore. */
    @Volatile private var isStopping = false

    companion object {
        private val logger = Logger.getLogger(ComponentHandler::class.java.simpleName)
        private val components = Collections.synchronizedMap(LinkedHashMap<String, ComponentRecord>())

        /** All components of the gateway, also those that are not started yet */
        fun getAllComponents(): List<ComponentRecord> = synchronized(components) { components.values.toList() }

        /** The components because of which the gateway is not ready */
        fun getNotReadyComponents(): List<ComponentRecord> = getAllComponents().filter {
            it.isActive && it.isReadinessCheck && it.getConnection()?.state == ConnectionStatus.State.Disconnected
        }

        fun componentStarted(component: Component) {
            logger.info("Component ${component.getComponentName()} started.")
        }

        fun componentStopped(component: Component) {
            logger.info("Component ${component.getComponentName()} stopped.")
        }
    }
    
    init {
        // All are known before the first one is started, so that the gateway is not ready too early
        val records = ArrayList<ComponentRecord>()
        listOf("Drivers", "Servers", "Loggers").forEach { group ->
            config.getJsonObject(group)
                ?.filter { it.value is JsonArray }
                ?.forEach { (type, list) ->
                    (list as JsonArray)
                        .filterIsInstance<JsonObject>()
                        .forEach { config ->
                            val name = type + (group.removeSuffix("s"))
                            val componentType = try {
                                Component.ComponentType.valueOf(name)
                            } catch (e: IllegalArgumentException) {
                                logger.severe("Unknown component type [$name]!")
                                Component.ComponentType.None
                            }
                            try {
                                createRecord(componentType, config)?.let {
                                    records.add(it)
                                    addRecord(it)
                                }
                            } catch (e: Exception) {
                                logger.severe("Invalid configuration of a component [$name]: $e")
                            }
                        }
                }
        }
        // The process can already end while the components are created
        shutdown?.componentHandler = this
        if (shutdown?.isRunning == true) isStopping = true
        for (record in records) {
            if (isStopping) break
            if (record.isEnabled()) record.component = createOrNull(record)
            deployRecord(record)
        }
    }

    private fun notSupported(record: ComponentRecord): Component? {
        record.startFailed("This application does not support the type ${record.type}")
        return null
    }

    /** One component with a wrong configuration must not prevent the start of the others. */
    private fun createOrNull(record: ComponentRecord): Component? {
        fun failed(e: Throwable): Component? {
            val reason = SecretFilter(record.config).remove(e.toString())
            logger.severe("Component [${record.type}/${record.id}] can't be created, check its configuration: $reason")
            record.startFailed("Can't be created, check the configuration: ${ConnectionStatus.textOf(e)}")
            return null
        }
        return try {
            factory(record.type, record.config)
                ?: notSupported(record)
        } catch (e: Exception) {
            failed(e)
        } catch (e: LinkageError) { // a missing or incompatible library
            failed(e)
        }
    }

    fun getConfig(): JsonObject {
        val drivers = JsonObject()
        val servers = JsonObject()
        val loggers = JsonObject()

        fun add(group: JsonObject, component: ComponentRecord) {
            val key = component.type.name.removeSuffix(component.group.name)
            if (group.containsKey(key))
                group.getJsonArray(key).add(component.config)
            else
                group.put(key, JsonArray().add(component.config))
        }

        getAllComponents().forEach { component ->
            when (component.group) {
                Component.ComponentGroup.Server -> add(servers, component)
                Component.ComponentGroup.Driver -> add(drivers, component)
                Component.ComponentGroup.Logger -> add(loggers, component)
                else -> TODO()
            }
        }

        return JsonObject()
            .put("Drivers", drivers)
            .put("Servers", servers)
            .put("Loggers", loggers)
    }

    fun getComponents(): List<ComponentRecord> = getAllComponents()

    private fun createRecord(type: Component.ComponentType, config: JsonObject): ComponentRecord? {
        val enabled = config.getBoolean("Enabled", true)
        config.put("Enabled", enabled)

        // Get component id
        val componentId = config.getString("Id", UUID.randomUUID().toString())
        config.put("Id", componentId)

        return if (type != Component.ComponentType.None) ComponentRecord(componentId, type, config, null).also { it.owner = this } else null
    }

    private fun addRecord(record: ComponentRecord) {
        components["${record.type}/${record.id}"] = record
    }

    fun createComponent(type: Component.ComponentType, config: JsonObject) {
        val record = createRecord(type, config) ?: return
        if (record.isEnabled()) record.component = factory(type, config) ?: notSupported(record)
        addRecord(record)
        deployRecord(record)
    }

    fun deleteComponent(type: Component.ComponentType, id: String) {
        val key = "$type/$id"
        val record = components[key]
        if (record != null) {
            undeployComponent(type, id)
            components.remove(key)
        }
    }

    fun deployComponent(type: Component.ComponentType, id: String) {
        components["$type/$id"]?.let(::deployRecord)
    }

    private fun deployRecord(record: ComponentRecord) {
        synchronized(record) {
            if (record.component == null || isStopping) return
            record.isActive = true
        }
        adjustDeployment(record)
    }

    fun undeployComponent(type: Component.ComponentType, id: String) {
        components["$type/$id"]?.let {
            it.isActive = false
            adjustDeployment(it)
        }
    }

    /** To be used when the process ends. The returned future completes when all components of the group are stopped. */
    fun stopComponents(group: Component.ComponentGroup): Future<Void> {
        isStopping = true
        val stops = getAllComponents().filter { it.owner === this && it.group == group }.map(::stopFinally)
        return Future.join(stops).mapEmpty()
    }

    /** False as long as a component is running, or if it is still starting, connecting or stopping. */
    fun isStopped(): Boolean = getAllComponents().filter { it.owner === this }.all {
        synchronized(it) { it.deploymentId == null && !it.isDeploymentPending && it.component?.isConnecting != true }
    }

    private fun stopFinally(record: ComponentRecord): Future<Void> {
        val component = record.component ?: return Future.succeededFuture()
        component.isFinalStop = true
        synchronized(record) { record.isActive = false }
        adjustDeployment(record)
        return synchronized(record) {
            // A driver can wait for its first connection for any time, and it has no values before
            val isStarting = record.isDeploymentPending && record.deploymentId == null
            if (!record.isDeploymentPending || isStarting && record.group != Component.ComponentGroup.Logger) Future.succeededFuture()
            else record.finalStop.future()
        }
    }

    /**
     * Starts or stops the component if it is not in the requested state. Vert.x can't stop a component that is still
     * starting, for example a driver that waits for its first connection, so this is done when the start has ended.
     */
    private fun adjustDeployment(record: ComponentRecord) {
        val component = record.component ?: return
        val deploymentId = synchronized(record) {
            if (record.isDeploymentPending || record.isActive == (record.deploymentId != null)) return
            record.isDeploymentPending = true
            record.deploymentId
        }
        if (deploymentId == null) {
            vertx.deployVerticle(component).onComplete { result ->
                if (result.succeeded()) {
                    logger.info("Component ${component.getComponentName()} started successfully")
                } else if (!isStopping) {
                    logger.severe("Failed to start component: " + result.cause())
                }
                if (result.failed()) record.startFailed(ConnectionStatus.textOf(result.cause()))
                deploymentChanged(record, result.result())
                if (result.succeeded()) adjustDeployment(record)
            }
        } else {
            vertx.undeploy(deploymentId).onComplete { result ->
                if (result.succeeded()) {
                    logger.info("Component stopped successfully")
                } else {
                    logger.severe("Failed to stop component: " + result.cause())
                }
                deploymentChanged(record, null)
                adjustDeployment(record)
            }
        }
    }

    private fun deploymentChanged(record: ComponentRecord, deploymentId: String?) {
        synchronized(record) {
            record.deploymentId = deploymentId
            record.isDeploymentPending = false
            record.deploymentSince = Instant.now()
        }
        if (isStopping && deploymentId == null) record.finalStop.tryComplete()
    }
}
