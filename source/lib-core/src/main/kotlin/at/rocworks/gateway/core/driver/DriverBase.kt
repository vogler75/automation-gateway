package at.rocworks.gateway.core.driver

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.EventBus
import at.rocworks.gateway.core.data.LastValues
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.ComponentLogger
import at.rocworks.gateway.core.service.ComponentMetrics
import at.rocworks.gateway.core.service.ConnectionStatus
import at.rocworks.gateway.core.service.ServiceHandler
import at.rocworks.gateway.core.service.SubscribeRetry

import io.vertx.core.*
import io.vertx.core.eventbus.MessageConsumer
import io.vertx.core.buffer.Buffer
import io.vertx.core.eventbus.Message
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.servicediscovery.Record

import java.lang.Exception

import java.util.ArrayList
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.function.Consumer
import java.util.logging.Logger

abstract class DriverBase(config: JsonObject) : Component(config) {
    protected abstract fun getType(): Topic.SystemType

    protected val id: String = config.getString("Id", "")

    private fun getUri() = "${getType().name}/$id"

    protected val logger: Logger =  ComponentLogger.getLogger(this::class.java.simpleName, id)
    protected val eventBus = EventBus(logger)

    private val subscribeOnStartup: List<String> =
        config.getJsonArray("SubscribeOnStartup", JsonArray()).filterIsInstance<String>().toList()

    private var messageHandlers: List<MessageConsumer<*>> = ArrayList()

    private val registry = Registry(LastValueStore { areValuesCurrent() })

    /** The driver has to report each change of its connection here. */
    final override val connectionStatus = ConnectionStatus(config, ::restoreLastValues)
    final override val metrics = ComponentMetrics().also { it.subscribedTopics = registry.activeCount::get }

    private var attempts = 0
    @Volatile protected var stopped = false
        private set
    @Volatile private var starting: Promise<Void>? = null // waits for the first connection

    internal var subscribeRetry = SubscribeRetry()

    protected abstract fun connect(): Future<Boolean>
    protected abstract fun disconnect(): Future<Boolean>

    override fun getComponentId(): String {
        return id
    }

    override fun getComponentConfig(): JsonObject {
        return this.config
    }

    override fun start(startPromise: Promise<Void>) {
        logger.fine { "Driver start [$id]" }
        super.start()
        stopped = false
        starting = startPromise
        if (isStartCancelled) return cancelStart()
        connectionStatus.started()
        vertx.executeBlocking(Callable {
            try {
                if (stopped) return@Callable
                connect().onComplete { result ->
                    context.runOnContext {
                        if (stopped) return@runOnContext // the start has failed already, or it is a late answer after the stop
                        if (result.succeeded()) {
                            logger.fine { "Connect complete" }
                            connectHandlers()
                            registerService()
                            subscribeOnStartup()
                            if (!startPromise.tryComplete()) unregisterService() // it was cancelled in this moment
                        } else {
                            startFailed(startPromise, result.cause())
                        }
                    }
                }
            } catch (e: Exception) {
                startFailed(startPromise, e)
            }
        })
    }

    private fun startFailed(startPromise: Promise<Void>, error: Throwable) {
        connectionStatus.disconnected(error)
        connectionStatus.stopped()
        startPromise.tryFail(error)
    }

    override fun cancelStart() {
        super.cancelStart()
        val startPromise = starting ?: return // it will see it at its start
        if (startPromise.future().isComplete) return // Vert.x stops it
        stopped = true
        connectionStatus.stopped()
        vertx.executeBlocking(Callable {
            try {
                disconnect() // not waited for, an attempt to connect can take long
            } catch (e: Exception) {
                logger.fine { "Error while the start was cancelled [$e]" }
            }
            startPromise.tryFail("Was stopped before the first connection")
        }, false)
    }

    override fun stop(stopPromise: Promise<Void>) {
        logger.info("Driver stop [$id]")
        super.stop()
        stopped = true
        connectionStatus.stopped()
        // Not ordered, a driver can still be busy with subscriptions
        vertx.executeBlocking(Callable {
            try {
                unregisterService()
                disconnectHandlers()
                disconnect().onSuccess {
                    stopPromise.complete()
                }.onFailure { result: Throwable -> stopPromise.fail(result.message) }
            } catch (e: Exception) {
                stopPromise.fail(e)
            }
        }, false)
    }

    /** To be used for all values that the driver receives. */
    protected fun publishDataPoint(value: DataPoint) {
        metrics.valuesIn.incrementAndGet()
        registry.lastValues.publish(value) { eventBus.publishDataPoint(vertx, it) }
    }

