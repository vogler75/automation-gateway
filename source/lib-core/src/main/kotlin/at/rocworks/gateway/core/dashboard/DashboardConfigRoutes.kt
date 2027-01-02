package at.rocworks.gateway.core.dashboard

import at.rocworks.gateway.core.auth.AuthService
import at.rocworks.gateway.core.auth.JWTAuthHandler
import at.rocworks.gateway.core.auth.isFromOtherSite
import at.rocworks.gateway.core.config.ConfigJsonSchema
import at.rocworks.gateway.core.config.ConfigService
import at.rocworks.gateway.core.graphql.ConfigSchema
import at.rocworks.gateway.core.graphql.ConfigServer
import at.rocworks.gateway.core.service.Component
import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonObject
import io.vertx.ext.web.Router
import io.vertx.ext.web.RoutingContext
import io.vertx.ext.web.handler.BodyHandler
import io.vertx.ext.web.handler.graphql.GraphQLHandler

/** Lets the administrators of the dashboard change the configuration, with the GraphQL schema of the configuration API. */
class DashboardConfigRoutes(private val server: Component, private val authService: AuthService) {
    companion object {
        private const val PATH = "/ui/config"
        private const val SCHEMA_PATH = "$PATH/schema.json"
    }

    // Created with the first request, the service does not exist before all components are created
    private var graphql: GraphQLHandler? = null
    private var forms: Buffer? = null

    /** Must be called before the router gets a handler for the body of all requests, because here the limit is smaller. */
    fun addTo(router: Router) {
        router.post(PATH).handler { context ->
            val type = context.request().getHeader("Content-Type")?.substringBefore(';')?.trim()
            if (checkOrigin(context)) {
                if (type.equals("application/json", ignoreCase = true)) context.next()
                else fail(context, 415, "Unsupported Media Type", "The content type must be application/json")
            }
        }
        router.post(PATH).handler(BodyHandler.create(false).setBodyLimit(ConfigServer.MAX_BODY_SIZE))
        router.get(SCHEMA_PATH).handler { if (checkOrigin(it)) it.next() }
        listOf(router.post(PATH), router.get(SCHEMA_PATH)).forEach { it.handler(JWTAuthHandler(authService)).handler(::checkRole) }

        router.post(PATH).handler { context ->
            withService(context) { service ->
                ConfigSchema.setAdmin(context)
                (graphql ?: GraphQLHandler.create(ConfigSchema(service, null, server).createGraphQL()).also { graphql = it }).handle(context)
            }
        }
        router.get(SCHEMA_PATH).handler { context ->
            withService(context) { service ->
                val result = forms ?: ConfigJsonSchema.describe(service.types)?.toBuffer()?.also { forms = it }
                if (result != null) context.response().putHeader("Content-Type", "application/json").end(result)
                else fail(context, 404, "Not Found", "This build of the gateway has no description of the configuration")
            }
        }
    }

    private fun checkOrigin(context: RoutingContext): Boolean {
        context.response().putHeader("Cache-Control", "no-store").putHeader("X-Content-Type-Options", "nosniff")
        return !context.request().isFromOtherSite().also { if (it) fail(context, 403, "Forbidden", "Requests from other web sites are not allowed") }
    }

    private fun checkRole(context: RoutingContext) {
        if (authService.hasRole(JWTAuthHandler.requireUserContext(context), "admin")) context.next()
        else fail(context, 403, "Forbidden", "Only an administrator can see and change the configuration")
    }

    private fun withService(context: RoutingContext, handler: (ConfigService) -> Unit) {
        val service = server.handler?.configService
        if (service != null) handler(service) else fail(context, 503, "Service Unavailable", "The gateway is still starting")
    }

    private fun fail(context: RoutingContext, status: Int, error: String, message: String) {
        context.response().setStatusCode(status).putHeader("Content-Type", "application/json")
            .end(JsonObject().put("error", error).put("message", message).encode())
    }
}
