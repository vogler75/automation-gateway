package at.rocworks.gateway.core.graphql

import at.rocworks.gateway.core.auth.AuthController
import at.rocworks.gateway.core.auth.AuthService
import at.rocworks.gateway.core.auth.JWTAuthHandler
import at.rocworks.gateway.core.config.ConfigLogin
import at.rocworks.gateway.core.dashboard.Dashboard
import at.rocworks.gateway.core.dashboard.DashboardConfigRoutes
import at.rocworks.gateway.core.data.*
import at.rocworks.gateway.core.service.Common
import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.ComponentHandler
import at.rocworks.gateway.core.service.ComponentLogger
import at.rocworks.gateway.core.service.ConnectionStatus
import at.rocworks.gateway.core.service.PrometheusMetrics
import at.rocworks.gateway.core.service.ServiceHandler
import at.rocworks.gateway.core.service.SubscriptionKeeper

import graphql.GraphQL
import graphql.GraphQLError
import graphql.GraphqlErrorBuilder
import graphql.execution.DataFetcherResult
import graphql.schema.DataFetcher
import graphql.schema.DataFetchingEnvironment
import graphql.schema.idl.*

import io.reactivex.rxjava3.core.*
import io.vertx.core.*

import io.vertx.core.eventbus.DeliveryOptions
import io.vertx.core.eventbus.ReplyException
import io.vertx.core.eventbus.ReplyFailure
import io.vertx.core.http.HttpServer
import io.vertx.core.http.HttpServerOptions
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject

import io.vertx.ext.web.Router
import io.vertx.ext.web.handler.BodyHandler
import io.vertx.ext.web.handler.graphql.GraphQLHandler

import java.io.File
import java.time.DateTimeException
import java.time.Instant
import java.util.*
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.collections.HashMap

import java.time.format.DateTimeFormatter
import java.util.logging.Logger
import io.vertx.ext.web.handler.graphql.GraphiQLHandler
import io.vertx.ext.web.handler.graphql.GraphiQLHandlerOptions
import io.vertx.ext.web.handler.graphql.ws.GraphQLWSHandler
import io.vertx.servicediscovery.Status
import kotlin.concurrent.thread

class GraphQLServer(config: JsonObject) : Component(config) {
    private val defaultType = Topic.SystemType.Opc.name

    private val id = config.getString("Id", "")
    private val logger = ComponentLogger.getLogger(this::class.java.simpleName, id)
    private val eventBus = EventBus(logger)

    private val schemas: JsonObject = JsonObject()
    private val defaultFieldName: String = "DisplayName"
    private val writeSchemaFiles: Boolean = config.getBoolean("WriteSchemaToFile", false)
    private val lastValueEnabled: Boolean = config.getBoolean("LastValueEnabled", true)
    private val authEnabled: Boolean = config.getBoolean("AuthEnabled", true)
    private val dashboardConfiguration: Boolean = config.getBoolean("DashboardConfiguration", false)
    internal var adminPassword: String? = System.getenv("ADMIN_PASSWORD")
    private val timeFormatterISO = DateTimeFormatter.ISO_DATE_TIME

    private lateinit var dashboard: Dashboard
    @Volatile private var httpServer: HttpServer? = null
    @Volatile private var stopped = false
    private val schemaObservers = CopyOnWriteArrayList<ServiceHandler>()

    override fun getComponentGroup(): ComponentGroup {
        return ComponentGroup.Server
    }

    override fun getComponentId(): String {
        return id
    }

    override fun getComponentConfig(): JsonObject {
        return this.config
    }

    override fun start(startPromise: Promise<Void>) {
        super.start()
        val dashboard = Dashboard(config, logger, isConfigurationSafe()).also { dashboard = it }
        startPromise.future().onSuccess { dashboard.start() }.onFailure { dashboard.stop() }
        fun build(schema: String, wiring: RuntimeWiring.Builder): GraphQL {
            val typeDefinitionRegistry = SchemaParser().parse(schema)
            val graphQLSchema = SchemaGenerator().makeExecutableSchema(typeDefinitionRegistry, wiring.build())
            return GraphQL.newGraphQL(graphQLSchema).build()
        }
        val schemas = config.getJsonArray("Schemas", JsonArray()) ?: JsonArray()
        val router = Router.router(vertx)
        // The drivers of the schemas can be unreachable for a long time, the other routes must not wait for them
        val waiting = if (schemas.isEmpty) null else try {
            addPublicRoutes(router)
            router.route("/graphql").handler { ctx ->
                ctx.response().setStatusCode(503).putHeader("Content-Type", "application/json")
                    .end("""{"error":"The GraphQL schema is not ready yet"}""")
            }.also { listen(router).onComplete(startPromise) }
        } catch (e: Exception) {
            return startPromise.fail(e)
        }
        thread {
            if (waiting == null) {
                logger.fine { "Default schema..." }
                try {
                    val graphql = getGenericSchema().let { (schema, wiring) -> build(schema, wiring) }
                    addPublicRoutes(router)
                    addGraphQLRoutes(router, graphql)
                    listen(router).onComplete(startPromise)
                } catch (e: Exception) {
                    startPromise.fail(e)
                } catch (e: LinkageError) {
                    startPromise.fail(e)
                }
            } else {
                logger.fine { "Build schema..." }
                val (generic, wiring) = getGenericSchema(withSystems = true)

                val results = schemas.filterIsInstance<JsonObject>().map { systemConfig ->
                    val promise = Promise.promise<String>()
                    val system = systemConfig.getString("System")
                    val fieldName = systemConfig.getString("FieldName", defaultFieldName) // DisplayName or BrowseName
                    val nodeIds =
                        systemConfig.getJsonArray("RootNodes", JsonArray(listOf("i=85"))).filterIsInstance<String>()
                    fetchSchema(system, nodeIds).onComplete {
                        logger.info("Build GraphQL [${system}] ...")
                        val result = getSystemSchema(system, fieldName, wiring)
                        logger.info("Build GraphQL [${system}] [${result.length}]...complete")
                        promise.complete(result)
                    }
                    promise.future()
                }

                val systems = schemas.filterIsInstance<JsonObject>().map { it.getString("System") }
                val systemTypes = "type Systems {\n" + systems.joinToString(separator = "\n") { "  $it: $it" } + "\n}\n"

                val dataFetcher = getSchemaNode("", "", "", "", "", "")
                wiring.type(
                    TypeRuntimeWiring.newTypeWiring("Query")
                        .dataFetcher("Systems", dataFetcher)
                )

                Future.all(results).onComplete {
                    if (stopped) return@onComplete
                    val schema = generic + systemTypes + (results.joinToString(separator = "\n") { it.result() })

                    if (writeSchemaFiles)
                        File("graphql.gql").writeText(schema)

                    try {
                        addGraphQLRoutes(router, build(schema, wiring))
                        waiting.remove()
                        logger.info("GraphQL schema is ready")
                    } catch (e: Exception) {
                        logger.severe("The GraphQL schema can't be built, no queries are possible: $e")
                    } catch (e: LinkageError) {
                        logger.severe("The GraphQL schema can't be built, no queries are possible: $e")
                    }
                }
            }
        }
    }

