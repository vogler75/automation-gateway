package at.rocworks.gateway.core.graphql

import at.rocworks.gateway.core.config.ConfigLogin
import at.rocworks.gateway.core.config.ConfigService
import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.ComponentException
import graphql.GraphQL
import graphql.schema.DataFetcher
import graphql.schema.DataFetchingEnvironment
import graphql.schema.TypeResolver
import graphql.schema.idl.RuntimeWiring
import graphql.schema.idl.SchemaGenerator
import graphql.schema.idl.SchemaParser
import graphql.schema.idl.TypeRuntimeWiring
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.json.JsonObject
import io.vertx.ext.web.RoutingContext
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit

/**
 * The GraphQL schema of the [ConfigService], for the configuration API and for the dashboard. Everything except the login
 * is only possible in a request with [setAdmin].
 * @param login Null if the server has its own login, then the schema has none
 * @param server The component that answers the requests, if it is one. It can't be disabled or deleted here.
 */
class ConfigSchema(private val service: ConfigService, private val login: ConfigLogin?, private val server: Component? = null) {
    companion object {
        const val GQL_DESCRIPTION = "\"\"\""
        private const val IS_ADMIN = "isAdmin"
        private const val ANSWER_TIME = 5L // seconds

        fun setAdmin(context: RoutingContext) {
            context.put(IS_ADMIN, true)
        }

        fun withoutPrefix(token: String) = token.trim().let { if (it.startsWith("Bearer ", ignoreCase = true)) it.substring(7).trim() else it }
    }

    fun createGraphQL(): GraphQL {
        val (schema, wiring) = getSchema()
        return GraphQL.newGraphQL(SchemaGenerator().makeExecutableSchema(SchemaParser().parse(schema), wiring.build())).build()
    }

    private fun routingContext(env: DataFetchingEnvironment): RoutingContext? = env.graphQlContext.get(RoutingContext::class.java)

    private fun createAccessToken(login: ConfigLogin, env: DataFetchingEnvironment): Future<Map<String, Any?>> {
        val address = routingContext(env)?.request()?.remoteAddress()?.hostAddress() ?: ""
        return toResult(login.login(address, env.getArgument<String>("username") ?: "", env.getArgument<String>("password") ?: "")) { result(it) }
    }

    private fun deleteAccessToken(login: ConfigLogin, env: DataFetchingEnvironment): Future<Map<String, Any?>> =
        login.logout(withoutPrefix(env.getArgument<String>("token") ?: "")).map { if (it) result("") else result("The token is not valid", -1) }

    /** To be used by everything except the login. */
    private fun <T> forAdmin(fetch: (DataFetchingEnvironment) -> Future<T>): DataFetcher<CompletionStage<T>> = DataFetcher { env ->
        if (routingContext(env)?.get<Boolean>(IS_ADMIN) != true) throw Exception("Unauthorized!")
        fetch(env).toCompletionStage()
    }

