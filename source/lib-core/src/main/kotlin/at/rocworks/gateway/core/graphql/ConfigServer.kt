package at.rocworks.gateway.core.graphql

import at.rocworks.gateway.core.auth.isFromOtherSite
import at.rocworks.gateway.core.config.ConfigLogin
import at.rocworks.gateway.core.config.ConfigService
import at.rocworks.gateway.core.dashboard.ComponentEndpoint
import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.ComponentException
import at.rocworks.gateway.core.service.ComponentHandler
import at.rocworks.gateway.core.service.ComponentLogger
import graphql.GraphQL
import graphql.schema.DataFetcher
import graphql.schema.DataFetchingEnvironment
import graphql.schema.TypeResolver
import graphql.schema.idl.RuntimeWiring
import graphql.schema.idl.SchemaGenerator
import graphql.schema.idl.SchemaParser
import graphql.schema.idl.TypeRuntimeWiring
import io.vertx.core.AbstractVerticle
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.ext.web.Router
import io.vertx.ext.web.RoutingContext
import io.vertx.ext.web.handler.BodyHandler
import io.vertx.ext.web.handler.graphql.GraphQLHandler
import java.util.concurrent.Callable
import java.util.concurrent.CompletionStage

/** Offers the [ConfigService] with GraphQL. Everything except the login needs the token of an administrator. */
class ConfigServer(
    private val service: ConfigService,
    private val login: ConfigLogin,
    private val port: Int,
    private val host: String = "127.0.0.1"
): AbstractVerticle() {
    private val logger = ComponentLogger.getLogger(this::class.java.simpleName)
    private var listener: ComponentEndpoint.Listener? = null

    companion object {
        const val GQL_DESCRIPTION = "\"\"\""
        const val GQL_LINEBREAK = "  " // Markdown two spaces for a new line
        private const val MAX_BODY_SIZE = 5L * 1024 * 1024
        private const val IS_ADMIN = "isAdmin"
    }

    override fun start(startPromise: Promise<Void>) {
        vertx.executeBlocking(Callable {
            listener = ComponentHandler.reservePort("the configuration API", host, port)
            val (schema, wiring) = getSchema()
            val typeRegistry = SchemaParser().parse(schema)
            GraphQL.newGraphQL(SchemaGenerator().makeExecutableSchema(typeRegistry, wiring.build())).build()
        }).compose { graphql ->
            vertx.createHttpServer().requestHandler(createRouter(graphql!!)).listen(port, host)
        }.onSuccess {
            logger.info("Config GraphQL Server listening on $host:$port.")
            startPromise.complete()
        }.onFailure {
            listener?.let(ComponentHandler::releasePort)
            logger.severe("Config GraphQL Server can't listen on $host:$port: ${it.message}")
            startPromise.fail(it)
        }
    }

    override fun stop() {
        listener?.let(ComponentHandler::releasePort)
    }

    private fun createRouter(graphql: GraphQL): Router {
        val router = Router.router(vertx)
        router.route().handler { context ->
            if (context.request().isFromOtherSite()) {
                context.response().setStatusCode(403).end("Requests from other web sites are not allowed")
            } else {
                context.response().putHeader("Cache-Control", "no-store")
                context.next()
            }
        }
        router.route().handler(BodyHandler.create(false).setBodyLimit(MAX_BODY_SIZE))
        listOf("/admin/api", "/graphql").forEach {
            router.route(it).handler(this::checkToken)
            router.route(it).handler(GraphQLHandler.create(graphql))
        }
        return router
    }

    /** Without a valid token only the login is possible, so the request goes on in any case. */
    private fun checkToken(context: RoutingContext) {
        val token = context.request().getHeader("Authorization") ?: return context.next()
        login.isAdmin(withoutPrefix(token)).onComplete {
            context.put(IS_ADMIN, it.result() == true)
            context.next()
        }
    }

    private fun withoutPrefix(token: String) = token.trim().let { if (it.startsWith("Bearer ", ignoreCase = true)) it.substring(7).trim() else it }

    private fun routingContext(env: DataFetchingEnvironment): RoutingContext? = env.graphQlContext.get(RoutingContext::class.java)

    private fun createAccessToken(env: DataFetchingEnvironment): Future<Map<String, Any?>> {
        val address = routingContext(env)?.request()?.remoteAddress()?.hostAddress() ?: ""
        return toResult(login.login(address, env.getArgument<String>("username") ?: "", env.getArgument<String>("password") ?: "")) { result(it) }
    }

    private fun deleteAccessToken(env: DataFetchingEnvironment): Future<Map<String, Any?>> =
        login.logout(withoutPrefix(env.getArgument<String>("token") ?: "")).map { if (it) result("") else result("The token is not valid", -1) }

    /** To be used by everything except the login. */
    private fun <T> forAdmin(fetch: (DataFetchingEnvironment) -> Future<T>): DataFetcher<CompletionStage<T>> = DataFetcher { env ->
        if (routingContext(env)?.get<Boolean>(IS_ADMIN) != true) throw Exception("Unauthorized!")
        fetch(env).toCompletionStage()
    }

    // Maps and not classes, they would need a configuration for the native image
    private fun result(message: String, code: Int = 0, id: String? = null): Map<String, Any?> =
        mapOf("ok" to (code == 0), "code" to code, "message" to message, "id" to id)

    private fun <T> toResult(operation: Future<T>, onSuccess: (T) -> Map<String, Any?>): Future<Map<String, Any?>> =
        operation.map(onSuccess).recover { error ->
            val code = (error as? ComponentException)?.error ?: ComponentException.Error.Internal
            Future.succeededFuture(result(error.message ?: "Unexpected error", code.code))
        }

    private val commonSchema = """
    | enum ComponentStatus {
    |   None
    |   Enabled
    |   Disabled
    | }  
    | 
    | enum ComponentGroup {
    |   Server
    |   Driver
    |   Logger
    | }
    | 
    | enum ComponentType {
    |   ${Component.ComponentType.entries.filter { it != Component.ComponentType.None }.joinToString("\n|   ")}
    | }
    | 
    | type Result {
    |   ok: Boolean
    |   code: Int
    |   message: String
    |   "Id of the component, only for createComponent."
    |   id: ID
    | }
    |  
    | $GQL_DESCRIPTION
    | A log message
    | $GQL_DESCRIPTION  
    | type Message {
    |   time: String
    |   level: String
    |   name: String
    |   message: String
    | } 
    """

    private val componentsSchema = """
    | enum ConnectionState {
    |   Connected
    |   Disconnected
    |   Stopped
    | }
    | 
    | type Connection {
    |   state: ConnectionState
    |   "Time of the last change of the state."
    |   since: String
    |   "Last error, it stays after a reconnect."
    |   lastError: String
    |   lastErrorTime: String
    | }
    | 
    | interface Component {
    |   id: ID
    |   type: ComponentType
    |   "Current status of the component."
    |   status: ComponentStatus
    |   "Configuration as JSON string. Secrets are replaced by ***."
    |   config: String
    |   "Log messages of the component."
    |   messages(last: Int): [Message]
    |   "Connection of a driver or logger, null for servers."
    |   connection: Connection
    | }
    |  
    | type ServerComponent implements Component {
    |   id: ID
    |   type: ComponentType
    |   status: ComponentStatus
    |   config: String
    |   messages(last: Int): [Message]
    |   connection: Connection
    | }
    | 
    | type DriverComponent implements Component {
    |   id: ID
    |   type: ComponentType
    |   status: ComponentStatus
    |   config: String
    |   messages(last: Int): [Message]
    |   connection: Connection
    | }
    |           
    | type LoggerComponent implements Component {
    |   id: ID
    |   type: ComponentType
    |   status: ComponentStatus
    |   config: String
    |   messages(last: Int): [Message]
    |   connection: Connection
    | }
    | 
    """

    // -----------------------------------------------------------------------------------------------------------------
    // Query Fetchers
    // -----------------------------------------------------------------------------------------------------------------
    private val querySchema = """
    | $GQL_DESCRIPTION
    | Access token must be set as value in the header key 'Authorization'.  
    | Access token can be created with the mutation "createAccessToken" function.  
    | $GQL_DESCRIPTION
    | type Query {
    |   getComponents(group: ComponentGroup type: ComponentType id: ID): [Component]
    |   getMessages(type: ComponentType! id: ID!, last: Int): [Message]
    | }        
    """
    private val getComponentsFetcher = forAdmin { env ->
        val group = env.getArgument<String>("group")
        val type = env.getArgument<String>("type")
        val id = env.getArgument<String>("id")
        Future.succeededFuture(service.getComponents().filter {
            (group == null || it.group.name == group) && (type == null || it.type.name == type) && (id == null || it.id == id)
        }.map {
            mapOf(
                "id" to it.id,
                "group" to it.group,
                "type" to it.type.name,
                "status" to (if (it.isEnabled) Component.ComponentStatus.Enabled else Component.ComponentStatus.Disabled).name,
                "config" to it.config.encode(),
                "connection" to it.connection?.let { connection ->
                    mapOf(
                        "state" to connection.state.name,
                        "since" to connection.since.toString(),
                        "lastError" to connection.lastError,
                        "lastErrorTime" to connection.lastErrorTime?.toString()
                    )
                }
            )
        })
    }

    private val getMessagesFetcher = forAdmin { env ->
        val component = env.getSource<Map<String, Any?>>() // null for the query
        val type = env.getArgument<String>("type") ?: component?.get("type") as String
        val id = env.getArgument<String>("id") ?: component?.get("id") as String
        service.getMessages(Component.ComponentType.valueOf(type), id, env.getArgument<Int>("last") ?: 100).map { messages ->
            messages.map { mapOf("time" to it.time.toString(), "level" to it.level, "name" to it.name, "message" to it.message) }
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Mutation Fetchers
    // -----------------------------------------------------------------------------------------------------------------
    private val mutationSchema = """
    | "Access token must be set as value in the header key 'Authorization'."
    | type Mutation {
    |   "Create a access token (login)."
    |   createAccessToken(username: String! password: String!): Result
    |
    |   "Delete an access token (logout)."   
    |   deleteAccessToken(token: String!): Result
    |
    |   "Create a new component with given type and JSON config string. The result has its id."
    |   createComponent(type: ComponentType! config: String!): Result
    |
    |   "Replace the configuration (JSON string) of a component and start it again. The id can't be changed. A secret that is still *** keeps its value."
    |   updateComponent(type: ComponentType! id: ID! config: String!): Result
    |
    |   "Delete an existing component."
    |   deleteComponent(type: ComponentType! id: ID!): Result
    |
    |   "Enable (start) an existing component."
    |   enableComponent(type: ComponentType! id: ID!): Result
    |
    |   "Disable (stop) an existing component."
    |   disableComponent(type: ComponentType! id: ID!): Result
    |
    |   "Write current configuration to the file that was loaded. Comments of a YAML file get lost, they stay in the backup."
    |   writeConfigurationToFile: Result
    | }        
    """.trimIndent()
    private val createAccessTokenFetcher = DataFetcher { env -> createAccessToken(env).toCompletionStage() }
    private val deleteAccessTokenFetcher = DataFetcher { env -> deleteAccessToken(env).toCompletionStage() }

    private val createComponentFetcher = forAdmin { env ->
        toResult(service.create(typeOf(env), configOf(env))) { result("ok", id = it) }
    }
    private val updateComponentFetcher = forAdmin { env ->
        toResult(service.update(typeOf(env), idOf(env), configOf(env)).map(true)) { result("ok") }
    }
    private val deleteComponentFetcher = forAdmin { env -> toResult(service.delete(typeOf(env), idOf(env)).map(true)) { result("ok") } }
    private val enableComponentFetcher = forAdmin { env -> toResult(service.enable(typeOf(env), idOf(env)).map(true)) { result("ok") } }
    private val disableComponentFetcher = forAdmin { env -> toResult(service.disable(typeOf(env), idOf(env)).map(true)) { result("ok") } }
    private val writeConfigurationToFile = forAdmin { toResult(service.save()) { result(it) } }

    // The schema has checked that they exist
    private fun typeOf(env: DataFetchingEnvironment) = Component.ComponentType.valueOf(env.getArgument<String>("type")!!)
    private fun idOf(env: DataFetchingEnvironment) = env.getArgument<String>("id")!!
    private fun configOf(env: DataFetchingEnvironment) = env.getArgument<String>("config")!!

    private val componentTypeResolver = TypeResolver { env ->
        val component = env.getObject<Map<String, Any?>>()
        env.schema.getObjectType("${component?.get("group")}Component")
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Schema
    // -----------------------------------------------------------------------------------------------------------------
    private fun getSchema(): Pair<String, RuntimeWiring.Builder> {
        val schema = commonSchema
            .plus(componentsSchema)
            .plus(mutationSchema)
            .plus(querySchema)
            .trimMargin()
        //println(schema)

        val runtimeWiring = RuntimeWiring.newRuntimeWiring()
            .type(
                TypeRuntimeWiring.newTypeWiring("Query")
                    .dataFetcher("getComponents", getComponentsFetcher)
                    .dataFetcher("getMessages", getMessagesFetcher)
            )
            .type(
                TypeRuntimeWiring.newTypeWiring("Mutation")
                    .dataFetcher("createAccessToken", createAccessTokenFetcher)
                    .dataFetcher("deleteAccessToken", deleteAccessTokenFetcher)
                    .dataFetcher("createComponent", createComponentFetcher)
                    .dataFetcher("updateComponent", updateComponentFetcher)
                    .dataFetcher("deleteComponent", deleteComponentFetcher)
                    .dataFetcher("enableComponent", enableComponentFetcher)
                    .dataFetcher("disableComponent", disableComponentFetcher)
                    .dataFetcher("writeConfigurationToFile", writeConfigurationToFile)
            )
            .type(TypeRuntimeWiring.newTypeWiring("Component").typeResolver(componentTypeResolver))
            .type(TypeRuntimeWiring.newTypeWiring("ServerComponent").dataFetcher("messages", getMessagesFetcher))
            .type(TypeRuntimeWiring.newTypeWiring("DriverComponent").dataFetcher("messages", getMessagesFetcher))
            .type(TypeRuntimeWiring.newTypeWiring("LoggerComponent").dataFetcher("messages", getMessagesFetcher))
        return Pair(schema, runtimeWiring)
    }
}