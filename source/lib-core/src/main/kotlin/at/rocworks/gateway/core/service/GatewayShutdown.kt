package at.rocworks.gateway.core.service

import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.internal.VertxInternal
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.logging.LogManager
import java.util.logging.Logger

/**
 * Stops the gateway when the process ends, for example because of SIGTERM or SIGINT. The times are the milliseconds
 * that each step can take. All together must be less than the 10 seconds after which Docker kills the process.
 */
class GatewayShutdown(
    private val vertx: Vertx,
    private val driverTime: Long = 1500,
    private val loggerTime: Long = 5500, // a logger needs up to 5 seconds to stop its writer
    private val serverTime: Long = 500,
    private val vertxTime: Long = 500
) {
    private val logger = Logger.getLogger(javaClass.simpleName)

    /** Null as long as the configuration is not loaded */
    @Volatile var componentHandler: ComponentHandler? = null

    @Volatile var isRunning = false
        private set

    private val hook = Thread({
        run()
        GatewayLogManager.releaseHandlers()
        LogManager.getLogManager().reset() // closes the log files
    }, "gateway-shutdown")

    /** Runs the shutdown at the end of the process, unless Vert.x is closed before. */
    fun register() {
        Runtime.getRuntime().addShutdownHook(hook)
        GatewayLogManager.keepHandlers()
        // A verticle would not always be informed when Vert.x is closed while it is still starting
        (vertx as VertxInternal).addCloseHook {
            unregister()
            it.succeed()
        }
    }

    private fun unregister() {
        if (isRunning) return
        try {
            if (Runtime.getRuntime().removeShutdownHook(hook)) GatewayLogManager.releaseHandlers()
        } catch (e: IllegalStateException) {
            logger.fine { "The process is ending already" }
        }
    }

    fun run() {
        isRunning = true
        val start = System.nanoTime()
        logger.info("Stopping the gateway...")
        val handler = componentHandler
        handler?.let {
            // Without new values the loggers can write what they have
            await("drivers", driverTime, it.stopComponents(Component.ComponentGroup.Driver))
            await("loggers", loggerTime, it.stopComponents(Component.ComponentGroup.Logger))
            await("servers", serverTime, it.stopComponents(Component.ComponentGroup.Server))
        }
        // Vert.x would close the connections of the others and interrupt their threads, that only leads to more errors
        if (handler == null || handler.isStopped()) await("remaining services", vertxTime, vertx.close())
        logger.info("Gateway stopped after [${(System.nanoTime() - start) / 1_000_000}] ms")
    }

    private fun await(what: String, time: Long, stopped: Future<*>) {
        try {
            stopped.toCompletionStage().toCompletableFuture().get(time, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            logger.warning("The $what did not stop within [$time] ms, continue without them")
        } catch (e: Exception) {
            logger.warning("Error stopping the $what [${e.cause ?: e}]")
        }
    }
}