    override fun stop(stopPromise: Promise<Void>) {
        super.stop()
        stopped = true
        schemaObservers.forEach { it.close() }
        dashboard.stop()
        // It was not started by the thread of this component, so Vert.x does not close it
        val closed = httpServer?.close() ?: Future.succeededFuture()
        closed.onComplete { stopPromise.complete() }
    }

    private fun fetchSchema(system: String, nodeIds: List<String>): Future<Boolean> {
        val promise = Promise.promise<Boolean>()
        val serviceHandler = ServiceHandler(vertx, logger).also(schemaObservers::add)
        if (stopped) serviceHandler.close()
        val type = Topic.SystemType.Opc.name
        logger.info("Wait for service [${system}]...")
        var done = false
        serviceHandler.observeService(type, system) { record ->
            if (record.status == Status.UP && !done && !stopped) {
                logger.info("Request schema [${system}] [${nodeIds.joinToString(",")}] ...")
                vertx.eventBus().request<JsonArray>(
                    "${type}/${system}/Schema",
                    JsonObject().put("NodeIds", nodeIds),
                    DeliveryOptions().setSendTimeout(60000L*10)) // TODO: configurable?
                .onComplete {
                    done = true
                    logger.info("Schema response [${system}] [${it.succeeded()}] [${it.cause()?.message ?: ""}]")
                    val result = it.result()?.body() ?: JsonArray()
                    schemas.put(system, result)
                    promise.complete(it.succeeded())
                }
            }
        }
        return promise.future()
    }

