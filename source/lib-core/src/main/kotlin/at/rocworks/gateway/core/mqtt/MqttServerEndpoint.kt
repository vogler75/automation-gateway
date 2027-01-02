package at.rocworks.gateway.core.mqtt

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.EventBus
import at.rocworks.gateway.core.data.LastValueFilter
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.service.SubscriptionKeeper
import io.netty.handler.codec.mqtt.MqttProperties
import io.netty.handler.codec.mqtt.MqttQoS
import io.netty.handler.codec.mqtt.MqttSubscriptionOption.RetainedHandlingPolicy
import io.netty.handler.codec.mqtt.MqttVersion
import io.vertx.core.AbstractVerticle
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.buffer.Buffer
import io.vertx.core.eventbus.Message
import io.vertx.core.eventbus.MessageConsumer
import io.vertx.core.eventbus.ReplyException
import io.vertx.core.eventbus.ReplyFailure
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.mqtt.MqttEndpoint
import io.vertx.mqtt.MqttTopicSubscription
import io.vertx.mqtt.messages.MqttPublishMessage
import io.vertx.mqtt.messages.MqttSubscribeMessage
import io.vertx.mqtt.messages.MqttUnsubscribeMessage
import io.vertx.mqtt.messages.codes.MqttUnsubAckReasonCode
import java.util.logging.Logger

