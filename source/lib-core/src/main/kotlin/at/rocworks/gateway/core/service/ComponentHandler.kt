package at.rocworks.gateway.core.service

import at.rocworks.gateway.core.config.ConfigService
import at.rocworks.gateway.core.dashboard.ComponentEndpoint
import at.rocworks.gateway.core.dashboard.ComponentMessages
import at.rocworks.gateway.core.dashboard.ComponentSources
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import java.time.Instant
import java.util.*
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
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

        /** What is saved. While it is not sure that the component can be started, it is the previous one or null. */
        @Volatile internal var confirmedConfig: JsonObject? = config

        internal var deploymentId: String? = null // null if it is not running
        internal var change: Future<Void>? = null // the start or stop that has not ended
        internal val isDeploymentPending get() = change != null
        internal var isUsed = false // the component was started before, then the next start needs a new one
        internal var owner: ComponentHandler? = null // the list is shared by all handlers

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
            get() = groupOf(type)
    }

    /** To change the configuration of these components, null if this is not possible (yet). */
    @Volatile var configService: ConfigService? = null

    /** The process ends, nothing is started anymore. */
    @Volatile private var isStopping = false

    private val context = vertx.getOrCreateContext()

    /** The last operation of each component, as long as it has not ended */
    private val operations = HashMap<String, Future<*>>()

    /** The parts of the configuration that are no components, in the order of the file. Only used to write them again. */
    private val otherConfig = JsonObject()

    /** Not in the list anymore, but they have not stopped yet */
    private val removed = CopyOnWriteArrayList<ComponentRecord>()

    // How long an operation waits, in milliseconds
    internal var startTime = 30_000L
    internal var driverStartTime = 1_000L // it can wait for its first connection for any time
    internal var stopTime = 30_000L

    companion object {
        fun groupOf(type: Component.ComponentType): Component.ComponentGroup = when (type) {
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

        private const val MAX_OLD_CONFIGS = 100
        private val GROUPS = listOf("Drivers", "Servers", "Loggers")
        private val VERTX_SERVERS = setOf(Component.ComponentType.MqttServer, Component.ComponentType.GraphQLServer) // can share a port

        private val logger = Logger.getLogger(ComponentHandler::class.java.simpleName)
        private val components = LinkedHashMap<String, ComponentRecord>() // guarded by itself, like the next two
        private val oldConfigs = ArrayDeque<JsonObject>()
        private var secretFilter: SecretFilter? = null
        private val otherListeners = LinkedHashMap<ComponentEndpoint.Listener, String>() // with their names

        /**
         * For a listener that is no component. Fails if a component uses the port, because Vert.x would share it between
         * servers with the same address instead of an error.
         */
        fun reservePort(name: String, host: String, port: Int): ComponentEndpoint.Listener = synchronized(components) {
            val listener = ComponentEndpoint.Listener(port, listOf(host), false)
            getPortUser(listener, null)?.let { throw IllegalStateException("The port is already used by $it") }
            otherListeners[listener] = name
            listener
        }

        fun releasePort(listener: ComponentEndpoint.Listener) = synchronized(components) { otherListeners.remove(listener) }

        private fun getPortUser(listener: ComponentEndpoint.Listener, except: ComponentRecord?, isUser: (ComponentRecord) -> Boolean = { it.isActive }): String? = synchronized(components) {
            components.values.find {
                it !== except && isUser(it) && ComponentEndpoint.listenerOf(it.type, it.config)?.overlaps(listener) == true
            }?.let { "${it.type}/${it.id}" } ?: getOtherPortUser(listener)
        }

        private fun getOtherPortUser(listener: ComponentEndpoint.Listener): String? = synchronized(components) {
            otherListeners.entries.find { it.key.overlaps(listener) }?.value
        }

        private fun keyOf(type: Component.ComponentType, id: String) = "$type/$id"
        private fun find(key: String) = synchronized(components) { components[key] }

        private fun put(record: ComponentRecord) = synchronized(components) {
            components.put(keyOf(record.type, record.id), record)?.let(::keepSecrets)
            secretFilter = null
        }

        private fun remove(record: ComponentRecord) = synchronized(components) {
            components.remove(keyOf(record.type, record.id), record)
            keepSecrets(record)
            secretFilter = null
        }

        private fun keepSecrets(record: ComponentRecord) {
            oldConfigs.addLast(record.config)
            if (oldConfigs.size > MAX_OLD_CONFIGS) oldConfigs.removeFirst()
        }

        /**
         * Knows the secrets of all components, because a message can contain the ones of another component. Also those of
         * components that were changed or deleted, they can still be in older messages.
         */
        fun getSecretFilter(): SecretFilter = synchronized(components) {
            secretFilter ?: SecretFilter(JsonObject().put("Components", JsonArray(components.values.map { it.config } + oldConfigs))).also { secretFilter = it }
        }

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
        config.forEach { (name, value) -> if (name !in GROUPS) otherConfig.put(name, value) }
        GROUPS.forEach { group ->
            val otherTypes = JsonObject()
            otherConfig.put(group, otherTypes)
            config.getJsonObject(group)?.forEach { (type, list) -> if (list !is JsonArray) otherTypes.put(type, list) }
            config.getJsonObject(group)
                ?.filter { it.value is JsonArray }
                ?.forEach { (type, list) ->
                    val unused = JsonArray()
                    otherTypes.put(type, unused)
                    (list as JsonArray)
                        .filter { (it is JsonObject).also { isObject -> if (!isObject) unused.add(it) } }
                        .map { it as JsonObject }
                        .forEach { config ->
                            val name = type + (group.removeSuffix("s"))
                            val componentType = try {
                                Component.ComponentType.valueOf(name)
                            } catch (e: IllegalArgumentException) {
                                logger.severe("Unknown component type [$name]!")
                                Component.ComponentType.None
                            }
                            var isUsed = false
                            try {
                                createRecord(componentType, config)?.let {
                                    if (find(keyOf(it.type, it.id))?.owner === this) {
                                        logger.severe("The Id [${it.id}] of a component [$name] is used twice, only the first one is started!")
                                    } else {
                                        records.add(it)
                                        put(it)
                                        isUsed = true
                                    }
                                }
                            } catch (e: Exception) {
                                logger.severe("Invalid configuration of a component [$name]: $e")
                            }
                            if (!isUsed) unused.add(config)
                        }
                }
        }
        // The process can already end while the components are created
        shutdown?.componentHandler = this
        if (shutdown?.isRunning == true) isStopping = true
        for (record in records) {
            if (isStopping) break
            if (!record.isEnabled()) continue
            // The start of the others fails if the port is in use
            val portUser = ComponentEndpoint.listenerOf(record.type, record.config)?.let { listener ->
                getPortUser(listener, record) { it.type in VERTX_SERVERS && record.type in VERTX_SERVERS && isStarted(it) }
            }
            if (portUser != null) {
                record.startFailed("The port is already used by $portUser")
                logger.severe("Component [${record.type}/${record.id}] can't be started: The port is already used by $portUser")
                continue
            }
            record.component = try {
                create(record)
            } catch (e: ComponentException) { // must not prevent the start of the others
                continue
            }
            if (!isStopping) adjustDeployment(record)
        }
    }

    /** Throws a [ComponentException]. Can take some time, so it must not be called by an event loop. */
    private fun create(record: ComponentRecord): Component {
        fun invalid(e: Throwable): ComponentException {
            val secrets = SecretFilter(record.config)
            logger.severe("Component [${record.type}/${record.id}] can't be created, check its configuration: ${secrets.remove(e.toString())}")
            return ComponentException(ComponentException.Error.InvalidConfig, "Can't be created, check the configuration: ${secrets.remove(ConnectionStatus.textOf(e))}")
        }
        val error = try {
            factory(record.type, record.config)?.let {
                it.handler = this
                return it
            }
            ComponentException(ComponentException.Error.NotSupported, "This application does not support the type ${record.type}")
        } catch (e: Exception) {
            invalid(e)
        } catch (e: LinkageError) { // a missing or incompatible library
            invalid(e)
        }
        record.startFailed(error.message)
        throw error
    }

    private fun createOnWorker(record: ComponentRecord): Future<Component> = context.executeBlocking(Callable { create(record) }, false).map { it!! }

    /**
     * A copy of the current configuration of all components, with everything else that was in the loaded one. Changes of
     * a create or update are included when it was successful.
     */
    fun getConfig(): JsonObject {
        val result = otherConfig.copy()
        getAllComponents().groupBy { it.group to it.type }.forEach { (key, records) ->
            val (group, type) = key
            val types = result.getJsonObject("${group}s")
            val name = type.name.removeSuffix(group.name)
            // The other ones are last, of two components with the same id the first one is used
            val unused = types.getValue(name) as? JsonArray ?: JsonArray()
            types.put(name, JsonArray(records.mapNotNull { it.confirmedConfig?.copy() }).addAll(unused))
        }
        GROUPS.forEach { group ->
            val types = result.getJsonObject(group)
            types.filter { (it.value as? JsonArray)?.isEmpty == true }.map { it.key }.forEach(types::remove)
        }
        return result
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

    /** The messages that the component keeps in memory without secrets, the oldest first. All of them if last is 0. */
    fun getMessages(type: Component.ComponentType, id: String, last: Int): List<ComponentMessages.LogMessage> =
        find(keyOf(type, id))?.let { ComponentMessages.getLast(it, last, getSecretFilter()) }.orEmpty()

    // ---- Operations. Their futures fail with a [ComponentException]. ----

    /** Operations of the same component are done one after the other. The first one is started immediately. */
    private fun <T> inOrder(key: String, operation: () -> Future<T>): Future<T> {
        val promise = Promise.promise<T>()
        val result = promise.future()
        val previous = synchronized(operations) { operations.put(key, result) }
        fun run() {
            try {
                operation()
            } catch (e: Exception) {
                Future.failedFuture(e)
            }.onComplete {
                synchronized(operations) { operations.remove(key, result) }
                promise.handle(it)
            }
        }
        if (previous == null) run() else previous.onComplete { run() }
        return result
    }

    private fun <T> change(type: Component.ComponentType, id: String, operation: (ComponentRecord) -> Future<T>): Future<T> {
        val key = keyOf(type, id)
        return inOrder(key) {
            operation(find(key) ?: throw ComponentException(ComponentException.Error.NotFound, "There is no component $key"))
        }
    }

    /**
     * Adds a component and starts it if it is enabled. If this fails there is no new component. The result is its id.
     * A driver or logger that can't connect yet is no failure.
     */
    fun createComponent(type: Component.ComponentType, config: JsonObject): Future<String> {
        val copy = config.copy()
        val record = try {
            checkConfig(copy)
            createRecord(type, copy) ?: throw ComponentException(ComponentException.Error.NotSupported, "The type $type can't be created")
        } catch (e: ComponentException) {
            return Future.failedFuture(e)
        }
        val key = keyOf(type, record.id)
        return inOrder(key) {
            if (find(key) != null) throw ComponentException(ComponentException.Error.AlreadyExists, "There is already a component $key")
            if (record.isEnabled()) checkPort(record, null)
            record.confirmedConfig = null
            prepare(record).compose {
                putIfPortIsFree(record, null)
                if (record.isEnabled()) startAndWait(record) else Future.succeededFuture()
            }.map {
                record.confirmedConfig = record.config
                record.id
            }.recover { error ->
                discard(record)
                Future.failedFuture(error)
            }
        }
    }

    /**
     * Replaces the configuration and starts the component again. If this fails, the component goes on with its old one.
     * The id can't be changed. Without Id or Enabled in the new configuration the current ones are kept.
     */
    fun updateComponent(type: Component.ComponentType, id: String, config: JsonObject): Future<Void> = config.copy().let { copy ->
        updateComponent(type, id) { copy }
    }

    /** The new configuration can depend on the current one, which must not be changed. */
    fun updateComponent(
        type: Component.ComponentType, id: String, beforeStop: () -> Future<Void> = { Future.succeededFuture() }, config: (JsonObject) -> JsonObject
    ): Future<Void> {
        return change(type, id) { old ->
            val copy = config(old.config)
            if (!copy.containsKey("Id")) copy.put("Id", id)
            if (!copy.containsKey("Enabled")) copy.put("Enabled", old.isEnabled())
            checkConfig(copy)
            if (copy.getString("Id") != id) throw ComponentException(ComponentException.Error.InvalidConfig, "The Id can't be changed")
            val record = createRecord(type, copy)!!
            if (record.isEnabled()) checkPort(record, old)
            val wasActive = old.isActive
            record.confirmedConfig = old.config
            prepare(record).compose { beforeStop() }.compose { stopAndWait(old) }.recover { error ->
                // After an error the component is stopped nevertheless. The start shows if something is still in use.
                val isStopped = synchronized(old) { old.deploymentId == null && !old.isDeploymentPending && !old.isActive }
                if (isStopped && (error as? ComponentException)?.error == ComponentException.Error.StopFailed) return@recover Future.succeededFuture()
                if (wasActive) requestStart(old) // does nothing if it was not stopped
                Future.failedFuture(error)
            }.compose {
                try {
                    putIfPortIsFree(record, old)
                    if (record.isEnabled()) startAndWait(record) else Future.succeededFuture()
                } catch (e: ComponentException) {
                    Future.failedFuture(e)
                }.onSuccess { record.confirmedConfig = record.config }.recover { error -> restore(old, wasActive, record, error) }
            }
        }
    }

    private fun restore(old: ComponentRecord, wasActive: Boolean, failed: ComponentRecord, error: Throwable): Future<Void> {
        removed.add(failed)
        return stopAndWait(failed) { removed.removeIf { it === failed } }.transform { _ ->
            put(old)
            if (wasActive) startAndWait(old) else Future.succeededFuture()
        }.transform { result ->
            val text = if (result.succeeded()) "The old configuration is used again." else "The old configuration could not be started again: ${result.cause().message}"
            val reason = (error.message ?: "$error").let { if (it.last() in ".?!") it else "$it." }
            Future.failedFuture(ComponentException((error as? ComponentException)?.error ?: ComponentException.Error.StartFailed, "$reason $text"))
        }
    }

    fun deleteComponent(type: Component.ComponentType, id: String): Future<Void> = change(type, id) { record ->
        discard(record)
    }

    /** Enables and starts the component. Does nothing if it is running. */
    fun deployComponent(type: Component.ComponentType, id: String): Future<Void> = change(type, id) { record ->
        if (isStopping) throw stopping()
        val start = synchronized(components) { // others can be enabled at the same time
            if (!isStarted(record)) checkPort(record, record)
            record.config.put("Enabled", true)
            requestStart(record)
        }
        startAndWait(record, start)
    }

    /** Disables and stops the component. */
    fun undeployComponent(type: Component.ComponentType, id: String): Future<Void> = change(type, id) { record ->
        record.config.put("Enabled", false)
        stopAndWait(record)
    }

    private fun stopping() = ComponentException(ComponentException.Error.GatewayStopping, "The gateway is stopping")

    private fun checkConfig(config: JsonObject) {
        fun check(isValid: Boolean, message: String) {
            if (!isValid) throw ComponentException(ComponentException.Error.InvalidConfig, message)
        }
        if (config.containsKey("Id")) config.getValue("Id").let {
            check((it is String || it is Number) && it.toString().isNotBlank(), "Id must be a text that is not empty")
        }
        if (config.containsKey("Enabled")) check(config.getValue("Enabled") is Boolean, "Enabled must be true or false")
        if (config.containsKey("Port")) config.getValue("Port").let {
            check((it is Int || it is Long) && (it as Number).toLong() in 0..65535, "Port must be a number from 0 to 65535")
        }
    }

    private fun isStarted(record: ComponentRecord) = synchronized(record) { record.deploymentId != null || record.isDeploymentPending }

    private fun checkPort(record: ComponentRecord, old: ComponentRecord?) {
        val listener = ComponentEndpoint.listenerOf(record.type, record.config) ?: return
        // One whose start has failed does not use its port
        val user = getPortUser(listener, old) { it.isActive && (isStarted(it) || it.startError == null) } ?: return
        throw ComponentException(ComponentException.Error.InvalidConfig, "Port ${listener.port} is already used by $user")
    }

    /** Checks the port again, because another component can have taken it since the first check. */
    private fun putIfPortIsFree(record: ComponentRecord, old: ComponentRecord?) = synchronized(components) {
        if (record.isEnabled()) checkPort(record, old)
        put(record)
    }

    /** Creates the component, also if it is disabled, because this checks the configuration. */
    private fun prepare(record: ComponentRecord): Future<Void> = createOnWorker(record).map { component ->
        if (isStopping) throw stopping()
        if (record.isEnabled()) record.component = component
        null
    }

    private fun discard(record: ComponentRecord): Future<Void> {
        removed.add(record)
        remove(record)
        return stopAndWait(record) { removed.removeIf { it === record } }.onComplete { ComponentMessages.forget(record) }
    }

    private fun requestStart(record: ComponentRecord): Future<Void> {
        synchronized(record) {
            if (isStopping) return Future.failedFuture(stopping())
            record.isActive = true
        }
        return adjustDeployment(record)
    }

    private fun startAndWait(record: ComponentRecord, start: Future<Void> = requestStart(record)): Future<Void> {
        val isDriver = record.group == Component.ComponentGroup.Driver
        val time = if (isDriver) driverStartTime else startTime
        return start.timeout(time, TimeUnit.MILLISECONDS).recover { error ->
            when {
                error is ComponentException -> Future.failedFuture(error)
                isDriver -> Future.succeededFuture()
                else -> Future.failedFuture(ComponentException(ComponentException.Error.StartFailed, "Has not started within $time ms"))
            }
        }
    }

    private fun stopAndWait(record: ComponentRecord, onStopped: () -> Unit = {}): Future<Void> {
        synchronized(record) { record.isActive = false }
        val stop = adjustDeployment(record).onComplete { onStopped() }
        return stop.timeout(stopTime, TimeUnit.MILLISECONDS).recover { error ->
            Future.failedFuture(error as? ComponentException ?: ComponentException(ComponentException.Error.StopFailed, "Has not stopped within $stopTime ms, it is stopped as soon as possible"))
        }
    }

    // ---- Start and stop ----

    private fun getOwnComponents() = getAllComponents().filter { it.owner === this } + removed

    /** To be used when the process ends. The returned future completes when all components of the group are stopped. */
    fun stopComponents(group: Component.ComponentGroup): Future<Void> {
        isStopping = true
        val stops = getOwnComponents().filter { it.group == group }.map(::stopFinally)
        return Future.join(stops).mapEmpty()
    }

    /** False as long as a component is running, or if it is still starting, connecting or stopping. */
    fun isStopped(): Boolean = getOwnComponents().all {
        synchronized(it) { it.deploymentId == null && !it.isDeploymentPending && it.component?.isConnecting != true }
    }

    private fun stopFinally(record: ComponentRecord): Future<Void> {
        val isStarting = synchronized(record) {
            record.component?.isFinalStop = true
            record.isActive = false
            record.isDeploymentPending && record.deploymentId == null
        }
        val stop = adjustDeployment(record)
        // A driver can wait for its first connection for any time, and it has no values before
        return if (isStarting && record.group != Component.ComponentGroup.Logger) Future.succeededFuture() else stop.otherwiseEmpty()
    }

    /**
     * Starts or stops the component if it is not in the requested state. Vert.x can't stop a component that is still
     * starting, so this is done when the start has ended. A driver that waits for its first connection ends its start then.
     */
    private fun adjustDeployment(record: ComponentRecord): Future<Void> {
        val promise = Promise.promise<Void>()
        val deploymentId = synchronized(record) {
            record.change?.let { change ->
                // At the end of the process this would only take time
                if (!record.isActive && record.deploymentId == null && !isStopping) record.component?.cancelStart()
                return change.transform { _ -> adjustDeployment(record) }
            }
            if (record.isActive == (record.deploymentId != null)) return Future.succeededFuture()
            record.change = promise.future()
            record.deploymentId
        }
        if (deploymentId == null) start(record, promise) else stop(record, deploymentId, promise)
        return promise.future()
    }

    private fun start(record: ComponentRecord, promise: Promise<Void>) {
        val unused = if (record.isUsed) null else record.component
        // A component is only started once, attempts to connect of an earlier start could still be going on
        (if (unused != null) Future.succeededFuture(unused) else createOnWorker(record)).onComplete { created ->
            val component: Component? = created.result()
            val isNeeded = synchronized(record) {
                if (component !== record.component) {
                    record.component?.let { component?.continueFrom(it) }
                    record.component = component
                }
                record.isUsed = true
                record.isActive && !isStopping
            }
            if (component == null) return@onComplete deploymentChanged(record, null, promise, created.cause())
            if (!isNeeded) return@onComplete deploymentChanged(record, null, promise, ComponentException(ComponentException.Error.StartFailed, "Was stopped before it has started"))
            vertx.deployVerticle(component).onComplete { result ->
                var error: Throwable? = null
                if (result.succeeded()) {
                    logger.info("Component ${component.getComponentName()} started successfully")
                } else {
                    val reason = SecretFilter(record.config).remove(ConnectionStatus.textOf(result.cause()))
                    error = ComponentException(ComponentException.Error.StartFailed, "Can't be started: $reason")
                    if (record.isActive) {
                        if (!isStopping) logger.severe("Failed to start component ${component.getComponentName()}: $reason")
                        record.startFailed(reason)
                    }
                }
                deploymentChanged(record, result.result(), promise, error)
            }
        }
    }

    private fun stop(record: ComponentRecord, deploymentId: String, promise: Promise<Void>) {
        record.component?.isFinalStop = true // the next start has a new instance
        vertx.undeploy(deploymentId).onComplete { result ->
            var error: Throwable? = null
            if (result.succeeded()) {
                logger.info("Component ${record.type}/${record.id} stopped successfully")
            } else {
                val reason = SecretFilter(record.config).remove(ConnectionStatus.textOf(result.cause()))
                error = ComponentException(ComponentException.Error.StopFailed, "Error while it was stopped: $reason")
                logger.severe("Failed to stop component ${record.type}/${record.id}: $reason")
            }
            deploymentChanged(record, null, promise, error)
        }
    }

    private fun deploymentChanged(record: ComponentRecord, deploymentId: String?, promise: Promise<Void>, error: Throwable?) {
        synchronized(record) {
            record.deploymentId = deploymentId
            record.change = null
            record.deploymentSince = Instant.now()
        }
        if (error == null) promise.complete() else promise.fail(error)
    }
}
