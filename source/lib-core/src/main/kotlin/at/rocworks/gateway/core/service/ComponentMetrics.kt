package at.rocworks.gateway.core.service

import at.rocworks.gateway.core.logger.ILoggerQueue
import java.util.concurrent.atomic.AtomicLong

/** The numbers of a driver or logger. The counters only grow, also when the component is stopped and started again. */
class ComponentMetrics {
    /** Driver: values received from the device or broker. Logger: values received from the drivers. */
    val valuesIn = AtomicLong()

    /** Values written to the device or destination */
    val valuesOut = AtomicLong()

    /** Values of a logger that are never written */
    val valuesLost = AtomicLong()

    /** Driver: values that were not written. Logger: failed attempts to write, which can have many values. */
    val writeFailures = AtomicLong()

    /** Every failed attempt counts for each of its topics */
    val subscriptionFailures = AtomicLong()

    /** Null for components that don't have them */
    @Volatile var subscribedTopics: (() -> Int)? = null
    @Volatile var queue: ILoggerQueue? = null

    /** The same one for all that continue each other */
    @Volatile internal var origin = this
        private set

    internal fun continueFrom(previous: ComponentMetrics) {
        valuesIn.addAndGet(previous.valuesIn.get())
        valuesOut.addAndGet(previous.valuesOut.get())
        valuesLost.addAndGet(previous.valuesLost.get())
        writeFailures.addAndGet(previous.writeFailures.get())
        subscriptionFailures.addAndGet(previous.subscriptionFailures.get())
        origin = previous.origin
    }
}
