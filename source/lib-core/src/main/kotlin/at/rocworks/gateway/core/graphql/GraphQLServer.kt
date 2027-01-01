package at.rocworks.gateway.core.graphql

import at.rocworks.gateway.core.auth.AuthController
import at.rocworks.gateway.core.auth.AuthService
import at.rocworks.gateway.core.auth.JWTAuthHandler
import at.rocworks.gateway.core.data.*
import at.rocworks.gateway.core.service.Common
import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.ComponentHandler
import at.rocworks.gateway.core.service.ComponentLogger
import at.rocworks.gateway.core.service.ConnectionStatus
import at.rocworks.gateway.core.service.PrometheusMetrics
import at.rocworks.gateway.core.service.ServiceHandler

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
import io.vertx.core.http.HttpServerOptions
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject

import io.vertx.ext.web.Router
import io.vertx.ext.web.handler.BodyHandler
import io.vertx.ext.web.handler.graphql.GraphQLHandler

import java.io.File
import java.time.Instant
import java.util.*
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import kotlin.collections.HashMap

import java.time.format.DateTimeFormatter
import java.util.logging.Level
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
    private val timeFormatterISO = DateTimeFormatter.ISO_DATE_TIME

    init {
        logger.level = Level.parse(config.getString("LogLevel", "INFO"))
    }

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
        fun buildAndListen(schema: String, wiring: RuntimeWiring.Builder) {
            try {
                val typeDefinitionRegistry = SchemaParser().parse(schema)
                val graphQLSchema = SchemaGenerator().makeExecutableSchema(typeDefinitionRegistry, wiring.build())
                startGraphQLServer(GraphQL.newGraphQL(graphQLSchema).build())
                    .onSuccess { startPromise.complete() }
                    .onFailure { startPromise.fail(it) }
            } catch (e: Exception) {
                startPromise.fail(e)
            } catch (e: LinkageError) {
                startPromise.fail(e)
            }
        }
        thread {
            val schemas = config.getJsonArray("Schemas", JsonArray()) ?: JsonArray()
            if (schemas.isEmpty) {
                logger.fine { "Default schema..." }
                getGenericSchema().let { (schema, wiring) ->
                    buildAndListen(schema, wiring)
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
                    val schema = generic + systemTypes + (results.joinToString(separator = "\n") { it.result() })

                    if (writeSchemaFiles)
                        File("graphql.gql").writeText(schema)

                    buildAndListen(schema, wiring)
                }
            }
        }
    }

    override fun stop(stopPromise: Promise<Void>) {
        super.stop()
        stopPromise.complete()
    }

    private fun fetchSchema(system: String, nodeIds: List<String>): Future<Boolean> {
        val promise = Promise.promise<Boolean>()
        val serviceHandler = ServiceHandler(vertx, logger)
        val type = Topic.SystemType.Opc.name
        logger.info("Wait for service [${system}]...")
        var done = false
        serviceHandler.observeService(type, system) { record ->
            if (record.status == Status.UP && !done) {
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
            | }
            | 
            | type Subscription {
            |   NodeValue(Type: Type, System: String, NodeId: ID!): Value
            |   NodeValues(Type: Type, System: String, NodeIds: [ID!]!): Value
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
                    .dataFetcher("ExecuteLogSQL", getExecuteLogSQL())
                    .dataFetcher("Connections", getConnections())
            )
            .type(
                TypeRuntimeWiring.newTypeWiring("Mutation")
                    .dataFetcher("NodeValue", setNodeValue())
                    .dataFetcher("NodeValues", setNodeValues())
            )
            .type(
                TypeRuntimeWiring.newTypeWiring("Subscription")
                    .dataFetcher("NodeValue", this::subNodeValue)
                    .dataFetcher("NodeValues", this::subNodeValues)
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
        return Pair(schema, runtimeWiring)
    }

    private fun startGraphQLServer(graphql: GraphQL): Future<Void> {
        val router = Router.router(vertx)
        router.route().handler(BodyHandler.create())

        // Initialize authentication
        val authEnabled = config.getBoolean("AuthEnabled", true)
        val jwtSecret = System.getenv("JWT_SECRET")
            ?: config.getString("JWTSecret")
            ?: "CHANGE_THIS_SECRET_IN_PRODUCTION_${UUID.randomUUID()}"

        if (jwtSecret.startsWith("CHANGE_THIS_SECRET")) {
            logger.warning("Using auto-generated JWT secret - configure JWT_SECRET env var for production!")
        }

        val authService = AuthService(vertx, jwtSecret)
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

        // GraphQL endpoints with authentication
        if (authEnabled) {
            val authHandler = JWTAuthHandler(authService)
            router.route("/graphql").handler(authHandler)
            logger.info("GraphQL authentication enabled")
        } else {
            logger.warning("GraphQL authentication DISABLED - use only for development/testing!")
        }

        router.route("/graphql").handler(GraphQLWSHandler.create(graphql))
        router.route("/graphql").handler(GraphQLHandler.create(graphql))

        val httpServerOptions = HttpServerOptions()
            .setWebSocketSubProtocols(listOf("graphql-transport-ws"))
        val httpServer = vertx.createHttpServer(httpServerOptions)
        val httpPort = config.getInteger("Port", 4000)
        val host = config.getString("Host", "0.0.0.0")
        return httpServer.requestHandler(router).listen(httpPort, host).map { server ->
            logger.info("GraphQL server started on port ${server.actualPort()} (auth: $authEnabled)")
            null
        }
    }

    private fun getServerInfo(): DataFetcher<CompletableFuture<Map<String, Any?>>> {
        return DataFetcher<CompletableFuture<Map<String, Any?>>> { env ->
            val promise = CompletableFuture<Map<String, Any?>>()
            val (type, system) = getEnvTypeAndSystem(env)
            try {
                vertx.eventBus().request<JsonObject>("$type/$system/ServerInfo", JsonObject()).onComplete {
                    logger.finest { "getServerInfo read response [${it.succeeded()}] [${it.result()?.body()}]" }
                    if (it.succeeded()) {
                        val result = it.result().body().getJsonObject("Result")
                        val map = HashMap<String, Any>()
                        map["Server"] = result.getJsonArray("Server").toList()
                        map["Namespace"] = result.getJsonArray("Namespace").toList()
                        map["BuildInfo"] = result.getString("BuildInfo")
                        map["StartTime"] = result.getString("StartTime")
                        map["CurrentTime"] = result.getString("CurrentTime")
                        map["ServerStatus"] = result.getString("ServerStatus")
                        promise.complete(map)
                    } else {
                        promise.complete(null)
                    }
                }
            } catch (e: Exception){
                e.printStackTrace()
            }
            promise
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

    private fun getNodeValue(): DataFetcher<CompletableFuture<Map<String, Any?>>> {
        return DataFetcher<CompletableFuture<Map<String, Any?>>> { env ->
            val promise = CompletableFuture<Map<String, Any?>>()

            val (type, system) = getEnvTypeAndSystem(env)
            val nodeId: String = getEnvArgument(env,"NodeId") ?: ""

            val request = JsonObject()
            request.put("NodeId", nodeId)

            try {
                logger.finest { "getNodeValue read request..." }
                val address = "$type/$system/Read"
                vertx.eventBus().request<JsonObject>(address, request).onComplete { response ->
                    logger.finest { "getNodeValue read response [${response.succeeded()}] [${response.result()?.body()}]" }
                    if (response.succeeded()) {
                        try {
                            val data = response.result().body().getJsonObject("Result")
                            if (data!=null) {
                                val input = TopicValue.decodeFromJson(data)
                                val result = valueToGraphQL(type, system, nodeId, input)
                                promise.complete(result)
                            } else {
                                logger.warning("No result in read response!")
                                promise.complete(null)
                            }
                        } catch (e: Exception) {
                            logger.severe(e.message)
                            promise.complete(null)
                        }
                    } else {
                        response.cause().printStackTrace()
                        promise.complete(null)
                    }
                }
            } catch (e: Exception) {
                logger.warning(e.message)
                //e.printStackTrace()
            }

            promise
        }
    }

    private fun getNodeValues(): DataFetcher<CompletableFuture<List<Map<String, Any?>>>> {
        return DataFetcher<CompletableFuture<List<Map<String, Any?>>>> { env ->
            val promise = CompletableFuture<List<Map<String, Any?>>>()

            val (type, system) = getEnvTypeAndSystem(env)
            val nodeIds = env?.getArgument("NodeIds") ?: listOf<String>()

            val request = JsonObject()
            val nodes = JsonArray()
            nodeIds.forEach { nodes.add(it) }
            request.put("NodeId", nodes)

            try {
                logger.finest { "getNodeValues read request..." }
                val address = "$type/$system/Read"
                vertx.eventBus().request<JsonObject>(address, request).onComplete { response ->
                    logger.finest { "getNodeValues read response [${response.succeeded()}] [${response.result()?.body()}]" }
                    if (response.succeeded()) {
                        val list = response.result().body().getJsonArray("Result")
                        val result = nodeIds.zip(list.filterIsInstance<JsonObject>()).map {
                            valueToGraphQL(type, system, it.first, TopicValue.decodeFromJson(it.second))
                        }
                        promise.complete(result)
                    } else {
                        response.cause().printStackTrace()
                        promise.complete(null)
                    }
                }
            } catch (e: Exception) {
                logger.warning(e.message)
                //e.printStackTrace()
            }

            promise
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
            requestWrite(type, system, request) { reply, error ->
                val result = DataFetcherResult.newResult<Boolean>().data(reply?.getValue("Ok") == true)
                (error ?: reply?.getValue("Error"))?.let { result.error(writeError(env, it)) }
                result.build()
            }
        }
    }

    private fun setNodeValues(): DataFetcher<CompletableFuture<DataFetcherResult<List<Boolean>>>> {
        return DataFetcher<CompletableFuture<DataFetcherResult<List<Boolean>>>> { env ->
            val (type, system) = getEnvTypeAndSystem(env)
            val nodeIds = env.getArgument<List<String>>("NodeIds").orEmpty()
            val values = env.getArgument<List<String>>("Values").orEmpty()

            val request = JsonObject()
            request.put("NodeId", nodeIds)
            request.put("Value", values)

            requestWrite(type, system, request) { reply, error ->
                val ok = reply?.getValue("Ok") as? JsonArray ?: JsonArray() // not a list if the driver refuses the whole request
                val result = DataFetcherResult.newResult<List<Boolean>>()
                    .data(nodeIds.indices.map { it < ok.size() && ok.getValue(it) == true })
                when (val errors = error ?: reply?.getValue("Error")) {
                    null -> {}
                    is JsonArray -> errors.forEachIndexed { index, it -> if (it != null) result.error(writeError(env, it, index)) }
                    else -> result.error(writeError(env, errors))
                }
                result.build()
            }
        }
    }

    /** Calls [toResult] with the reply of the driver, or with the reason if there is none. */
    private fun <T> requestWrite(type: String, system: String, request: JsonObject, toResult: (JsonObject?, String?) -> T): CompletableFuture<T> {
        return vertx.eventBus().request<JsonObject>("$type/$system/Write", request).transform { response ->
            logger.finest { "Write response [${response.succeeded()}] [${response.result()?.body()}]" }
            if (response.failed()) logger.warning("Write request to [$type/$system] failed: ${response.cause().message}")
            Future.succeededFuture(toResult(response.result()?.body(), response.cause()?.let { it.message ?: it.toString() }))
        }.toCompletionStage().toCompletableFuture()
    }

    private fun writeError(env: DataFetchingEnvironment, message: Any, index: Int? = null): GraphQLError {
        val path = env.executionStepInfo.path
        return GraphqlErrorBuilder.newError(env).message("%s", message).path(if (index == null) path else path.segment(index)).build()
    }

    private fun getBrowseNode(): DataFetcher<CompletableFuture<List<Map<String, Any?>>>> {
        return DataFetcher<CompletableFuture<List<Map<String, Any?>>>> { env ->
            val promise = CompletableFuture<List<Map<String, Any?>>>()

            val (type, system) = getEnvTypeAndSystem(env)
            val nodeId = getEnvArgument(env, "NodeId") ?: "i=85"
            val filter: String? = getEnvArgument(env,"Filter")

            val request = JsonObject()
            request.put("NodeId", nodeId)

            try {
                val address = "$type/$system/Browse"
                vertx.eventBus().request<JsonObject>(address, request).onComplete { response ->
                    logger.finest { "Browse response [${response.succeeded()}] [${response.result()?.body()}]" }
                    if (response.succeeded()) {
                        try {
                            val list = response.result().body().getJsonArray("Result")
                            val result = list
                                .filterIsInstance<JsonObject>()
                                .filter { filter == null || filter.toRegex().matches(it.getString("BrowseName")) }
                                .map { input ->
                                    val item = HashMap<String, Any>()
                                    item["System"] = system
                                    item["NodeId"] = input.getString("NodeId")
                                    item["BrowseName"] = input.getString("BrowseName")
                                    item["BrowsePath"] = input.getString("BrowsePath")
                                    item["DisplayName"] = input.getString("DisplayName")
                                    item["NodeClass"] = input.getString("NodeClass")
                                    item
                                }
                            promise.complete(result)
                        } catch (e: Exception) {
                            promise.completeExceptionally(e)
                        }
                    } else {
                        response.cause().printStackTrace()
                        promise.complete(null)
                    }
                }
            } catch (e: Exception) {
                logger.warning(e.message)
                //e.printStackTrace()
            }
            promise
        }
    }

    private fun getBrowsePath(): DataFetcher<CompletableFuture<String>> {
        return DataFetcher<CompletableFuture<String>> { env ->
            val promise = CompletableFuture<String>()

            val (type, system) = getEnvTypeAndSystem(env)
            val nodeId = getEnvArgument(env, "NodeId")
            val browseName = getEnvArgument(env, "BrowseName")
            val browsePath = getEnvArgument(env, "BrowsePath")
            val optionFull = env.getArgumentOrDefault("Full", false)

            if (nodeId==null) {
                promise.complete("")
            } else if (!optionFull) {
                promise.complete(browsePath)
            } else {
                val request = JsonObject()
                request.put("NodeId", nodeId)
                request.put("Reverse", true)
                try {
                    val address = "$type/$system/Browse"
                    vertx.eventBus().request<JsonObject>(address, request).onComplete { response ->
                        logger.finest { "Browse response [${response.succeeded()}] [${response.result()?.body()}]" }
                        if (response.succeeded()) {
                            try {
                                val list = response.result().body().getJsonArray("Result")
                                fun flatten(list: JsonArray): String? {
                                    return when (val first = list.firstOrNull()) {
                                        is JsonObject -> {
                                            val left = first.getJsonArray("Nodes")?.let { flatten(it) }
                                            return (if (left != null) "$left/" else "") + first.getString("BrowseName")
                                        }
                                        else -> null
                                    }
                                }
                                val result = flatten(list) + "/" + browseName
                                promise.complete(result)
                            } catch (e: Exception) {
                                promise.completeExceptionally(e)
                            }
                        } else {
                            response.cause().printStackTrace()
                            promise.complete(null)
                        }
                    }
                } catch (e: Exception) {
                    logger.warning(e.message)
                    //e.printStackTrace()
                }
            }
            promise
        }
    }

    private fun getFindNodes(): DataFetcher<CompletableFuture<List<Map<String, Any?>>>> {
        return DataFetcher<CompletableFuture<List<Map<String, Any?>>>> { env ->

            val (type, system) = getEnvTypeAndSystem(env)
            val nodeId: String = getEnvArgument(env,"NodeId") ?: "i=85"
            val filter: String? = getEnvArgument(env,"Filter")

            val overallResult =  mutableListOf<HashMap<String, Any>>()

            fun find(nodeId: String): CompletableFuture<Boolean> {
                val promise = CompletableFuture<Boolean>()
                val request = JsonObject()
                request.put("NodeId", nodeId)
                val address = "$type/$system/Browse"
                vertx.eventBus()
                    .request<JsonObject>(address, request).onComplete { response ->
                        logger.finest { "getNodes browse response [${response.succeeded()}] [${response.result()?.body()}]" }
                        if (response.succeeded()) {
                            val result = response.result().body().getJsonArray("Result")?.filterIsInstance<JsonObject>()
                            logger.finest { "FindNodes result [${result?.size}]" }
                            if (result!=null) {
                                overallResult.addAll(result
                                    .filter { filter == null || filter.toRegex().matches(it.getString("BrowseName"))}
                                    .map { input ->
                                        val item = HashMap<String, Any>()
                                        item["System"] = system // TODO: don't repeat yourself, create function!
                                        item["NodeId"] = input.getString("NodeId")
                                        item["BrowseName"] = input.getString("BrowseName")
                                        item["BrowsePath"] = input.getString("BrowsePath")
                                        item["DisplayName"] = input.getString("DisplayName")
                                        item["NodeClass"] = input.getString("NodeClass")
                                        item
                                    }
                                )
                                val next = result
                                    .filter { it.getString("NodeClass") == "Object" }
                                    .map { find(it.getString("NodeId")) }

                                if (next.isNotEmpty()) {
                                    CompletableFuture.allOf(*next.toTypedArray()).thenAccept { promise.complete(true) }
                                } else {
                                    promise.complete(true)
                                }
                            } else promise.complete(false)
                        } else promise.complete(false)
                    }
                return promise
            }

            val promise = CompletableFuture<List<Map<String, Any?>>>()
            find(nodeId).thenAccept { promise.complete(overallResult) }
            promise
        }
    }

    private fun subNodeValue(env: DataFetchingEnvironment): Flowable<Map<String, Any?>> {
        val uuid = UUID.randomUUID().toString()

        val (type, system) = getEnvTypeAndSystem(env)
        val nodeId: String = env.getArgument("NodeId") ?: ""

        val topic = Topic.parseTopic("$type/$system/node:json/$nodeId")
        val flowable = Flowable.create(FlowableOnSubscribe<Map<String, Any?>> { emitter ->
            val consumer = vertx.eventBus().consumer<DataPoint>(topic.topicName) { message ->
                try {
                    val output = message.body().value
                    if (!emitter.isCancelled) emitter.onNext(valueToGraphQL(type, system, nodeId, output))
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            emitter.setCancellable {
                logger.info("Unsubscribe [${consumer.address()}] [${uuid}]")
                consumer.unregister()
                val request = JsonObject().put("ClientId", uuid).put("Topics", listOf(topic.encodeToJson()))
                vertx.eventBus().request<JsonObject>("${topic.systemType}/${topic.systemName}/Unsubscribe", request).onComplete {
                    logger.info("Unsubscribe response [${it.succeeded()}] [${it.result()?.body()}]")
                }
            }
            requestSubscribeTopics(uuid, listOf(topic), emitter)
        }, BackpressureStrategy.BUFFER)

        return flowable
    }

    private fun subNodeValues(env: DataFetchingEnvironment): Flowable<Map<String, Any?>> {
        val uuid = UUID.randomUUID().toString()

        val (type, system) = getEnvTypeAndSystem(env)
        val nodeIds = env.getArgument("NodeIds") ?: listOf<String>()

        val flowable = Flowable.create(FlowableOnSubscribe<Map<String, Any?>> { emitter ->
            val consumers = nodeIds.map { nodeId ->
                val topic = "$type/$system/node:json/$nodeId"
                vertx.eventBus().consumer<DataPoint>(topic) { message ->
                    try {
                        val output = message.body().value
                        if (!emitter.isCancelled) emitter.onNext(valueToGraphQL(type, system, nodeId, output))
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
            }
            emitter.setCancellable {
                consumers.forEach { consumer ->
                    logger.info("Unsubscribe [${consumer.address()}] [${uuid}]")
                    consumer.unregister()
                    val topic = Topic.parseTopic(consumer.address())
                    val request = JsonObject().put("ClientId", uuid).put("Topics", listOf(topic.encodeToJson()))
                    vertx.eventBus().request<JsonObject>("${topic.systemType}/${system}/Unsubscribe", request).onComplete {
                        logger.info("Unsubscribe response [${it.succeeded()}] [${it.result()?.body()}]")
                    }
                }
            }
            requestSubscribeTopics(uuid, nodeIds.map { Topic.parseTopic("$type/$system/node:json/$it") }, emitter)
        }, BackpressureStrategy.BUFFER)
        return flowable
    }

    /** The client gets an error if no topic works. Otherwise the topics that failed are only logged. */
    private fun requestSubscribeTopics(uuid: String, topics: List<Topic>, emitter: FlowableEmitter<*>) {
        val results = topics.map { topic ->
            logger.info("Subscribe [${topic.topicName}] [${uuid}]...")
            eventBus.requestSubscribeTopic(vertx, uuid, topic).onComplete {
                if (it.succeeded()) logger.info("Subscribed [${topic.topicName}] [${uuid}]")
                else if (!emitter.isCancelled) logger.warning("Can't subscribe to [${topic.topicName}] (${it.cause().message}) [${uuid}]")
            }
        }
        if (results.isNotEmpty()) Future.any(results).onFailure { emitter.tryOnError(it) }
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
