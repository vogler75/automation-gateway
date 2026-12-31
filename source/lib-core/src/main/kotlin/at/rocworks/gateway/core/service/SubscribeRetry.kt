package at.rocworks.gateway.core.service

import at.rocworks.gateway.core.data.Topic
import java.util.logging.Logger

/** The delays in milliseconds between the attempts to subscribe to a topic. */
class SubscribeRetry(val first: Long = 5_000, private val max: Long = 60_000) {
    fun next(delay: Long) = (delay * 2).coerceAtMost(max)

    companion object {
        private const val MAX_NAMES = 10

        /** Thousands of topics can fail at once, so only some of them are named. */
        fun describe(topics: List<String>): String =
            "[${topics.size}] " + topics.take(MAX_NAMES).joinToString(", ") +
                    if (topics.size > MAX_NAMES) " and [${topics.size - MAX_NAMES}] more" else ""

        fun logFailed(logger: Logger, topics: List<Pair<Topic, String>>) {
            if (topics.isEmpty()) return
            logger.warning("Can't subscribe, try again until it works: " + describe(topics.map { (topic, error) -> "[${topic.topicName}] ($error)" }))
            topics.drop(MAX_NAMES).forEach { (topic, error) -> logger.fine { "Can't subscribe to [${topic.topicName}] ($error)" } }
        }

        fun logRecovered(logger: Logger, topics: List<Topic>) {
            if (topics.isEmpty()) return
            logger.info("Subscription works again: " + describe(topics.map { "[${it.topicName}]" }))
            topics.drop(MAX_NAMES).forEach { logger.fine { "Subscription of [${it.topicName}] works again" } }
        }
    }
}
