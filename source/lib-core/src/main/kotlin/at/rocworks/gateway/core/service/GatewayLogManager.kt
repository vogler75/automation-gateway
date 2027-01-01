package at.rocworks.gateway.core.service

import java.util.logging.LogManager

/**
 * The JVM removes all log handlers as soon as the process ends, while the gateway is still stopping its components.
 * This one keeps them until the gateway is done. It has to be set before the first logger is used, see [CLASS_NAME].
 */
class GatewayLogManager : LogManager() {
    override fun reset() {
        if (users == 0) super.reset()
    }

    companion object {
        /** For the system property java.util.logging.manager. A constant, because it must not load this class. */
        const val CLASS_NAME = "at.rocworks.gateway.core.service.GatewayLogManager"

        @Volatile private var users = 0

        @Synchronized
        fun keepHandlers() {
            users++
        }

        @Synchronized
        fun releaseHandlers() {
            users--
        }
    }
}