    private fun getSystemSchema(system: String, fieldName: String, wiring: RuntimeWiring.Builder): String {
        val typePaths = mutableSetOf<String>()
        val typeDefinitions = mutableListOf<String>()

        class Recursion { // needed, otherwise inline functions cannot be called from each other
            fun addNode(node: JsonObject, path: String, wiring: TypeRuntimeWiring.Builder): String? {
                val browseName = node.getString("BrowseName")
                val browsePath = node.getString("BrowsePath")
                val displayName = node.getString("DisplayName")
                val nodeId = node.getString("NodeId")
                val nodeClass = node.getString("NodeClass")
                val nodes = node.getJsonArray("Nodes", JsonArray())

                val graphqlName0 = node.getString(fieldName, browseName)
                val graphqlName1 = "[^A-Za-z0-9]".toRegex().replace(graphqlName0, "_")
                val graphqlName2 = if (Character.isDigit(graphqlName1[0])) "_$graphqlName1" else graphqlName1
                val graphqlName = "^__".toRegex().replace(graphqlName2, "_") // __ is reserved GraphQL internal

                // TODO: what happens when the names are not unique anymore (because of substitutions...)
                val dataFetcher = getSchemaNode(system, nodeId, nodeClass, browseName, browsePath, displayName)
                wiring.dataFetcher(graphqlName, dataFetcher)

                return when (nodeClass) {
                    "Variable" -> {
                        "$graphqlName : Node"
                    }
                    "Object" -> {
                        val newTypeName = "${path}_${graphqlName}"
                        if (addNodes(nodes, newTypeName))
                           "$graphqlName : $newTypeName"
                        else {
                            logger.finest { "Cannot add nodes of $newTypeName" }
                            null
                        }
                    }
                    else -> {
                        logger.severe("Unhandled node class $nodeClass")
                        null
                    }
                }
            }

            fun addNodes(nodes: JsonArray, path: String): Boolean {
                if (typePaths.contains(path)) {
                    logger.warning("Type path [${path}] already used, dismiss the second node.")
                    return false
                } else {
                    typePaths.add(path)
                    val items = mutableListOf<String>()

                    val validNodes = nodes.filterIsInstance<JsonObject>()
                    if (validNodes.isEmpty()) return false

                    val newTypeWiring = TypeRuntimeWiring.newTypeWiring(path)
                    val addedNodes = validNodes.mapNotNull { node -> addNode(node, path, newTypeWiring) }
                    if (addedNodes.isEmpty()) return false

                    addedNodes.forEach { items.add(it) }
                    wiring.type(newTypeWiring)
                    typeDefinitions.add("type $path { \n ${items.joinToString(separator = "\n ")} \n}")
                    return true
                }
            }
        }

        try {
            val dataFetcher = getSchemaNode(system, "", "", "", "", "")
            wiring.type(
                TypeRuntimeWiring.newTypeWiring("Systems")
                    .dataFetcher(system, dataFetcher))

            schemas
                .getJsonArray(system, JsonArray())
                .filterIsInstance<JsonObject>()
                .mapNotNull { it.getJsonArray("Nodes", JsonArray()).toList() }
                .flatten()
                .let {
                    Recursion().addNodes(JsonArray(it), system)
                }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        val schema = typeDefinitions.joinToString(separator = "\n")
        if (writeSchemaFiles)
            File("graphql-${system}.gql".lowercase()).writeText(schema)

        return schema
    }

    private fun getGenericSchema(withSystems: Boolean = false): Pair<String, RuntimeWiring.Builder> {
        // enum Type must match the Globals.BUS_ROOT_URI_*
        val schema = """
            | enum Type { 
            |   Opc
            |   Plc
            |   Mqtt
            | }  
            | 
            | type Query {
            |   ServerInfo(System: String): ServerInfo
            |   
            |   NodeValue(Type: Type, System: String, NodeId: ID!): Value 
            |   NodeValues(Type: Type, System: String, NodeIds: [ID!]): [Value]
            |   BrowseNode(Type: Type, System: String, NodeId: ID, Filter: String): [Node]
            |   FindNodes(Type: Type, System: String, NodeId: ID, Filter: String): [Node]
            |   
            |   QueryHistory(Log: ID, System: String, NodeId: ID!, From: String, To: String, LastSeconds: Int): [Value]
            |   "Values from the history of the OPC UA server itself. An error tells if values at the end of the time range are missing."
            |   NodeHistory(Type: Type, System: String, NodeId: ID!, From: String, To: String, LastSeconds: Int, MaxValues: Int): [Value]
            |   ExecuteLogSQL(Log: ID, SQL: String): [[String]]
            |   
            |   "Connection state of the drivers and loggers. The type is for example OpcUaDriver."
            |   Connections(Type: String, Id: ID): [ComponentConnection]
            |   
            |   ${if (withSystems) "Systems: Systems" else ""}
            | }
            | 
            | type Mutation {
            |   NodeValue(Type: Type, System: String, NodeId: ID!, Value: String!): Boolean
            |   NodeValues(Type: Type, System: String, NodeIds: [ID!]!, Values: [String!]!): [Boolean]
            |
            |   "The ids are in the fields ConditionId and EventId of an event."
            |   AcknowledgeCondition(System: String, ConditionId: ID!, EventId: String!, Comment: String): Boolean
            |   ConfirmCondition(System: String, ConditionId: ID!, EventId: String!, Comment: String): Boolean
            |   "The subscriptions of events get the current state of all conditions again."
            |   RefreshConditions(System: String): Boolean
            | }
            | 
            | type Subscription {
            |   NodeValue(Type: Type, System: String, NodeId: ID!): Value
            |   NodeValues(Type: Type, System: String, NodeIds: [ID!]!): Value
            |   "The events of OPC UA nodes, for example of the server i=2253. The value is a JSON object."
            |   NodeEvents(System: String, NodeIds: [ID!]!): Value
            | }
            | 
            | type Value {
            |   System: String
            |   NodeId: ID
            |   Value: String
            |   DataType: String
            |   StatusCode: String
            |   SourceTime: String
            |   ServerTime: String
            |   History(Log: ID, From: String, To: String, LastSeconds: Int): [Value]   
            | }
            | 
            | type Node {
            |   System: String
            |   NodeId: ID
            |   BrowseName: String
            |   BrowsePath(Full: Boolean): String
            |   DisplayName: String
            |   NodeClass: String
            |   Value: Value
            |   Nodes(Filter: String): [Node]
            |   History(Log: ID, From: String, To: String, LastSeconds: Int): [Value]
            |   SetValue(Value: String): Boolean
            | }
            | 
            | type ServerInfo {
            |   Server: [String]
            |   Namespace: [String]
            |   BuildInfo: String
            |   StartTime: String
            |   CurrentTime: String
            |   ServerStatus: String
            | }
            | 
            | enum ConnectionState {
            |   Connected
            |   Disconnected
            |   Stopped
            | }
            | 
            | type ComponentConnection {
            |   Type: String
            |   Id: ID
            |   State: ConnectionState
            |   "Time of the last change of the state."
            |   Since: String
            |   "Stays after a reconnect."
            |   LastError: String
            |   LastErrorTime: String
            | }
            |
            |
            """.trimMargin()

        val runtimeWiring = RuntimeWiring.newRuntimeWiring()
            .type(
                TypeRuntimeWiring.newTypeWiring("Query")
                    .dataFetcher("ServerInfo", getServerInfo())
                    .dataFetcher("NodeValue", getNodeValue())
                    .dataFetcher("NodeValues", getNodeValues())
                    .dataFetcher("BrowseNode", getBrowseNode())
                    .dataFetcher("FindNodes", getFindNodes())
                    .dataFetcher("QueryHistory", getValueHistory())
                    .dataFetcher("NodeHistory", getNodeHistory())
                    .dataFetcher("ExecuteLogSQL", getExecuteLogSQL())
                    .dataFetcher("Connections", getConnections())
            )
            .type(
                TypeRuntimeWiring.newTypeWiring("Mutation")
                    .dataFetcher("NodeValue", setNodeValue())
                    .dataFetcher("NodeValues", setNodeValues())
                    .dataFetcher("AcknowledgeCondition", callCondition("Acknowledge"))
                    .dataFetcher("ConfirmCondition", callCondition("Confirm"))
                    .dataFetcher("RefreshConditions", callCondition("Refresh"))
            )
            .type(
                TypeRuntimeWiring.newTypeWiring("Subscription")
                    .dataFetcher("NodeValue", this::subNodeValue)
                    .dataFetcher("NodeValues", this::subNodeValues)
                    .dataFetcher("NodeEvents", this::subNodeEvents)
            )
            .type(
                TypeRuntimeWiring.newTypeWiring("Node")
                    .dataFetcher("Value", getNodeValue())
                    .dataFetcher("Nodes", getBrowseNode())
                    .dataFetcher("History", getValueHistory())
                    .dataFetcher("SetValue", setNodeValue())
                    .dataFetcher("BrowsePath", getBrowsePath())
            )
            .type(
                TypeRuntimeWiring.newTypeWiring("Value")
                    .dataFetcher("History", getValueHistory())
            )
        dashboard.queries.addFetchers(runtimeWiring)
        return Pair(schema + dashboard.queries.schema, runtimeWiring)
    }

    /** False if the page must not change the configuration. */
    private fun isConfigurationSafe(): Boolean {
        if (!dashboardConfiguration) return false
        try {
            require(config.getBoolean("DashboardEnabled", true)) { "DashboardEnabled is false" }
            require(authEnabled) { "AuthEnabled is false" }
            ConfigLogin.checkPassword(adminPassword)
        } catch (e: IllegalArgumentException) {
            logger.severe("The configuration can't be changed in the dashboard: ${e.message}!")
            return false
        }
        return true
    }

    /** Everything except the queries, their route is only protected here. */
    private fun addPublicRoutes(router: Router) {
        // Initialize authentication
        val jwtSecret = System.getenv("JWT_SECRET")
            ?: config.getString("JWTSecret")
            ?: "CHANGE_THIS_SECRET_IN_PRODUCTION_${UUID.randomUUID()}"

        if (jwtSecret.startsWith("CHANGE_THIS_SECRET")) {
            logger.warning("Using auto-generated JWT secret - configure JWT_SECRET env var for production!")
        }

        // Who can change the configuration must be an administrator of this server, and not only of one with the same secret
        val signingKey = if (dashboard.hasConfiguration) ConfigLogin.signingKey(jwtSecret, "dashboard/${id.length}/$id", adminPassword!!) else jwtSecret
        val authService = AuthService(vertx, signingKey, adminPassword = adminPassword)
        if (dashboard.hasConfiguration) DashboardConfigRoutes(this, authService).addTo(router)

        // Without file uploads, they would be stored before the login is checked
        router.route().handler(BodyHandler.create(false))

        val authController = AuthController(vertx, authService)

        // Mount authentication routes
        authController.mount(router)

        // Health check endpoints (unauthenticated)
        router.get("/healthz").handler { ctx ->
            ctx.response()
                .putHeader("Content-Type", "application/json")
                .end("""{"status":"UP","timestamp":"${Instant.now()}"}""")
        }

        router.get("/ready").handler { ctx ->
            val components = ComponentHandler.getNotReadyComponents()
            val result = JsonObject()
                .put("status", if (components.isEmpty()) "READY" else "NOT_READY")
                .put("timestamp", Instant.now().toString())
            if (components.isNotEmpty()) result.put("components", JsonArray(components.map {
                JsonObject().put("type", it.type.name).put("id", it.id).put("state", ConnectionStatus.State.Disconnected.name)
            }))
            ctx.response()
                .setStatusCode(if (components.isEmpty()) 200 else 503)
                .putHeader("Content-Type", "application/json")
                .end(result.encode())
        }

        if (config.getBoolean("MetricsEnabled", true)) {
            router.get("/metrics").handler { ctx ->
                vertx.executeBlocking(Callable { PrometheusMetrics.format(ComponentHandler.getAllComponents()) }, false).onSuccess {
                    ctx.response().putHeader("Content-Type", PrometheusMetrics.CONTENT_TYPE).end(it)
                }.onFailure(ctx::fail)
            }
        }

        dashboard.addRoutes(router)

        // GraphQL endpoints with authentication
        if (authEnabled) {
            val authHandler = JWTAuthHandler(authService)
            router.route("/graphql").handler(authHandler)
            logger.info("GraphQL authentication enabled")
        } else {
            logger.warning("GraphQL authentication DISABLED - use only for development/testing!")
        }
    }

    private fun addGraphQLRoutes(router: Router, graphql: GraphQL) {
        router.route("/graphql").handler(GraphQLWSHandler.create(graphql))
        router.route("/graphql").handler(GraphQLHandler.create(graphql))
    }

    private fun listen(router: Router): Future<Void> {
        val httpServerOptions = HttpServerOptions()
            .setWebSocketSubProtocols(listOf("graphql-transport-ws"))
            .setCompressionSupported(true) // the history of the dashboard can have some megabytes
        val httpServer = vertx.createHttpServer(httpServerOptions)
        val httpPort = config.getInteger("Port", 4000)
        val host = config.getString("Host", "0.0.0.0")
        return httpServer.requestHandler(router).listen(httpPort, host).map { server ->
            this.httpServer = server
            logger.info("GraphQL server started on port ${server.actualPort()} (auth: $authEnabled)")
            null
        }
    }

    private fun getServerInfo(): DataFetcher<CompletableFuture<DataFetcherResult<Map<String, Any?>>>> {
        return DataFetcher<CompletableFuture<DataFetcherResult<Map<String, Any?>>>> { env ->
            val (type, system) = getEnvTypeAndSystem(env)
            requestResult(env, type, system, "ServerInfo", JsonObject()) { reply ->
                reply.getJsonObject("Result")?.let { result ->
                    mapOf(
                        "Server" to result.getJsonArray("Server")?.toList(),
                        "Namespace" to result.getJsonArray("Namespace")?.toList(),
                        "BuildInfo" to result.getString("BuildInfo"),
                        "StartTime" to result.getString("StartTime"),
                        "CurrentTime" to result.getString("CurrentTime"),
                        "ServerStatus" to result.getString("ServerStatus")
                    )
                }
            }
        }
    }

    private fun getConnections(): DataFetcher<List<Map<String, Any?>>> = DataFetcher { env ->
        val type = env.getArgument<String>("Type")
        val id = env.getArgument<String>("Id")
        ComponentHandler.getAllComponents()
            .filter { (type == null || it.type.name == type) && (id == null || it.id == id) }
            .mapNotNull { component ->
                component.getConnection()?.let {
                    mapOf(
                        "Type" to component.type.name,
                        "Id" to component.id,
                        "State" to it.state.name,
                        "Since" to it.since.toString(),
                        "LastError" to it.lastError,
                        "LastErrorTime" to it.lastErrorTime?.toString()
                    )
                }
            }
    }

    private fun getEnvArgument(env: DataFetchingEnvironment, name: String): String? {
        val ctx: Map<String, Any>? = env.getSource()
        return env.getArgument<String>(name) ?: ctx?.get(name) as? String
    }

    private fun getEnvTypeAndSystem(env: DataFetchingEnvironment): Pair<String, String> {
        val ctx: Map<String, Any>? = env.getSource()
        val type: String = env.getArgument("Type")
            ?: ctx?.get("Type") as String?
            ?: defaultType

        val system: String = env.getArgument("System")
            ?: ctx?.get("System") as String?
            ?: ""

        return Pair(type, system)
    }

    private fun getNodeValue(): DataFetcher<CompletableFuture<DataFetcherResult<Map<String, Any?>>>> {
        return DataFetcher<CompletableFuture<DataFetcherResult<Map<String, Any?>>>> { env ->
            val (type, system) = getEnvTypeAndSystem(env)
            val nodeId: String = getEnvArgument(env,"NodeId") ?: ""
            requestResult(env, type, system, "Read", JsonObject().put("NodeId", nodeId)) { reply ->
                reply.getJsonObject("Result")?.let { valueToGraphQL(type, system, nodeId, TopicValue.decodeFromJson(it)) }
            }
        }
    }

    private fun getNodeValues(): DataFetcher<CompletableFuture<DataFetcherResult<List<Map<String, Any?>?>>>> {
        return DataFetcher<CompletableFuture<DataFetcherResult<List<Map<String, Any?>?>>>> { env ->
            val (type, system) = getEnvTypeAndSystem(env)
            val nodeIds = env.getArgument<List<String>>("NodeIds").orEmpty()
            requestResult(env, type, system, "Read", JsonObject().put("NodeId", JsonArray(nodeIds))) { reply ->
                reply.getJsonArray("Result")?.let { list ->
                    nodeIds.mapIndexed { index, nodeId ->
                        val value = if (index < list.size()) list.getJsonObject(index) else null
                        value?.let { valueToGraphQL(type, system, nodeId, TopicValue.decodeFromJson(it)) }
                    }
                }
            }
        }
    }

    private fun setNodeValue(): DataFetcher<CompletableFuture<DataFetcherResult<Boolean>>> {
        return DataFetcher<CompletableFuture<DataFetcherResult<Boolean>>> { env ->
            val (type, system) = getEnvTypeAndSystem(env)
            val nodeId: String = getEnvArgument(env, "NodeId") ?: ""
            val value: String = getEnvArgument(env, "Value") ?: ""

            val request = JsonObject()
            request.put("NodeId", nodeId)
            request.put("Value", value)

            logger.finest { "setNodeValue $type $system $nodeId $value" }
            requestChange(env, type, system, "Write", request)
        }
    }

    private fun callCondition(operation: String): DataFetcher<CompletableFuture<DataFetcherResult<Boolean>>> {
        return DataFetcher<CompletableFuture<DataFetcherResult<Boolean>>> { env ->
            val (type, system) = getEnvTypeAndSystem(env)
            val request = JsonObject().put("Operation", operation)
            listOf("ConditionId", "EventId", "Comment").forEach { request.put(it, env.getArgument<String>(it)) }
            requestChange(env, type, system, "Condition", request)
        }
    }

    private fun requestChange(env: DataFetchingEnvironment, type: String, system: String, operation: String, request: JsonObject): CompletableFuture<DataFetcherResult<Boolean>> =
        requestDriver(type, system, operation, request) { reply, error ->
            val result = DataFetcherResult.newResult<Boolean>().data(reply?.getValue("Ok") == true)
            (error ?: reply?.getValue("Error"))?.let { result.error(requestError(env, it)) }
            result.build()
        }

    private fun setNodeValues(): DataFetcher<CompletableFuture<DataFetcherResult<List<Boolean>>>> {
        return DataFetcher<CompletableFuture<DataFetcherResult<List<Boolean>>>> { env ->
            val (type, system) = getEnvTypeAndSystem(env)
            val nodeIds = env.getArgument<List<String>>("NodeIds").orEmpty()
            val values = env.getArgument<List<String>>("Values").orEmpty()

            val request = JsonObject()
            request.put("NodeId", nodeIds)
            request.put("Value", values)

            requestDriver(type, system, "Write", request) { reply, error ->
                val ok = reply?.getValue("Ok") as? JsonArray ?: JsonArray() // not a list if the driver refuses the whole request
                val result = DataFetcherResult.newResult<List<Boolean>>()
                    .data(nodeIds.indices.map { it < ok.size() && ok.getValue(it) == true })
                result.errors(requestErrors(env, error ?: reply?.getValue("Error"))).build()
            }
        }
    }

    /** Calls [toResult] with the reply of the driver, or with the reason if there is none. */
    private fun <T> requestDriver(type: String, system: String, operation: String, request: JsonObject, toResult: (JsonObject?, String?) -> T): CompletableFuture<T> {
        return vertx.eventBus().request<JsonObject>("$type/$system/$operation", request).transform { response ->
            logger.finest { "$operation response [${response.succeeded()}] [${response.result()?.body()}]" }
            val error = response.cause()?.let {
                if ((it as? ReplyException)?.failureType() == ReplyFailure.NO_HANDLERS) "The driver [$type/$system] does not exist or was not connected yet"
                else it.message ?: it.toString()
            }
            if (error != null) logger.warning("$operation request to [$type/$system] failed: $error")
            Future.succeededFuture(toResult(response.result()?.body(), error))
        }.toCompletionStage().toCompletableFuture()
    }

    /** The result is null if the request failed. The reasons are added to the errors of the query, also if only a part failed. */
    private fun <T> requestResult(env: DataFetchingEnvironment, type: String, system: String, operation: String, request: JsonObject, toData: (JsonObject) -> T?): CompletableFuture<DataFetcherResult<T>> {
        return requestDriver(type, system, operation, request) { reply, error ->
            var data: T? = null
            var errors = error ?: reply?.getValue("Error")
            try {
                data = reply?.let(toData)
                if (data == null && errors == null) errors = "No result"
            } catch (e: Exception) {
                logger.warning("$operation response of [$type/$system] is not valid: $e")
                errors = errors ?: "Invalid response: ${e.message ?: e}"
            }
            DataFetcherResult.newResult<T>().data(data).errors(requestErrors(env, errors)).build()
        }
    }

    /** A list contains the error of each node, or null. */
    private fun requestErrors(env: DataFetchingEnvironment, errors: Any?): List<GraphQLError> = when (errors) {
        null -> emptyList()
        is JsonArray -> errors.mapIndexedNotNull { index, it -> it?.let { requestError(env, it, index) } }
        else -> listOf(requestError(env, errors))
    }

    private fun requestError(env: DataFetchingEnvironment, message: Any, index: Int? = null): GraphQLError {
        val path = env.executionStepInfo.path
        return GraphqlErrorBuilder.newError(env).message("%s", message).path(if (index == null) path else path.segment(index)).build()
    }

    private fun getBrowseNode(): DataFetcher<CompletableFuture<DataFetcherResult<List<Map<String, Any?>>>>> {
        return DataFetcher<CompletableFuture<DataFetcherResult<List<Map<String, Any?>>>>> { env ->
            val (type, system) = getEnvTypeAndSystem(env)
            val nodeId = getEnvArgument(env, "NodeId") ?: "i=85"
            val filter = getEnvArgument(env,"Filter")?.toRegex()
            requestResult(env, type, system, "Browse", JsonObject().put("NodeId", nodeId)) { reply ->
                reply.getJsonArray("Result")?.filterIsInstance<JsonObject>()
                    ?.filter { filter == null || filter.matches(it.getString("BrowseName") ?: "") }
                    ?.map { nodeToGraphQL(system, it) }
            }
        }
    }

    private fun nodeToGraphQL(system: String, input: JsonObject): Map<String, Any?> =
        listOf("NodeId", "BrowseName", "BrowsePath", "DisplayName", "NodeClass").associateWith { input.getString(it) } + ("System" to system)

    private fun getBrowsePath(): DataFetcher<CompletableFuture<DataFetcherResult<String>>> {
        return DataFetcher<CompletableFuture<DataFetcherResult<String>>> { env ->
            val (type, system) = getEnvTypeAndSystem(env)
            val nodeId = getEnvArgument(env, "NodeId")
            val browseName = getEnvArgument(env, "BrowseName")
            val browsePath = getEnvArgument(env, "BrowsePath")
            val optionFull = env.getArgumentOrDefault("Full", false)

            fun flatten(list: JsonArray): String? {
                return when (val first = list.firstOrNull()) {
                    is JsonObject -> {
                        val left = first.getJsonArray("Nodes")?.let { flatten(it) }
                        return (if (left != null) "$left/" else "") + first.getString("BrowseName")
                    }
                    else -> null
                }
            }

            if (nodeId == null || !optionFull) {
                val path = if (nodeId == null) "" else browsePath
                CompletableFuture.completedFuture(DataFetcherResult.newResult<String>().data(path).build())
            } else {
                requestResult(env, type, system, "Browse", JsonObject().put("NodeId", nodeId).put("Reverse", true)) { reply ->
                    reply.getJsonArray("Result")?.let { flatten(it) + "/" + browseName }
                }
            }
        }
    }

    private fun getFindNodes(): DataFetcher<CompletableFuture<DataFetcherResult<List<Map<String, Any?>>>>> {
        return DataFetcher<CompletableFuture<DataFetcherResult<List<Map<String, Any?>>>>> { env ->
            val (type, system) = getEnvTypeAndSystem(env)
            val startNodeId: String = getEnvArgument(env,"NodeId") ?: "i=85"
            val filter = getEnvArgument(env,"Filter")?.toRegex()

            val overallResult = Collections.synchronizedList(ArrayList<Map<String, Any?>>())
            val errors = Collections.synchronizedSet(LinkedHashSet<String>())

            /** False if the node could not be browsed. */
            fun find(nodeId: String): CompletableFuture<Boolean> =
                requestDriver(type, system, "Browse", JsonObject().put("NodeId", nodeId)) { reply, error ->
                    val result = reply?.getJsonArray("Result")?.filterIsInstance<JsonObject>()
                    if (result == null) errors.add(error ?: reply?.getString("Error") ?: "No result")
                    result
                }.thenCompose { result ->
                    result.orEmpty()
                        .filter { filter == null || filter.matches(it.getString("BrowseName") ?: "") }
                        .forEach { overallResult.add(nodeToGraphQL(system, it)) }
                    val next = result.orEmpty()
                        .filter { it.getString("NodeClass") == "Object" }
                        .map { find(it.getString("NodeId")) }
                    CompletableFuture.allOf(*next.toTypedArray()).thenApply { result != null }
                }

            find(startNodeId).thenApply { found ->
                DataFetcherResult.newResult<List<Map<String, Any?>>>()
                    .data(if (found) overallResult else null)
                    .errors(errors.map { requestError(env, it) })
                    .build()
            }
        }
    }

    private fun subNodeValue(env: DataFetchingEnvironment): Flowable<Map<String, Any?>> {
        val nodeId: String = env.getArgument("NodeId") ?: ""
        return subscribeNodes(env, listOf(nodeId))
    }

    private fun subNodeValues(env: DataFetchingEnvironment): Flowable<Map<String, Any?>> {
        return subscribeNodes(env, env.getArgument("NodeIds") ?: listOf())
    }

    private fun subNodeEvents(env: DataFetchingEnvironment): Flowable<Map<String, Any?>> {
        return subscribeNodes(env, env.getArgument("NodeIds") ?: listOf(), selector = "event")
    }

    private class NodeSubscription(val nodeId: String, val topic: Topic) {
        val filter = LastValueFilter()
    }

    private fun subscribeNodes(env: DataFetchingEnvironment, nodeIds: List<String>, selector: String = "node"): Flowable<Map<String, Any?>> {
        val uuid = UUID.randomUUID().toString()

        val (type, system) = getEnvTypeAndSystem(env)
        val nodes = nodeIds.map { NodeSubscription(it, Topic.parseTopic("$type/$system/$selector:json/$it")) }

        return Flowable.create(FlowableOnSubscribe<Map<String, Any?>> { emitter ->
            fun send(node: NodeSubscription, data: DataPoint) {
                try {
                    if (!emitter.isCancelled) emitter.onNext(valueToGraphQL(type, system, node.nodeId, data.value))
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            val consumers = nodes.map { node ->
                vertx.eventBus().consumer<DataPoint>(node.topic.topicName) { message ->
                    if (node.filter.received(message)) send(node, message.body())
                }
            }
            val keeper = SubscriptionKeeper(vertx, logger, uuid)
            emitter.setCancellable {
                keeper.close()
                consumers.zip(nodes).forEach { (consumer, node) ->
                    logger.info("Unsubscribe [${consumer.address()}] [${uuid}]")
                    consumer.unregister()
                    val request = JsonObject().put("ClientId", uuid).put("Topics", listOf(node.topic.encodeToJson()))
                    vertx.eventBus().request<JsonObject>("${node.topic.systemType}/${system}/Unsubscribe", request).onComplete {
                        logger.info("Unsubscribe response [${it.succeeded()}] [${it.result()?.body()}]")
                    }
                }
            }
            requestSubscribeNodes(uuid, nodes, keeper, emitter, ::send)
        }, BackpressureStrategy.BUFFER)
    }

    /** The client gets an error if no node works. Otherwise the nodes that failed are only logged. */
    private fun requestSubscribeNodes(uuid: String, nodes: List<NodeSubscription>, keeper: SubscriptionKeeper, emitter: FlowableEmitter<*>, send: (NodeSubscription, DataPoint) -> Unit) {
        val results = nodes.map { node ->
            val topicName = node.topic.topicName
            logger.info("Subscribe [$topicName] [${uuid}]...")
            eventBus.requestSubscribeTopic(vertx, uuid, node.topic, node.filter.takeIf { lastValueEnabled }).onSuccess { values ->
                logger.info("Subscribed [$topicName] [${uuid}]")
                values.forEach { send(node, it) }
            }.onFailure {
                if (!emitter.isCancelled) logger.warning("Can't subscribe to [$topicName] (${it.message}) [${uuid}]")
            }.also { keeper.add(node.topic, it) }
        }
        if (results.isNotEmpty()) Future.any(results).onFailure { emitter.tryOnError(it) }
    }

    private fun getNodeHistory(): DataFetcher<CompletableFuture<DataFetcherResult<List<Map<String, Any?>>>>> {
        return DataFetcher<CompletableFuture<DataFetcherResult<List<Map<String, Any?>>>>> { env ->
            val (type, system) = getEnvTypeAndSystem(env)
            val nodeId: String = env.getArgument("NodeId") ?: ""
            fun getTime(name: String) = env.getArgument<String>(name)?.let {
                try {
                    Instant.from(timeFormatterISO.parse(it))
                } catch (e: DateTimeException) {
                    throw IllegalArgumentException("$name [$it] is not a time with a time zone, for example 2026-01-31T12:00:00Z")
                }
            }
            try {
                val now = Instant.now()
                val t1 = env.getArgument<Int>("LastSeconds")?.let { now.minusSeconds(it.toLong()) } ?: getTime("From")
                    ?: throw IllegalArgumentException("From or LastSeconds is missing")
                val request = JsonObject()
                    .put("NodeId", nodeId)
                    .put("From", t1.toString())
                    .put("To", (getTime("To") ?: now).toString())
                    .put("MaxValues", env.getArgument<Int>("MaxValues"))
                requestResult(env, type, system, "History", request) { reply ->
                    reply.getJsonArray("Result")?.filterIsInstance<JsonObject>()?.map {
                        val value = valueToGraphQL(type, system, nodeId, TopicValue.decodeFromJson(it))
                        value["SourceTime"] = it.getString("sourceTime") // several values can be in the same millisecond
                        value["ServerTime"] = it.getString("serverTime")
                        value
                    }
                }
            } catch (e: IllegalArgumentException) {
                val error = requestError(env, e.message ?: e)
                CompletableFuture.completedFuture(DataFetcherResult.newResult<List<Map<String, Any?>>>().error(error).build())
            }
        }
    }

    private fun getValueHistory(): DataFetcher<CompletableFuture<List<Map<String, Any?>>>> {
        return DataFetcher<CompletableFuture<List<Map<String, Any?>>>> { env ->
            val promise = CompletableFuture<List<Map<String, Any?>>>()
            if (env==null) {
                promise.complete(listOf())
            } else {
                val log: String = getEnvArgument(env,"Log") ?: "default"

                val (_, system) = getEnvTypeAndSystem(env)
                val nodeId: String = getEnvArgument(env, "NodeId") ?: ""

                var t1 = Instant.now()
                var t2 = Instant.now()

                val t1arg = env.getArgument<String>("From")
                if (t1arg!=null)
                    t1 = Instant.from(timeFormatterISO.parse(t1arg))

                val t2arg = env.getArgument<String>("To")
                if (t2arg!=null)
                    t2 = Instant.from(timeFormatterISO.parse(t2arg))

                val lastSeconds: Int? = env.getArgument("LastSeconds")
                if (lastSeconds!=null) {
                    t1 = (Instant.now()).minusSeconds(lastSeconds.toLong())
                }

                val request = JsonObject()
                request.put("System", system)
                request.put("NodeId", nodeId)
                request.put("T1", t1.toEpochMilli())
                request.put("T2", t2.toEpochMilli())

                vertx.eventBus()
                    .request<JsonObject>("${Common.BUS_ROOT_URI_LOG}/$log/QueryHistory", request).onComplete { message ->
                        val list =  message.result()?.body()?.getJsonArray("Result") ?: JsonArray()
                        logger.fine { "Query response [${message.succeeded()}] size [${list.size()}]" }
                        val result = list.filterIsInstance<JsonArray>().map {
                            val item = HashMap<String, Any?>()
                            item["System"] = system
                            item["NodeId"] = nodeId
                            item["SourceTime"] = it.getValue(0)
                            item["ServerTime"] = it.getValue(1)
                            item["Value"] = it.getValue(2)
                            item["DataType"] = it.getValue(2)?.javaClass?.simpleName ?: ""
                            item["StatusCode"] = it.getValue(3)
                            item
                        }
                        promise.complete(result)
                    }
            }
            promise
        }
    }

    private fun getExecuteLogSQL(): DataFetcher<CompletableFuture<List<List<Any?>>>> {
        return DataFetcher<CompletableFuture<List<List<Any?>>>> { env ->
            val promise = CompletableFuture<List<List<Any?>>>()
            val log: String = getEnvArgument(env,"Log") ?: "default"
            val sql: String = getEnvArgument(env,"SQL") ?: "SELECT 1"

            val request = JsonObject()
            request.put("SQL", sql)

            vertx.eventBus()
                .request<JsonObject>("${Common.BUS_ROOT_URI_LOG}/$log/ExecuteSQL", request).onComplete { message ->
                    val list =  message.result()?.body()?.getJsonArray("Result") ?: JsonArray()
                    logger.fine { "SQL response [${message.succeeded()}] size [${list.size()}]" }
                    val result = list.filterIsInstance<JsonArray>().map { it.toList() }
                    promise.complete(result)
                }
            promise
        }
    }

    private fun getSchemaNode(system: String, nodeId: String, nodeClass: String, browseName: String, browsePath: String, displayName: String): DataFetcher<CompletableFuture<Map<String, Any?>>> {
        return DataFetcher<CompletableFuture<Map<String, Any?>>> {
            val promise = CompletableFuture<Map<String, Any?>>()
            val item = HashMap<String, Any>()
            if (nodeClass=="Variable") {
                item["System"] = system
                item["NodeId"] = nodeId
                item["BrowseName"] = browseName
                item["BrowsePath"] = browsePath
                item["DisplayName"] = displayName
                item["NodeClass"] = nodeClass
            }
            promise.complete(item)
            promise
        }
    }

    private fun valueToGraphQL(type: String, system: String, nodeId: String, input: TopicValue): HashMap<String, Any?> {
        val item = HashMap<String, Any?>()
        item["Type"] = type
        item["System"] = system
        item["NodeId"] = nodeId
        item["Value"] = input.valueAsString()
        item["DataType"] = input.dataTypeName()
        item["StatusCode"] = input.statusAsString()
        item["SourceTime"] = input.sourceTimeAsISO()
        item["ServerTime"] = input.serverTimeAsISO()
        return item
    }
}
