package at.rocworks.gateway.core.dashboard

import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.ComponentHandler
import at.rocworks.gateway.core.service.ComponentHandler.ComponentRecord
import at.rocworks.gateway.core.service.GatewayVersion
import at.rocworks.gateway.core.service.SecretFilter
import graphql.schema.DataFetcher
import graphql.schema.DataFetchingEnvironment
import graphql.schema.idl.RuntimeWiring
import graphql.schema.idl.TypeRuntimeWiring
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

/** The GraphQL queries about the gateway itself. Without a [sampler] there is no history. */
class DashboardQueries(private val executor: Executor, private val sampler: DashboardSampler?) {
    val schema = """
        | extend type Query {
        |   "The process of the gateway."
        |   Gateway: GatewayInfo
        |   "All drivers, servers and loggers, in this order."
        |   Components: [ComponentInfo]
        |   "Samples of the last minutes (1 to ${DashboardSampler.MAX_MINUTES}), the oldest first. There is one every ${DashboardSampler.INTERVAL_SECONDS} seconds."
        |   ComponentHistory(Minutes: Int = 15, Type: String, Id: ID): [ComponentSamples]
        |   GatewayHistory(Minutes: Int = 15): [GatewaySample]
        |   "Log messages of the components, the newest first. Level is the minimum: SEVERE, WARNING, INFO or FINE. Last is at most ${ComponentMessages.MAX}."
        |   Messages(Type: String, Id: ID, Level: String, Last: Int = 200): [LogMessage]
        | }
        |
        | type GatewayInfo {
        |   Version: String
        |   StartTime: String
        |   Time: String
        |   UptimeSeconds: Float
        |   Java: String
        |   Os: String
        |   Processors: Int
        |   "Busy cores in the last sample interval."
        |   CpuCores: Float
        |   HeapUsed: Float
        |   HeapMax: Float
        |   Threads: Int
        | }
        |
        | enum ComponentGroup {
        |   Driver
        |   Server
        |   Logger
        | }
        |
        | "Drivers and loggers are Connected, Disconnected or Stopped, servers are Running, Failed or Stopped."
        | enum ComponentState {
        |   ${ComponentState.entries.joinToString(" ")}
        | }
        |
        | enum QueueUnit {
        |   Values
        |   Bytes
        | }
        |
        | type ComponentInfo {
        |   Group: ComponentGroup
        |   Type: String
        |   Id: ID
        |   "False if it was stopped or is disabled in the configuration."
        |   Enabled: Boolean
        |   State: ComponentState
        |   "Time of the last change of the state."
        |   Since: String
        |   "Stays after a reconnect."
        |   LastError: String
        |   LastErrorTime: String
        |   "Where it connects to or listens."
        |   Endpoint: String
        |   "Drivers whose topics are in the configuration of a logger or server. Null for drivers, and for servers that offer everything."
        |   Sources: [ComponentRef]
        |   ValuesIn: Float
        |   ValuesOut: Float
        |   ValuesLost: Float
        |   WriteFailures: Float
        |   SubscriptionFailures: Float
        |   SubscribedTopics: Int
        |   QueueSize: Float
        |   QueueCapacity: Float
        |   QueueUnit: QueueUnit
        | }
        |
        | type ComponentRef {
        |   Type: String
        |   Id: ID
        | }
        |
        | type ComponentSamples {
        |   Type: String
        |   Id: ID
        |   Samples: [ComponentSample]
        | }
        |
        | "The rates are values per second. Lost is the number of values since the previous sample."
        | type ComponentSample {
        |   Time: String
        |   Connected: Boolean
        |   InRate: Float
        |   OutRate: Float
        |   Lost: Float
        |   QueueSize: Float
        | }
        |
        | "InRate is the sum of all drivers, OutRate and Lost are the sums of all loggers."
        | type GatewaySample {
        |   Time: String
        |   CpuCores: Float
        |   HeapUsed: Float
        |   InRate: Float
        |   OutRate: Float
        |   Lost: Float
        | }
        |
        | type LogMessage {
        |   Time: String
        |   Level: String
        |   Type: String
        |   Id: ID
        |   Message: String
        | }
        |
        """.trimMargin()

    fun addFetchers(wiring: RuntimeWiring.Builder) {
        wiring.type(
            TypeRuntimeWiring.newTypeWiring("Query")
                .dataFetcher("Gateway", fetcher { getGateway() })
                .dataFetcher("Components", fetcher { getComponents() })
                .dataFetcher("ComponentHistory", fetcher(::getComponentHistory))
                .dataFetcher("GatewayHistory", fetcher(::getGatewayHistory))
                .dataFetcher("Messages", fetcher(::getMessages))
        )
    }

    /** The queries can wait for the lock of a queue and the results can be large, so they don't run on the event loop. */
    private fun <T> fetcher(query: (DataFetchingEnvironment) -> T) =
        DataFetcher<CompletableFuture<T>> { env -> CompletableFuture.supplyAsync({ query(env) }, executor) }