class MqttServerEndpoint(
    private val logger: Logger,
    private val endpoint: MqttEndpoint,
    maxInflightMessages: Int,
    private val maxQueuedMessages: Int,
    private val lastValueEnabled: Boolean
): AbstractVerticle() {
    private val eventBus = EventBus(logger)

    private val publisher = MqttServerPublisher(logger, endpoint, maxInflightMessages, maxQueuedMessages)

    private class Subscription(val topic: Topic, var requestedQos: MqttQoS) {
        lateinit var consumer: MessageConsumer<*>
        lateinit var result: Future<Subscription> // pending until the driver has answered
        var qos: MqttQoS? = null // of the values to the client, they are held back as long as it is null
        val heldBack = ArrayList<Pair<String, Buffer>>()
        val filter = LastValueFilter()
        val lastValues = LinkedHashMap<Topic, DataPoint>() // to be sent with the next acknowledgement
    }

    private val subscriptions = mutableMapOf<String, Subscription>()
    private val keeper by lazy { SubscriptionKeeper(vertx, logger, endpoint.clientIdentifier()) }
    private var heldBackCount = 0 // of all subscriptions

    private val receivedMessages = HashSet<Int>() // with QoS 2, the client has not released them yet

    private var unsubscribeAllDone = false

    override fun start(startPromise: Promise<Void>) {
        logger.info("Client endpoint start [${endpoint.clientIdentifier()}]")
        super.start()
        try {
            startEndpoint()
            startPromise.complete()
        } catch (e: Exception) {
            startPromise.fail(e)
        }
    }

    override fun stop(stopPromise: Promise<Void>) {
        logger.info("Client endpoint stop [${endpoint.clientIdentifier()}]")
        super.stop()
        try {
            endpoint.close()
        } catch (e: IllegalArgumentException) { // the client has left at the same time
            logger.fine { "Already closed [${endpoint.clientIdentifier()}]" }
        }
        stopPromise.complete()
    }

    private fun startEndpoint() {
        logger.info("Client [${endpoint.clientIdentifier()}] request to connect, clean session [${endpoint.isCleanSession}]")
        try {
            if (endpoint.will() != null && endpoint.will().isWillFlag) {
                logger.info(
                    "  last will: " +
                            "  topic = " + endpoint.will().willTopic +
                            "  msg = " + endpoint.will().willMessageBytes +
                            "  QoS = " + endpoint.will().willQos +
                            "  isRetain = " + endpoint.will().isWillRetain
                )
            }

            // handling publish messages
            endpoint.publishHandler(::publishHandler)
            endpoint.publishReleaseHandler(::publishReleaseHandler)
            publisher.start()

            // handling requests for subscriptions
            endpoint.subscribeHandler(::subscribeHandler)
            endpoint.unsubscribeHandler(::unsubscribeHandler)

            // handling disconnects from clients
            endpoint.disconnectHandler {
                logger.info("Client disconnect [${endpoint.clientIdentifier()}]")
                unsubscribeAll()
                vertx.undeploy(this.deploymentID())
            }

            endpoint.closeHandler {
                logger.info("Client close [${endpoint.clientIdentifier()}]")
                unsubscribeAll()
                vertx.undeploy(this.deploymentID())
            }

            endpoint.pingHandler {
                //logger.info("pingHandler")
            }

            endpoint.accept(false) // false .. no previous session present
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    @Synchronized private fun unsubscribeAll() {
        if (!unsubscribeAllDone) {
            logger.fine { "Unsubscribe all [${this.subscriptions.size}]" }
            unsubscribeAllDone = true
            keeper.close()
            unsubscribeTopics(this.subscriptions.keys.toList())
            publisher.logDropped()
        }
    }

    private fun subscribeHandler(message: MqttSubscribeMessage) {
        val requests = message.topicSubscriptions().map {
            Pair(it.qualityOfService(), subscribeTopic(it))
        }
        Future.join(requests.map { it.second }).onComplete {
            if (endpoint.isConnected) {
                // ack the subscriptions request
                endpoint.subscribeAcknowledge(message.messageId(), requests.map { (qos, result) ->
                    if (result.succeeded()) qos else MqttQoS.FAILURE
                })
                requests.forEach { (_, result) -> if (result.succeeded()) sendValues(result.result()) }
            }
        }
    }

    /** Uses the QoS of the latest request, an older one with several topics can be answered after it. */
    private fun sendValues(subscription: Subscription) {
        subscription.qos = subscription.requestedQos
        val lastValues = subscription.lastValues.values.toList()
        subscription.lastValues.clear()
        lastValues.forEach { publishDataPoint(subscription, it, retained = true) }
        val values = subscription.heldBack.toList()
        clearHeldBack(subscription)
        values.forEach { (topicName, payload) -> publishValue(subscription, topicName, payload) }
    }

    private fun clearHeldBack(subscription: Subscription) {
        heldBackCount -= subscription.heldBack.size
        subscription.heldBack.clear()
    }

    private fun unsubscribeHandler(message: MqttUnsubscribeMessage) {
        logger.fine { "Unsubscribe Handler [${message.topics().size}]" }
        val reasonCodes = message.topics().map {
            if (it in subscriptions) MqttUnsubAckReasonCode.SUCCESS else MqttUnsubAckReasonCode.NO_SUBSCRIPTION_EXISTED
        }
        unsubscribeTopics(message.topics())
        if (endpoint.isConnected) {
            // Only MQTT 5 has a result for each topic
            if (endpoint.protocolVersion() >= MqttVersion.MQTT_5.protocolLevel())
                endpoint.unsubscribeAcknowledge(message.messageId(), reasonCodes, MqttProperties.NO_PROPERTIES)
            else
                endpoint.unsubscribeAcknowledge(message.messageId())
        }
    }

    /** The QoS of a topic that is already subscribed changes with the acknowledgement. */
    private fun subscribeTopic(request: MqttTopicSubscription): Future<Subscription> {
        val topicName = request.topicName()
        val qos = request.qualityOfService()
        val retainHandling = request.subscriptionOption().retainHandling() // only MQTT 5 clients can change it
        subscriptions[topicName]?.let {
            it.requestedQos = qos
            val isDriverTopic = it.topic.systemType != Topic.SystemType.Unknown
            return if (lastValueEnabled && isDriverTopic && retainHandling == RetainedHandlingPolicy.SEND_AT_SUBSCRIBE)
                it.result.compose(::requestLastValues)
            else it.result
        }
        val t = Topic.parseTopic(topicName)
        logger.fine { "Subscribe request [${t}] with QoS [${qos}]" }
        return when (t.systemType) {
            Topic.SystemType.Mqtt,
            Topic.SystemType.Opc,
            Topic.SystemType.Plc -> subscribeDriverTopic(t, qos, lastValueEnabled && retainHandling != RetainedHandlingPolicy.DONT_SEND_AT_SUBSCRIBE)
            Topic.SystemType.Unknown -> subscribeMqttTopic(t, qos)
            else -> {
                logger.warning("Invalid topic [${t}]")
                Future.failedFuture("Invalid topic")
            }
        }
    }

    private fun unsubscribeTopics(names: List<String>) {
        // a driver answers pending requests of these topics with an error
        val removed = names.mapNotNull { subscriptions.remove(it) }
        removed.forEach {
            keeper.remove(it.topic.topicName)
            it.consumer.unregister()
            clearHeldBack(it)
        }
        removed.map { it.topic }.filter {
            it.systemType == Topic.SystemType.Mqtt ||
            it.systemType == Topic.SystemType.Plc ||
            it.systemType == Topic.SystemType.Opc
        }.let {
            eventBus.requestUnsubscribeTopics(vertx, endpoint.clientIdentifier(), it) { ok, _ ->
                if (!ok) logger.warning("Unsubscribe failed!")
            }
        }
    }

    private fun subscribeMqttTopic(t: Topic, qos: MqttQoS): Future<Subscription> {
        logger.finest { "Register [${t.topicName}]" }
        val subscription = Subscription(t, qos)
        subscription.consumer = vertx.eventBus().consumer<Any>(EventBus.rawTopicAddress(t.topicName)) {
            valueConsumerMqttTopic(subscription, it.body())
        }
        subscription.result = Future.succeededFuture(subscription)
        subscriptions[t.topicName] = subscription
        return subscription.result
    }

    private fun subscribeDriverTopic(topic: Topic, qos: MqttQoS, lastValues: Boolean): Future<Subscription> {
        val clientId = endpoint.clientIdentifier()
        val ret = Promise.promise<Subscription>()
        val subscription = Subscription(topic, qos)
        subscription.consumer = vertx.eventBus().consumer<DataPoint>(topic.topicName) { valueConsumer(subscription, it) }
        subscription.result = ret.future()
        subscriptions[topic.topicName] = subscription
        keeper.add(topic, subscription.result)
        eventBus.requestSubscribeTopic(vertx, clientId, topic, subscription.filter.takeIf { lastValues }).onComplete {
            // Not found if the client has unsubscribed in the meantime
            if (it.failed() && subscriptions.remove(topic.topicName, subscription)) {
                logger.warning("Client [$clientId] can't subscribe to [${topic.topicName}] (${it.cause().message})")
                subscription.consumer.unregister()
                clearHeldBack(subscription)
                // The driver can still be working on the request
                if ((it.cause() as? ReplyException)?.failureType() == ReplyFailure.TIMEOUT)
                    eventBus.requestUnsubscribeTopic(vertx, clientId, topic) { }
            }
            it.result()?.associateByTo(subscription.lastValues) { value -> value.topic }
            if (it.succeeded()) ret.complete(subscription) else ret.fail(it.cause())
        }
        return ret.future()
    }

    /** A client that subscribes again gets the last values again. */
    private fun requestLastValues(subscription: Subscription): Future<Subscription> =
        eventBus.requestLastValues(vertx, subscription.topic, subscription.filter).map { values ->
            // Last values are sent before the values that are held back, and those include the newest one
            val heldBack = subscription.heldBack.mapTo(HashSet()) { it.first }
            values.filter { it.topic.getFQN() !in heldBack }.associateByTo(subscription.lastValues) { it.topic }
            subscription
        }

    private fun publishValue(subscription: Subscription, topicName: String, payload: Buffer, retained: Boolean = false) {
        // The event bus can still deliver values after the client has unsubscribed
        if (subscriptions[subscription.topic.topicName] !== subscription) return
        // MQTT allows values before the acknowledgement, that is better than losing them
        if (subscription.qos == null && heldBackCount >= maxQueuedMessages) sendValues(subscription)
        val qos = subscription.qos
        if (qos != null) {
            publisher.publish(topicName, payload, qos, retained)
        } else {
            subscription.heldBack.add(Pair(topicName, payload))
            heldBackCount++
        }
    }

    private fun valueConsumer(subscription: Subscription, message: Message<DataPoint>) {
        val value = message.body()
        if (!subscription.filter.received(message)) return
        // Only the status is different, and this format doesn't show it
        if (EventBus.isRestored(message) && subscription.topic.dataFormat == Topic.Format.Value) return
        if (subscription.qos != null) subscription.lastValues.remove(value.topic) // it would arrive after the newer one
        publishDataPoint(subscription, value)
    }

    private fun publishDataPoint(subscription: Subscription, value: DataPoint, retained: Boolean = false) {
        val topic = subscription.topic
        try {
            if (endpoint.isConnected) {
                val payload = when (topic.dataFormat) {
                    Topic.Format.Json -> {
                        Buffer.buffer(value.encodeToJson().toString())
                    }
                    Topic.Format.Value -> {
                        Buffer.buffer(value.value.valueAsString())
                    }
                }
                logger.finest { "Publish [${value.topic.getFQN()}]" }
                publishValue(subscription, value.topic.getFQN(), payload, retained)
            } else {
                logger.warning("Topic [${topic}] to client [${endpoint.clientIdentifier()}] which is not connected anymore!")
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun valueConsumerMqttTopic(subscription: Subscription, value: Any) {
        val topic = subscription.topic
        try {
            logger.finest { "Publish [${value}]" }
            if (endpoint.isConnected) {
                fun publish(buffer: Buffer) = publishValue(subscription, topic.topicName, buffer)
                when (value) {
                    is Buffer -> publish(value)
                    is String -> publish(Buffer.buffer(value))
                    is JsonObject -> publish(value.toBuffer())
                    is JsonArray -> publish(value.toBuffer())
                    else -> logger.warning("Got unhandled class of instance [${value.javaClass.simpleName}]")
                }
            } else {
                logger.warning("Topic [${topic}] to client [${endpoint.clientIdentifier()}] which is not connected anymore!")
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun publishHandler(message: MqttPublishMessage) {
        // Without a release of the client it is still the same message
        val repeated = message.qosLevel() == MqttQoS.EXACTLY_ONCE && !receivedMessages.add(message.messageId())
        if (!repeated) publishMessage(message)
        if (endpoint.isConnected) message.ack()
    }

    private fun publishReleaseHandler(messageId: Int) {
        receivedMessages.remove(messageId)
        endpoint.publishComplete(messageId)
    }

    private fun publishMessage(message: MqttPublishMessage) {
        try {
            logger.finest { "Publish message [${message.topicName()}]" }
            val topic = Topic.parseTopic(message.topicName())
            when (topic.systemType) {
                Topic.SystemType.Mqtt, Topic.SystemType.Opc, Topic.SystemType.Plc -> {
                    when (topic.dataFormat) {
                        Topic.Format.Value -> {
                            val value = message.payload()
                            eventBus.requestPublishTopicBuffer(vertx, topic, value)
                        }
                        Topic.Format.Json -> {
                            val value = TopicValue.decodeFromJson(message.payload().toJsonObject())
                            eventBus.requestPublishTopicValue(vertx, topic, value)
                        }
                    }
                }
                Topic.SystemType.Unknown -> {
                    val value = message.payload()
                    eventBus.publishBufferValue(vertx, topic.topicName, value)
                }
                else -> logger.severe("Unhandled system type [${topic}]")
            }
        } catch (e: Exception) {
            logger.warning("Client [${endpoint.clientIdentifier()}] sent an invalid message to [${message.topicName()}] (${e.message})")
        }
    }
}