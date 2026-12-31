package at.rocworks.gateway.core.logger

import java.util.logging.Logger

/** Every value can have the same problem, so only the first messages of an interval are logged, and the number of the others. */
class LimitedLog(private val logger: Logger, private val summary: String, private val limit: Int) {
    private val interval = 60_000_000_000L
    private var start = System.nanoTime()
    private var shown = 0
    private var hidden = 0

    @Synchronized
    fun add(message: () -> String) {
        flushAfterInterval()
        if (shown == 0) start = System.nanoTime()
        if (shown < limit) {
            shown++
            logger.warning(message())
        } else {
            hidden++
        }
    }

    @Synchronized
    fun flushAfterInterval() {
        if (shown > 0 && System.nanoTime() - start >= interval) flush()
    }

    @Synchronized
    fun flush() {
        if (hidden > 0) logger.warning("[$hidden] more $summary")
        shown = 0
        hidden = 0
    }
}