    private fun records() = ComponentState.sort(ComponentHandler.getAllComponents())

    private fun records(env: DataFetchingEnvironment): List<ComponentRecord> {
        val type = env.getArgument<String>("Type")
        val id = env.getArgument<String>("Id")
        return records().filter { (type == null || it.type.name == type) && (id == null || it.id == id) }
    }

    private class Secrets(val records: List<ComponentRecord>, val filter: SecretFilter)
    @Volatile private var secrets: Secrets? = null

    /** A message can contain the secrets of another component, so this filter knows the ones of all. */
    private fun secretFilter(): SecretFilter {
        val records = ComponentHandler.getAllComponents()
        val known = secrets
        if (known != null && known.records.size == records.size && records.indices.all { known.records[it] === records[it] }) return known.filter
        return SecretFilter(JsonObject().put("Components", JsonArray(records.map { it.config }))).also { secrets = Secrets(records, it) }
    }

    private fun getGateway(): Map<String, Any?> = mapOf(
        "Version" to GatewayVersion.version,
        "StartTime" to GatewayRuntime.startTime()?.toString(),
        "Time" to Instant.now().toString(),
        "UptimeSeconds" to GatewayRuntime.uptimeSeconds(),
        "Java" to GatewayRuntime.java(),
        "Os" to GatewayRuntime.os(),
        "Processors" to Runtime.getRuntime().availableProcessors(),
        "CpuCores" to sampler?.getCpuCores(),
        "HeapUsed" to GatewayRuntime.heapUsed(),
        "HeapMax" to GatewayRuntime.heapMax(),
        "Threads" to GatewayRuntime.threads()
    )

    private fun getComponents(): List<Map<String, Any?>> = secretFilter().let { secrets -> records().map { getComponent(it, secrets) } }

    private fun getComponent(record: ComponentRecord, secrets: SecretFilter): Map<String, Any?> {
        val status = ComponentState.of(record)
        val metrics = record.component?.metrics
        val queue = metrics?.queue
        return mapOf(
            "Group" to record.group.name,
            "Type" to record.type.name,
            "Id" to record.id,
            "Enabled" to record.isActive,
            "State" to status.state.name,
            "Since" to status.since.toString(),
            "LastError" to status.lastError?.let(secrets::hide),
            "LastErrorTime" to status.lastErrorTime?.toString(),
            "Endpoint" to ComponentEndpoint.of(record.type, record.config)?.let(secrets::hide),
            "Sources" to record.sources?.map { mapOf("Type" to it.type.name, "Id" to it.id) },
            "ValuesIn" to metrics?.valuesIn?.get(),
            "ValuesOut" to metrics?.valuesOut?.get(),
            "ValuesLost" to if (record.group == Component.ComponentGroup.Logger) metrics?.valuesLost?.get() else null,
            "WriteFailures" to metrics?.writeFailures?.get(),
            "SubscriptionFailures" to metrics?.subscriptionFailures?.get(),
            "SubscribedTopics" to metrics?.subscribedTopics?.invoke(),
            "QueueSize" to queue?.getSize(),
            "QueueCapacity" to queue?.getCapacity(),
            "QueueUnit" to queue?.let { if (it.isSizeInBytes) "Bytes" else "Values" }
        )
    }

    private fun minutes(env: DataFetchingEnvironment) = env.getArgument<Int>("Minutes") ?: 15

    private fun getComponentHistory(env: DataFetchingEnvironment): List<Map<String, Any?>> = records(env).map { record ->
        mapOf(
            "Type" to record.type.name,
            "Id" to record.id,
            "Samples" to sampler?.getSamples(record, minutes(env)).orEmpty().map {
                mapOf(
                    "Time" to it.time.toString(), "Connected" to it.connected,
                    "InRate" to it.inRate, "OutRate" to it.outRate, "Lost" to it.lost, "QueueSize" to it.queueSize
                )
            }
        )
    }

    private fun getGatewayHistory(env: DataFetchingEnvironment): List<Map<String, Any?>> =
        sampler?.getGatewaySamples(minutes(env)).orEmpty().map {
            mapOf(
                "Time" to it.time.toString(), "CpuCores" to it.cpuCores, "HeapUsed" to it.heapUsed,
                "InRate" to it.inRate, "OutRate" to it.outRate, "Lost" to it.lost
            )
        }

    private fun getMessages(env: DataFetchingEnvironment): List<Map<String, Any?>> =
        ComponentMessages.get(records(env), env.getArgument("Level"), env.getArgument<Int>("Last") ?: 200, secretFilter()).map {
            mapOf("Time" to it.time.toString(), "Level" to it.level, "Type" to it.type, "Id" to it.id, "Message" to it.message)
        }
}
