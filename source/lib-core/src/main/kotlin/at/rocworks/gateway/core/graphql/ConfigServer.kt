package at.rocworks.gateway.core.graphql

import at.rocworks.gateway.core.auth.isFromOtherSite
import at.rocworks.gateway.core.config.ConfigLogin
import at.rocworks.gateway.core.config.ConfigService
import at.rocworks.gateway.core.dashboard.ComponentEndpoint
import at.rocworks.gateway.core.service.ComponentHandler
import at.rocworks.gateway.core.service.ComponentLogger
import graphql.GraphQL
import io.vertx.core.AbstractVerticle
import io.vertx.core.Promise
import io.vertx.ext.web.Router
import io.vertx.ext.web.RoutingContext
import io.vertx.ext.web.handler.BodyHandler
import io.vertx.ext.web.handler.graphql.GraphQLHandler
import java.util.concurrent.Callable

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
        const val MAX_BODY_SIZE = 5L * 1024 * 1024
    }

    override fun start(startPromise: Promise<Void>) {
        vertx.executeBlocking(Callable {
            listener = ComponentHandler.reservePort("the configuration API", host, port)
            ConfigSchema(service, login).createGraphQL()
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
        login.isAdmin(ConfigSchema.withoutPrefix(token)).onComplete {
            if (it.result() == true) ConfigSchema.setAdmin(context)
            context.next()
        }
    }
}
