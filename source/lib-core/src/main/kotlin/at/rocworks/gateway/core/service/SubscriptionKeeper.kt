package at.rocworks.gateway.core.service

import at.rocworks.gateway.core.data.EventBus
import at.rocworks.gateway.core.data.Topic
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.eventbus.MessageConsumer
import io.vertx.core.eventbus.ReplyException
import io.vertx.core.eventbus.ReplyFailure
import java.util.logging.Logger

/**
 * Subscribes the topics of a client again when their driver was started again, because the new one does not know the
 * clients of the old one. Topics that fail are tried again until they work, the client leaves or the driver is gone.
 *
 * The client must keep its consumers. So it gets every value of the new driver, and no last values are needed.
 */
class SubscriptionKeeper(
    private val vertx: Vertx,
    private val logger: Logger,
    private val clientId: String,
    private val retry: SubscribeRetry = SubscribeRetry()
) {
    private class Subscription(val topic: Topic, val result: Future<*>) {
        var attempt = 0 // answers and retries of older attempts are ignored
        var failed = false // was logged
    }

    private val eventBus = EventBus(logger)
    private val subscriptions = HashMap<String, Subscription>() // by topic name
    private var attempts = 0
    private var consumer: MessageConsumer<*>? = null
    private var closed = false

    /** [result] is the one of the first request. The topic is removed if it fails. */
    @Synchronized
    fun add(topic: Topic, result: Future<*>) {
        if (closed) return
        if (consumer == null) consumer = ServiceHandler.onServiceUp(vertx, ::driverStarted)
        val subscription = Subscription(topic, result)
        subscriptions[topic.topicName] = subscription
        result.onFailure { remove(subscription) }
    }

    /** To be called before the driver gets the request to unsubscribe. */
    @Synchronized
    fun remove(topicName: String) {
        subscriptions.remove(topicName)
    }

    @Synchronized
    private fun remove(subscription: Subscription) {
        subscriptions.remove(subscription.topic.topicName, subscription)
    }

    /** To be called before the driver gets the request to unsubscribe. */
    @Synchronized
    fun close() {
        closed = true
        consumer?.unregister()
        subscriptions.clear()
    }

    @Synchronized
    private fun driverStarted(type: String, name: String) {
        val (subscribed, pending) = subscriptions.values
            .filter { it.topic.systemType.name == type && it.topic.systemName == name }
            .partition { it.result.isComplete }
        subscribe(subscribed, retry.first)
        // The answer can still come from the old driver
        pending.forEach { subscription -> subscription.result.onSuccess { subscribe(listOf(subscription), retry.first) } }
    }

    private fun isCurrent(subscription: Subscription) = subscriptions[subscription.topic.topicName] === subscription

    @Synchronized
    private fun subscribe(list: List<Subscription>, delay: Long) {
        val current = list.filter(::isCurrent)
        if (current.isEmpty()) return
        val attempt = ++attempts
        val requests = current.map {
            it.attempt = attempt
            eventBus.requestSubscribeTopic(vertx, clientId, it.topic)
        }
        Future.join(requests).onComplete { subscribed(current.zip(requests), attempt, delay) }
    }

    @Synchronized
    private fun subscribed(results: List<Pair<Subscription, Future<*>>>, attempt: Int, delay: Long) {
        val (succeeded, failed) = results.filter { it.first.attempt == attempt && isCurrent(it.first) }.partition { it.second.succeeded() }
        val recovered = succeeded.map { it.first }.filter { it.failed }
        recovered.forEach { it.failed = false }
        SubscribeRetry.logRecovered(logger, recovered.map { it.topic })

        // A driver that is gone comes up again
        val retries = failed.filter { (it.second.cause() as? ReplyException)?.failureType() != ReplyFailure.NO_HANDLERS }
        SubscribeRetry.logFailed(logger, retries.filter { !it.first.failed }.map { Pair(it.first.topic, it.second.cause().message ?: "") })
        retries.forEach { it.first.failed = true }
        if (retries.isNotEmpty()) vertx.setTimer(delay) { retry(retries.map { it.first }, attempt, retry.next(delay)) }
    }

    @Synchronized
    private fun retry(list: List<Subscription>, attempt: Int, delay: Long) = subscribe(list.filter { it.attempt == attempt }, delay)
}
