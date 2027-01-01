package at.rocworks.gateway.core.mqtt

import io.netty.handler.codec.mqtt.MqttProperties
import io.netty.handler.codec.mqtt.MqttQoS
import io.vertx.core.buffer.Buffer
import io.vertx.mqtt.MqttEndpoint
import io.vertx.mqtt.messages.MqttPubRecMessage
import java.util.logging.Logger

/**
 * Sends messages to a client. With QoS 1 and 2 only a few messages are on their way at the same time, the others wait
 * for the acknowledgements of the client. Everything here runs on the context of the connection.
 */
class MqttServerPublisher(
    private val logger: Logger,
    private val endpoint: MqttEndpoint,
    maxInflightMessages: Int,
    private val maxQueuedMessages: Int
) {
    private class Message(val topic: String, val payload: Buffer, val qos: MqttQoS, val retained: Boolean)

    private val window = minOf(maxInflightMessages, receiveMaximum())
    private val inflight = HashSet<Int>()
    private val waiting = ArrayDeque<Message>()
    private var lastMessageId = 0
    private var dropped = 0L

    fun start() {
        endpoint.publishAcknowledgeHandler(::completed)
        endpoint.publishReceivedMessageHandler(::received)
        endpoint.publishCompletionHandler(::completed)
    }

    fun publish(topic: String, payload: Buffer, qos: MqttQoS, retained: Boolean = false) {
        when {
            qos == MqttQoS.AT_MOST_ONCE -> endpoint.publish(topic, payload, qos, false /*isDup*/, retained)
            inflight.size < window -> send(Message(topic, payload, qos, retained))
            waiting.size < maxQueuedMessages -> waiting.add(Message(topic, payload, qos, retained))
            else -> drop()
        }
    }

    /** Logged once until the client has caught up. */
    private fun drop() {
        if (dropped++ == 0L) logger.warning("Client [${endpoint.clientIdentifier()}] is too slow, more than [$maxQueuedMessages] messages are waiting, new messages are dropped!")
    }

    fun logDropped() {
        if (dropped > 0) logger.warning("Client [${endpoint.clientIdentifier()}] was too slow, [$dropped] messages were dropped")
        dropped = 0
    }

    private fun send(message: Message) {
        do lastMessageId = lastMessageId % MAX_MESSAGE_ID + 1 while (lastMessageId in inflight)
        inflight.add(lastMessageId)
        endpoint.publish(message.topic, message.payload, message.qos, false /*isDup*/, message.retained, lastMessageId)
    }

    private fun received(message: MqttPubRecMessage) {
        // An MQTT 5 client can refuse the message, then there is nothing to release
        if (message.code().isError) completed(message.messageId())
        else endpoint.publishRelease(message.messageId())
    }

    private fun completed(messageId: Int) {
        if (!inflight.remove(messageId)) return
        while (inflight.size < window && waiting.isNotEmpty() && endpoint.isConnected) send(waiting.removeFirst())
        if (inflight.isEmpty() && waiting.isEmpty()) logDropped()
    }

    // The limit of an MQTT 5 client, it may close the connection when it gets more
    private fun receiveMaximum(): Int =
        (endpoint.connectProperties()?.getProperty(MqttProperties.RECEIVE_MAXIMUM)?.value() as? Int)?.takeIf { it > 0 } ?: MAX_MESSAGE_ID

    companion object {
        const val MAX_MESSAGE_ID = 65535
    }
}
