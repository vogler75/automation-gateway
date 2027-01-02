package at.rocworks.gateway.core.dashboard

import io.vertx.core.json.JsonObject
import io.vertx.ext.web.Router
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

/**
 * The web page of a GraphQL server with its queries. The queries are also there if the page is disabled, but without a history.
 * @param hasConfiguration True if the page can change the configuration, see [DashboardConfigRoutes]
 */
class Dashboard(config: JsonObject, logger: Logger, val hasConfiguration: Boolean) {
    private val routes = if (config.getBoolean("DashboardEnabled", true)) DashboardRoutes(config.getBoolean("AuthEnabled", true), hasConfiguration) else null
    private val sampler = if (routes != null) DashboardSampler(logger) else null

    // Not the workers of Vert.x, they can all be busy with drivers that can't connect
    private val executor = ThreadPoolExecutor(2, 2, 10, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        Thread(task, "dashboard-query").also { it.isDaemon = true }
    }.also { it.allowCoreThreadTimeOut(true) }

    val queries = DashboardQueries(executor, sampler)

    fun addRoutes(router: Router) {
        routes?.addTo(router)
    }

    fun start() {
        sampler?.start()
    }

    fun stop() {
        sampler?.stop()
        executor.shutdown()
    }
}
