package at.rocworks.gateway.core.service

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.EventBus
import at.rocworks.gateway.core.data.LastValueFilter
import at.rocworks.gateway.core.data.Topic
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.eventbus.MessageConsumer
import io.vertx.core.eventbus.ReplyException
import io.vertx.core.eventbus.ReplyFailure
import io.vertx.servicediscovery.Status
import java.util.logging.Logger

/**
 * Subscribes to the configured topics of a component. This is done each time a driver comes up. Topics that fail
 * are tried again until they work, the component stops or the driver is gone.
 * With [lastValues] the component also gets the values that the driver has received before.
 * With [missedValues] it is a logger that also takes the values that the driver has missed.
 */
class TopicSubscriber(
    private val vertx: Vertx,
    private val logger: Logger,
    private val clientId: String,
    topics: List<Topic>,
    private val retry: SubscribeRetry,
    private val onFailed: (Int) -> Unit = {},
    private val lastValues: Boolean = false,
    private val missedValues: Boolean = false,
    private val onMessage: (DataPoint) -> Unit
) {
    private class Subscription(val topic: Topic) {
        val filter = LastValueFilter()
        var consumer: MessageConsumer<DataPoint>? = null // stays registered, so there is never a second one
        var attempt = 0 // answers and retries of older attempts are ignored
        var requested = false // the driver can know this client
        var failed = false // was logged
        var complete = false // has the last values, from then on every value arrives by the consumer
    }

    private val eventBus = EventBus(logger)
    private val context = vertx.getOrCreateContext()
    private val subscriptions = topics.distinctBy { it.topicName }.map(::Subscription)
    private var attempts = 0
    @Volatile private var stopped = false

    private var serviceHandler: ServiceHandler? = null

    @Synchronized
    fun start() {
        if (stopped) return
        val handler = ServiceHandler(vertx, logger).also { serviceHandler = it }
        subscriptions.groupBy { Pair(it.topic.systemType.name, it.topic.systemName) }.forEach { (driver, list) ->
            handler.observeService(driver.first, driver.second) { service ->
                logger.info("Service [${service.name}] changed status [${service.status}]")
                if (service.status == Status.UP) context.runOnContext { subscribe(list, retry.first) }
            }
        }
    }

    @Synchronized
    fun stop() {
        if (stopped) return
        stopped = true
        serviceHandler?.close()
        subscriptions.forEach { it.consumer?.unregister() }
        val topics = subscriptions.filter { it.requested }.map { it.topic }
        eventBus.requestUnsubscribeTopics(vertx, clientId, topics) { _, _ -> }
    }

    @Synchronized
    private fun subscribe(list: List<Subscription>, delay: Long) {
        if (stopped || list.isEmpty()) return
        val attempt = ++attempts
        val requests = list.map {
            it.attempt = attempt
            it.requested = true
            if (it.consumer == null) it.consumer = vertx.eventBus().consumer(it.topic.topicName) { message ->
                if (it.filter.received(message) && !stopped) onMessage(message.body())
            }
            eventBus.requestSubscribeTopic(vertx, clientId, it.topic, it.filter.takeIf { _ -> lastValues && !it.complete }, missedValues).onSuccess { values ->
                it.complete = true
                values.forEach { value -> if (!stopped) onMessage(value) }
            }
        }
        Future.join(requests).onComplete {
            context.runOnContext { subscribed(list.zip(requests).filter { it.first.attempt == attempt }, attempt, delay) }
        }
    }

    @Synchronized
    private fun subscribed(results: List<Pair<Subscription, Future<*>>>, attempt: Int, delay: Long) {
        if (stopped) return
        val (succeeded, failed) = results.partition { it.second.succeeded() }
        val recovered = succeeded.map { it.first }.filter { it.failed }
        recovered.forEach { it.failed = false }
        SubscribeRetry.logRecovered(logger, recovered.map { it.topic })
        if (failed.isNotEmpty()) onFailed(failed.size)

        // Without an answer in time the driver can still be working on the request, the next one then waits for its result
        failed.forEach { (subscription, result) -> subscription.requested = failureType(result) == ReplyFailure.TIMEOUT }

        // A driver that is gone comes up again with a new status
        val retries = failed.filter { failureType(it.second) != ReplyFailure.NO_HANDLERS }
        SubscribeRetry.logFailed(logger, retries.filter { !it.first.failed }.map { Pair(it.first.topic, it.second.cause().message ?: "") })
        retries.forEach { it.first.failed = true }
        if (retries.isNotEmpty()) vertx.setTimer(delay) {
            retry(retries.map { it.first }, attempt, retry.next(delay))
        }
    }

    @Synchronized
    private fun retry(list: List<Subscription>, attempt: Int, delay: Long) = subscribe(list.filter { it.attempt == attempt }, delay)

    private fun failureType(result: Future<*>) = (result.cause() as? ReplyException)?.failureType()
}
