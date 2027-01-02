package at.rocworks.gateway.core.dashboard

import io.vertx.core.http.HttpMethod
import io.vertx.core.json.JsonObject
import io.vertx.ext.web.Router
import io.vertx.ext.web.RoutingContext

/** Serves the page. It is public and contains nothing confidential, all data comes from the GraphQL queries. */
class DashboardRoutes(private val authEnabled: Boolean, private val hasConfiguration: Boolean) {
    companion object {
        private const val PATH = "/ui/"
        private const val CONTENT_SECURITY_POLICY =
            "default-src 'self'; object-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"
    }

    fun addTo(router: Router) {
        get(router, "/", ::redirect)
        get(router, "$PATH*") { context -> // matches also without the slash at the end
            val path = context.request().path()!!
            if (path.startsWith(PATH)) send(context, path.removePrefix(PATH)) else redirect(context)
        }
    }

    /** Relative, so that it also works behind a proxy that adds a path. */
    private fun redirect(context: RoutingContext) {
        context.response().setStatusCode(302).putHeader("Location", PATH.removePrefix("/")).end()
    }

    private fun get(router: Router, path: String, handler: (RoutingContext) -> Unit) {
        router.route(path).method(HttpMethod.GET).method(HttpMethod.HEAD).handler { context ->
            context.response()
                .putHeader("Content-Security-Policy", CONTENT_SECURITY_POLICY)
                .putHeader("X-Content-Type-Options", "nosniff")
                .putHeader("Referrer-Policy", "no-referrer")
                .putHeader("Cache-Control", "no-cache")
            handler(context)
        }
    }

    private fun send(context: RoutingContext, name: String) {
        val response = context.response()
        if (name == "info.json") {
            response.putHeader("Content-Type", "application/json").end(JsonObject().put("authEnabled", authEnabled).put("configuration", hasConfiguration).encode())
            return
        }
        val file = DashboardFiles.get(name.ifEmpty { DashboardFiles.INDEX })
        if (file == null) {
            response.setStatusCode(404).putHeader("Content-Type", "text/plain").end("Not found")
            return
        }
        response.putHeader("ETag", file.eTag)
        val known = context.request().getHeader("If-None-Match")?.split(",")?.map { it.trim().removePrefix("W/") }.orEmpty()
        if (file.eTag in known || "*" in known) response.setStatusCode(304).end()
        else response.putHeader("Content-Type", file.contentType).putHeader("Content-Length", "${file.content.length()}").end(file.content)
    }
}