    /** For values that each count on their own, like events. New clients don't get them as the last value. */
    protected fun publishEvent(value: DataPoint) {
        metrics.valuesIn.incrementAndGet()
        eventBus.publishDataPoint(vertx, value)
    }

    /** To be called when the device reports a new status of a topic, but no value. Only new clients see it. */
    protected fun changeLastStatus(topic: Topic, status: String) = registry.lastValues.changeStatus(topic, status)

    /** False as long as the last values can be outdated, because the driver would not notice a change. */
    protected open fun areValuesCurrent(): Boolean = connectionStatus.isConnected

    private fun restoreLastValues() {
        registry.lastValues.restore { eventBus.publishRestoredDataPoint(vertx, it) }
    }

    protected fun countWrite(succeeded: Boolean) {
        (if (succeeded) metrics.valuesOut else metrics.writeFailures).incrementAndGet()
    }

    private var service: Future<Record>? = null

    private fun registerService() {
        val handler = ServiceHandler(vertx, logger).also { it.close() } // it does not observe anything
        service = handler.registerService(getType().name, id, getUri()).onComplete {
            if (it.succeeded()) {
                logger.fine { "Service registered." }
            } else {
                logger.warning("Service registration failed!")
            }
        }
    }

    /** Clients that start later must not find a driver that is gone. */
    private fun unregisterService() {
        val handler = ServiceHandler(vertx, logger).also { it.close() }
        service?.onSuccess(handler::unregisterService)
        service = null
    }

    private fun connectHandlers() {
        logger.finest { "Connect handlers to [${getUri()}]" }
        messageHandlers = listOf<MessageConsumer<JsonObject>>(
            vertx.eventBus().consumer("${getUri()}/ServerInfo") { serverInfoHandler(it) },
            vertx.eventBus().consumer("${getUri()}/Subscribe") { subscribeHandler(it) },
            vertx.eventBus().consumer("${getUri()}/LastValues") { lastValuesHandler(it) },
            vertx.eventBus().consumer("${getUri()}/Unsubscribe") { unsubscribeHandler(it) },
            vertx.eventBus().consumer("${getUri()}/Publish") { publishHandler(it) },
            vertx.eventBus().consumer("${getUri()}/Read") { readHandler(it) },
            vertx.eventBus().consumer("${getUri()}/History") { historyHandler(it) },
            vertx.eventBus().consumer("${getUri()}/Write") { writeHandler(it) },
            vertx.eventBus().consumer("${getUri()}/Browse") { browseHandler(it) },
            vertx.eventBus().consumer("${getUri()}/Schema") { schemaHandler(it) },
            vertx.eventBus().consumer("${getUri()}/Condition") { conditionHandler(it) },
        )
    }

    private fun disconnectHandlers() {
        messageHandlers.forEach(Consumer { h: MessageConsumer<*> -> h.unregister() })
    }

    private fun serverInfoHandler(message: Message<JsonObject>) {
        vertx.executeBlocking(Callable { readServerInfo() }, false).onSuccess {
            message.reply(JsonObject().put("Ok", true).put("Result", it))
        }.onFailure {
            val error = "Reading the server information failed: ${it.message ?: it}"
            logger.warning(error)
            message.reply(JsonObject().put("Ok", false).put("Error", error))
        }
    }

    private fun subscribeHandler(message: Message<JsonObject>) {
        val request = message.body()
        val clientId = request.getString("ClientId")
        val tagTopic = Topic.decodeFromJson(request.getJsonObject("Topic"))
        subscribeTopic(clientId, tagTopic).onComplete { result ->
            if (result.succeeded() && request.getBoolean("MissedValues", false)) registry.get(tagTopic)?.loggers?.add(clientId)
            if (result.succeeded() && request.getBoolean("LastValues", false)) return@onComplete replyLastValues(message, tagTopic)
            val reply = JsonObject().put("Ok", result.succeeded())
            if (result.failed()) reply.put("Error", result.cause().message)
            message.reply(reply)
        }
    }

    /** For clients that are subscribed already. */
    private fun lastValuesHandler(message: Message<JsonObject>) =
        replyLastValues(message, Topic.decodeFromJson(message.body().getJsonObject("Topic")))

    private fun replyLastValues(message: Message<JsonObject>, topic: Topic) = registry.lastValues.read(topic.topicName) { values ->
        message.reply(JsonObject().put("Ok", true).put("LastValues", LastValues(values)))
    }

    /** The clients of the topic that want to have missed values. To be called on the context of the driver. */
    protected fun getLoggers(topic: Topic): List<String> = registry.get(topic)?.let { it.loggers.filter(it.clients::contains) }.orEmpty()

