package at.rocworks.gateway.core.data

import io.vertx.core.eventbus.Message

/**
 * Leaves out the values that a subscriber does not need: last values, if it got a live value of the same topic while it
 * waited for the answer of the driver, and restored values, if it has not got them as uncertain before.
 * Everything here has to run on the context of the subscriber.
 */
class LastValueFilter {
    private var requests = 0
    private var received = HashSet<Topic>()
    private val uncertain = HashSet<Topic>()

    /** To be called for each message. Returns false if the subscriber does not need it. */
    fun received(message: Message<DataPoint>): Boolean {
        val topic = message.body().topic
        val wasUncertain = uncertain.isNotEmpty() && uncertain.remove(topic)
        if (EventBus.isRestored(message) && !wasUncertain) return false
        if (requests > 0) received.add(topic)
        return true
    }

    internal fun requested() {
        requests++
    }

    internal fun answered(values: List<DataPoint>): List<DataPoint> {
        val result = values.filter { it.topic !in received }
        result.forEach { if (it.value.statusCode == TopicStatus.LAST_USABLE) uncertain.add(it.topic) else uncertain.remove(it.topic) }
        if (--requests == 0) received = HashSet()
        return result
    }
}
