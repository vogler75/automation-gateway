package at.rocworks.gateway.core.driver

import at.rocworks.gateway.core.data.Topic
import io.vertx.core.Promise
import java.util.concurrent.atomic.AtomicInteger

/** The subscribed topics of a driver with their clients. Not thread safe except [activeCount] and [lastValues], use it only on the context of the driver. */
class Registry(val lastValues: LastValueStore) {
    enum class State {
        Idle, // not subscribed, because the last attempt failed
        Pending,
        Active
    }

    inner class Subscription(val topic: Topic) {
        var state = State.Idle
            set(value) {
                if (contains(this)) activeCount.addAndGet(countOf(value) - countOf(field))
                field = value
            }
        var attempt = 0 // results and retries of older attempts are ignored
        var failed = false // was logged
        var error = ""

        /** Clients that keep the topic, also while it doesn't work after a reconnect. */
        val clients = HashSet<String>()

        /** The ones that want to have the values that were missed during a connection loss. */
        val loggers = HashSet<String>()

        /** Clients that wait for the result of the pending attempt. */
        val waiting = LinkedHashMap<String, Promise<Void>>()

        var items: List<MonitoredItem> = emptyList()

        fun isUnused() = clients.isEmpty() && waiting.isEmpty()
    }

    private val subscriptions = LinkedHashMap<String, Subscription>() // by topic name

    /** The number of topics that are subscribed */
    val activeCount = AtomicInteger()

    private fun countOf(state: State) = if (state == State.Active) 1 else 0

    fun getOrAdd(topic: Topic): Subscription = subscriptions.getOrPut(topic.topicName) {
        lastValues.add(topic.topicName)
        Subscription(topic)
    }

    fun get(topic: Topic): Subscription? = subscriptions[topic.topicName]

    fun getAll(): List<Subscription> = subscriptions.values.toList()

    fun contains(subscription: Subscription) = subscriptions[subscription.topic.topicName] === subscription

    fun remove(subscription: Subscription) {
        if (!subscriptions.remove(subscription.topic.topicName, subscription)) return
        activeCount.addAndGet(-countOf(subscription.state))
        lastValues.remove(subscription.topic.topicName)
    }
}
