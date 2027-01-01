package at.rocworks.gateway.core.driver

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicStatus

/**
 * The last value of each resolved topic, only for topics that have clients. Thread safe.
 *
 * Publishing and reading exclude each other. So a client that gets its answer in [read] receives every newer value
 * after it, and every older one before it.
 *
 * [isCurrent] tells if the values are still right. Nobody knows that without a connection, then good values are
 * given out as uncertain.
 */
class LastValueStore(private val isCurrent: () -> Boolean) {
    private class Values {
        val last = LinkedHashMap<Topic, DataPoint>()
        val uncertain = HashSet<Topic>() // given out with another status

        fun clear() {
            last.clear()
            uncertain.clear()
        }
    }

    private val topics = HashMap<String, Values>() // by the name of the subscribed topic

    @Synchronized
    fun add(topicName: String) {
        topics.getOrPut(topicName) { Values() }
    }

    @Synchronized
    fun remove(topicName: String) {
        topics.remove(topicName)
    }

    /** Forgets the values, but not the topics. */
    @Synchronized
    fun clear() = topics.values.forEach { it.clear() }

    @Synchronized
    fun publish(value: DataPoint, publish: (DataPoint) -> Unit) {
        topics[value.topic.topicName]?.let {
            it.last[value.topic] = value
            if (it.uncertain.isNotEmpty()) it.uncertain.remove(value.topic)
        }
        publish(value)
    }

    /** The device has reported a new status without a value. With a good status the value is empty now. */
    @Synchronized
    fun changeStatus(topic: Topic, status: String) {
        val values = topics[topic.topicName] ?: return
        val last = values.last[topic] ?: return
        val value = last.value.copy(statusCode = status)
        if (value.isStatusGood()) values.last.remove(topic) else values.last[topic] = last.copy(value = value)
    }

    @Synchronized
    fun read(topicName: String, answer: (List<DataPoint>) -> Unit) {
        val values = topics[topicName] ?: return answer(emptyList())
        if (isCurrent()) return answer(values.last.values.toList())
        answer(values.last.values.map {
            if (!it.value.isStatusGood()) return@map it
            values.uncertain.add(it.topic)
            it.copy(value = it.value.copy(statusCode = TopicStatus.LAST_USABLE))
        })
    }

    /** Publishes the values that were given out as uncertain, when they are current again. */
    @Synchronized
    fun restore(publish: (DataPoint) -> Unit) {
        if (!isCurrent()) return
        topics.values.filter { it.uncertain.isNotEmpty() }.forEach { values ->
            values.uncertain.mapNotNull(values.last::get).forEach(publish)
            values.uncertain.clear()
        }
    }
}