    // Maps and not classes, they would need a configuration for the native image
    private fun result(message: String, code: Int = 0, id: String? = null, restart: Boolean = false): Map<String, Any?> =
        mapOf("ok" to (code == 0), "code" to code, "message" to message, "id" to id, "restart" to restart)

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
    |   "True if the server of this answer is now started again with its new configuration. Requests fail until then, and pageServerUpdate has the result."
    |   restart: Boolean
    | }
    |  
    | type ServerUpdate {
    |   "It is higher after each update that has ended."
    |   number: Int
    |   "Null if the new configuration is used."
    |   error: String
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
    | "Access token must be set as value in the header key 'Authorization'."
    | type Query {
    |   getComponents(group: ComponentGroup type: ComponentType id: ID): [Component]
    |   getMessages(type: ComponentType! id: ID!, last: Int): [Message]
    |   "True if the configuration has changed since it was loaded or saved for the last time."
    |   hasUnsavedChanges: Boolean
    |   "Id of the GraphQL server that provides the dashboard with this answer, null in the configuration API."
    |   pageServer: ID
    |   "Result of its last update with restart: true, null if there was none. Always null in the configuration API."
    |   pageServerUpdate: ServerUpdate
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
    private val loginSchema = """
    |   "Create a access token (login)."
    |   createAccessToken(username: String! password: String!): Result
    |
    |   "Delete an access token (logout)."   
    |   deleteAccessToken(token: String!): Result
    |
    """

    private val mutationSchema = """
    | "Access token must be set as value in the header key 'Authorization'."
    | type Mutation {
    ${if (login != null) loginSchema else "|"}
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
    """

    private fun addLogin(wiring: TypeRuntimeWiring.Builder, login: ConfigLogin) {
        wiring.dataFetcher("createAccessToken", DataFetcher { env -> createAccessToken(login, env).toCompletionStage() })
        wiring.dataFetcher("deleteAccessToken", DataFetcher { env -> deleteAccessToken(login, env).toCompletionStage() })
    }

    private val createComponentFetcher = forAdmin { env ->
        toResult(service.create(typeOf(env), configOf(env))) { result("ok", id = it) }
    }
    private val updateComponentFetcher = forAdmin { env ->
        if (isServer(env)) updateServer(env)
        else toResult(service.update(typeOf(env), idOf(env), configOf(env)).map(true)) { result("ok") }
    }
    private val deleteComponentFetcher = forAdmin { env ->
        if (isServer(env)) refuseStop() else toResult(service.delete(typeOf(env), idOf(env)).map(true)) { result("ok") }
    }
    private val enableComponentFetcher = forAdmin { env -> toResult(service.enable(typeOf(env), idOf(env)).map(true)) { result("ok") } }
    private val disableComponentFetcher = forAdmin { env ->
        if (isServer(env)) refuseStop() else toResult(service.disable(typeOf(env), idOf(env)).map(true)) { result("ok") }
    }
    private val writeConfigurationToFile = forAdmin { toResult(service.save()) { result(it) } }

    private fun isServer(env: DataFetchingEnvironment) = server != null && server.getComponentType() == typeOf(env) && server.getComponentId() == idOf(env)

    private fun refuseStop() = Future.succeededFuture(
        result("This server provides the page, so it can't be disabled or deleted here", ComponentException.Error.NotAllowed.code)
    )

    /** The answer must be sent before the server stops. Most mistakes are found before, then it goes on and the answer has the error. */
    private fun updateServer(env: DataFetchingEnvironment): Future<Map<String, Any?>> {
        val isEnabled = try { JsonObject(configOf(env)).getValue("Enabled") } catch (e: Exception) { null } // the service refuses a wrong text
        if (isEnabled == false) return refuseStop()
        val answer = Promise.promise<Map<String, Any?>>()
        val sent = Promise.promise<Void>()
        routingContext(env)?.addEndHandler { sent.tryComplete() }
        val update = service.update(typeOf(env), idOf(env), configOf(env)) {
            answer.complete(result("The server is started again with the new configuration", restart = true))
            // The same request can have further operations, which could wait for this one
            sent.future().timeout(ANSWER_TIME, TimeUnit.SECONDS).otherwiseEmpty()
        }
        toResult(update.map(true)) { result("ok") }.onSuccess {
            if (!answer.tryComplete(it)) service.setServerUpdate(idOf(env), if (it["ok"] == true) null else "${it["message"]}")
        }
        return answer.future()
    }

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

        val runtimeWiring = RuntimeWiring.newRuntimeWiring()
            .type(
                TypeRuntimeWiring.newTypeWiring("Query")
                    .dataFetcher("getComponents", getComponentsFetcher)
                    .dataFetcher("getMessages", getMessagesFetcher)
                    .dataFetcher("hasUnsavedChanges", forAdmin { Future.succeededFuture(service.hasUnsavedChanges()) })
                    .dataFetcher("pageServer", forAdmin { Future.succeededFuture(server?.getComponentId()) })
                    .dataFetcher("pageServerUpdate", forAdmin {
                        Future.succeededFuture(server?.let { service.getServerUpdate(it.getComponentId()) }?.let { mapOf("number" to it.number, "error" to it.error) })
                    })
            )
            .type(
                TypeRuntimeWiring.newTypeWiring("Mutation")
                    .dataFetcher("createComponent", createComponentFetcher)
                    .dataFetcher("updateComponent", updateComponentFetcher)
                    .dataFetcher("deleteComponent", deleteComponentFetcher)
                    .dataFetcher("enableComponent", enableComponentFetcher)
                    .dataFetcher("disableComponent", disableComponentFetcher)
                    .dataFetcher("writeConfigurationToFile", writeConfigurationToFile)
                    .also { if (login != null) addLogin(it, login) }
            )
            .type(TypeRuntimeWiring.newTypeWiring("Component").typeResolver(componentTypeResolver))
            .type(TypeRuntimeWiring.newTypeWiring("ServerComponent").dataFetcher("messages", getMessagesFetcher))
            .type(TypeRuntimeWiring.newTypeWiring("DriverComponent").dataFetcher("messages", getMessagesFetcher))
            .type(TypeRuntimeWiring.newTypeWiring("LoggerComponent").dataFetcher("messages", getMessagesFetcher))
        return Pair(schema, runtimeWiring)
    }
}