    private fun unsubscribeHandler(message: Message<JsonObject>) {
        val request = message.body()
        val clientId = request.getString("ClientId")
        val tagTopics = if (request.containsKey("Topic")) listOf(Topic.decodeFromJson(request.getJsonObject("Topic")))
        else request.getJsonArray("Topics").map { Topic.decodeFromJson(it as JsonObject) }

        unsubscribeTopics(clientId, tagTopics).onComplete { result: AsyncResult<Boolean> ->
            if (result.cause() != null) result.cause().printStackTrace()
            message.reply(JsonObject().put("Ok", result.succeeded() && result.result()))
        }
    }

    private fun publishHandler(message: Message<JsonObject>) {
        val body = message.body()
        val topic = Topic.decodeFromJson(body.getJsonObject("Topic"))
        try {
            if (body.containsKey("Value")) {
                val value = TopicValue.decodeFromJson(body.getJsonObject("Value"))
                logger.finest { "Publish [$topic] [$value]" }
                publishTopic(topic, value).onComplete { replyPublish(message, it) }
            }
            else if (body.containsKey("Buffer")) {
                val value = body.getBuffer("Buffer")
                logger.finest { "Publish [$topic] [$value]" }
                publishTopic(topic, value).onComplete { replyPublish(message, it) }
            }
        } catch (e: ExecutionException) {
            e.printStackTrace()
            message.reply(JsonObject().put("Ok", false))
        } catch (e: InterruptedException) {
            e.printStackTrace()
            message.reply(JsonObject().put("Ok", false))
        }
    }

    private fun replyPublish(message: Message<JsonObject>, result: AsyncResult<Boolean>) {
        val reply = JsonObject().put("Ok", result.succeeded() && result.result())
        if (result.failed()) {
            if (result.cause() !is WriteException) result.cause().printStackTrace()
            reply.put("Error", result.cause().message)
        }
        message.reply(reply)
    }

    // ---- Subscriptions, everything here runs on the context of the driver ----

    private fun subscribeOnStartup() {
        val subscriptions = subscribeOnStartup
            .map { Topic.parseTopic("${getUri()}/$it") }
            .filter { it.isValid() }
            .map { registry.getOrAdd(it) }
            .onEach { it.clients.add(getUri()) } // can't be the same as the ID of another component
            .distinct()
        requestSubscriptions(subscriptions.filter { it.state == Registry.State.Idle }, subscribeRetry.first)
    }

    /** Fails if the topic can't be subscribed, then the client is not registered. */
    private fun subscribeTopic(clientId: String, topic: Topic): Future<Void> {
        val subscription = registry.getOrAdd(topic)
        logger.finest { "Subscribe [${clientId}] [${topic}] [${subscription.state}]" }
        if (subscription.state == Registry.State.Active) {
            if (!subscription.clients.add(clientId)) logger.fine { "Client [${clientId}] already subscribed to [${topic}]" }
            return Future.succeededFuture()
        }
        val answer = subscription.waiting.getOrPut(clientId) { Promise.promise() }.future()
        if (subscription.state == Registry.State.Idle) requestSubscriptions(listOf(subscription), subscribeRetry.first)
        return answer
    }

    /**
     * To be called by the driver on its context when there is a new connection, everything on the old one is gone.
     * With [valuesFollow] the device sends all values again, then the ones of nodes that don't exist anymore are forgotten.
     */
    protected fun resubscribe(valuesFollow: Boolean = false) {
        if (stopped) return
        if (valuesFollow) registry.lastValues.clear()
        val (unused, subscriptions) = registry.getAll().partition { it.isUnused() }
        unused.forEach(registry::remove)
        if (subscriptions.isNotEmpty()) {
            logger.info("Resubscribe [${subscriptions.size}] topics")
            requestSubscriptions(subscriptions, subscribeRetry.first)
        }
    }

    private fun requestSubscriptions(subscriptions: List<Registry.Subscription>, retryDelay: Long) {
        if (subscriptions.isEmpty()) return
        val attempt = ++attempts
        subscriptions.forEach {
            it.state = Registry.State.Pending
            it.attempt = attempt
            it.items = emptyList()
        }
        val results = try {
            subscribeTopics(subscriptions.map { it.topic })
        } catch (e: Exception) {
            subscriptions.associate { it.topic to Future.failedFuture(e) }
        }
        val futures = subscriptions.map { subscription ->
            val future = results[subscription.topic] ?: Future.failedFuture("no result")
            future.onComplete { context.runOnContext { subscriptionCompleted(subscription, attempt, future) } }
        }
        Future.join(futures).onComplete {
            context.runOnContext { subscriptionsCompleted(subscriptions.filter { it.attempt == attempt }, attempt, retryDelay) }
        }
    }

    private fun subscriptionCompleted(subscription: Registry.Subscription, attempt: Int, result: Future<List<MonitoredItem>>) {
        if (subscription.attempt != attempt) return
        val waiting = subscription.waiting.toMap()
        subscription.waiting.clear()
        if (result.succeeded()) {
            subscription.state = Registry.State.Active
            subscription.items = result.result()
            subscription.clients.addAll(waiting.keys)
            waiting.values.forEach { it.complete() }
        } else {
            metrics.subscriptionFailures.incrementAndGet()
            subscription.state = Registry.State.Idle
            subscription.error = result.cause().message ?: result.cause().toString()
            subscription.clients.removeAll(waiting.keys)
            waiting.values.forEach { it.fail(subscription.error) }
        }
        if (subscription.isUnused()) { // failed, or the clients are gone in the meantime
            registry.remove(subscription)
            if (subscription.items.isNotEmpty()) unsubscribeTopics(listOf(subscription.topic), subscription.items)
        }
    }

    private fun subscriptionsCompleted(subscriptions: List<Registry.Subscription>, attempt: Int, retryDelay: Long) {
        if (stopped) return
        val (failed, others) = subscriptions.filter(registry::contains).partition { it.state == Registry.State.Idle }
        val recovered = others.filter { it.failed }
        recovered.forEach { it.failed = false }
        SubscribeRetry.logRecovered(logger, recovered.map { it.topic })

        SubscribeRetry.logFailed(logger, failed.filter { !it.failed }.map { Pair(it.topic, it.error) })
        failed.forEach { it.failed = true }
        if (failed.isNotEmpty()) vertx.setTimer(retryDelay) {
            // The others were removed, or subscribed again by a new client or connection
            val retries = failed.filter { !stopped && it.attempt == attempt && registry.contains(it) }
            requestSubscriptions(retries, subscribeRetry.next(retryDelay))
        }
    }

    private fun unsubscribeTopics(clientId: String, topics: List<Topic>): Future<Boolean> {
        val unused = ArrayList<Registry.Subscription>()
        topics.forEach { topic ->
            val subscription = registry.get(topic)
            val waiting = subscription?.waiting?.remove(clientId)
            val removed = subscription?.clients?.remove(clientId) == true || waiting != null
            waiting?.fail("Unsubscribed")
            if (subscription == null || !removed) {
                logger.fine { "Client [${clientId}] was not subscribed to [${topic}]" }
            } else if (subscription.isUnused()) {
                logger.info("Client [${clientId}] was last client of [${topic}]")
                // The result of a pending attempt cleans up
                if (subscription.state != Registry.State.Pending) {
                    registry.remove(subscription)
                    if (subscription.items.isNotEmpty()) unused.add(subscription)
                }
            }
        }
        return if (unused.isEmpty()) Future.succeededFuture(true)
        else unsubscribeTopics(unused.map { it.topic }, unused.flatMap { it.items })
    }

    /**
     * Returns a result for each topic. It fails with the reason if nothing of the topic could be subscribed.
     * Called on the context of the driver, which logs the failures and tries again as long as there are clients.
     */
    protected abstract fun subscribeTopics(topics: List<Topic>): Map<Topic, Future<List<MonitoredItem>>>
    protected abstract fun unsubscribeTopics(topics: List<Topic>, items: List<MonitoredItem>): Future<Boolean>

    // MQTT
    protected abstract fun publishTopic(topic: Topic, value: Buffer): Future<Boolean>
    protected abstract fun publishTopic(topic: Topic, value: TopicValue): Future<Boolean>

    // GraphQL
    /** Called on a worker. Throws an exception with the reason if there is no information. */
    protected abstract fun readServerInfo(): JsonObject
    protected abstract fun readHandler(message: Message<JsonObject>)
    protected abstract fun writeHandler(message: Message<JsonObject>)
    protected abstract fun browseHandler(message: Message<JsonObject>)
    protected abstract fun schemaHandler(message: Message<JsonObject>)

    /** Reads the values of a node for a time range from the device itself. */
    protected open fun historyHandler(message: Message<JsonObject>) {
        message.reply(JsonObject().put("Ok", false).put("Error", "The driver can't read a history"))
    }

    /** Acknowledges or confirms a condition, or asks for the current state of all conditions. */
    protected open fun conditionHandler(message: Message<JsonObject>) {
        message.reply(JsonObject().put("Ok", false).put("Error", "The driver has no conditions"))
    }
}