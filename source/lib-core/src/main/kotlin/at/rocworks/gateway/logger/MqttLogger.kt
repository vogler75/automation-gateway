package at.rocworks.gateway.logger

import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.logger.LoggerPublisher
import at.rocworks.gateway.core.mqtt.connectErrorText
import at.rocworks.gateway.core.mqtt.setTls
import io.netty.handler.codec.EncoderException
import io.netty.handler.codec.mqtt.MqttQoS
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonObject
import io.vertx.mqtt.MqttClient
import io.vertx.mqtt.MqttClientOptions
import io.vertx.mqtt.MqttException

import java.util.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class MqttLogger (config: JsonObject) : LoggerPublisher(config) {
    companion object {
        private const val MAX_PACKET_SIZE = 268_435_455L // limit of the protocol
        private const val MAX_TOPIC_SIZE = 65535
        private const val MAX_MESSAGE_ID = 65535
        private const val MAX_PENDING_WRITES = 1000 // Qos 0
        private const val MAX_REFUSALS = 5
        private const val MAX_REFUSALS_KNOWN = 2 // similar to a message that was refused before
        private const val MAX_REFUSED_TOPICS = 10000
        private const val MAX_FAILED_CONNECTIONS = 5 // without a wait between them
        private const val MAX_QUICK_RECONNECTS = 20 // per ReconnectInterval
        private const val MAX_ACK_FACTOR = 16
        private const val MAX_ACK_TIMEOUT = 86_400_000L
        private const val MIN_KEEP_ALIVE = 30L // seconds
        private const val STOP_WAIT_NANOS = 1_000_000_000L
        private const val SKIP_WARNING_NANOS = 60_000_000_000L
    }

    private val configMqtt = config.getJsonObject("Mqtt", config)
    private val port: Int = configMqtt.getInteger("Port", 1883)
    private val host: String = configMqtt.getString("Host", "localhost")
    private val username: String? = configMqtt.getString("Username")
    private val password: String? = configMqtt.getString("Password")
    private val clientId: String = configMqtt.getString("ClientId", UUID.randomUUID().toString())
    private val cleanSession: Boolean = configMqtt.getBoolean("CleanSession", true)
    private val ssl: Boolean = configMqtt.getBoolean("Ssl", false)
    private val trustAll: Boolean = configMqtt.getBoolean("TrustAll", true)
    private val qos: Int = configMqtt.getInteger("Qos", 0)
    private val retained: Boolean = configMqtt.getBoolean("Retained", false)
    private val baseTopic: String = configMqtt.getString("Topic", "")
    private val maxMessageSizeKb = configMqtt.getInteger("MaxMessageSizeKb", 8) * 1024
    private val maxInflightMessages: Int = configMqtt.getInteger("MaxInflightMessages", 20).coerceIn(1, MAX_MESSAGE_ID)
    private val ackTimeout: Long = configMqtt.getLong("AckTimeout", 30000).coerceIn(1, MAX_ACK_TIMEOUT) // ms
    private val reconnectInterval: Long = configMqtt.getLong("ReconnectInterval", 5000).coerceAtLeast(1) // ms

    override val connectRetryTime get() = reconnectInterval

    private class Message(val number: Int, val topic: String, val payload: Buffer, val values: Int) {
        val size = payload.length() + topic.length
        var id = 0 // stays the same when the message is repeated
        var repeated = false
        var alone = false // no other message is sent until this one is acknowledged
        var refusals = 0
        var firstRefusal = 0L
        var othersAccepted = false // the broker works, but does not accept this message
    }

    // The writer thread waits for changes, which come from the event loop
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    private var enabled = false
    private var client: MqttClient? = null // of the last connection attempt
    private var connection: MqttClient? = null // the client, while it is connected
    private var connectionTime = 0L
    private var newSession = true

    private val waiting = ArrayDeque<Message>()
    private val inflight = LinkedHashMap<Int, Message>()
    private val maxWindow = if (qos == 0) MAX_PENDING_WRITES else maxInflightMessages
    private var window = maxWindow
    private var lastMessageId = 0
    private var lastProgress = 0L
    private var ackFactor = 1

    private var failedConnections = 0 // connections in a row without any acknowledgement
    private var quickReconnects = 0
    private var quickReconnectsStart = 0L

    // What is known about messages that the broker does not accept
    private var refusedSize = Int.MAX_VALUE
    private var acceptedSize = 0
    private val refusedTopics = HashSet<String>()
    private var acceptedSinceSkip = false
    private var hasRefused = false

    private var skippedValues = 0
    private var lastSkipWarning: Long? = null

    private val topicToTarget : Map<String, String> =
        topicsWithConfig
            .filter { it.second.getString("Target") != null }
            .associate { it.first.topicName to it.second.getString("Target") }

    // Every connection needs a new client, because a client never forgets messages that were not acknowledged
    private fun createClient(): MqttClient {
        val options = MqttClientOptions()
        username?.let { options.username = it }
        password?.let { options.password = it }
        options.setClientId(clientId)
        // With Qos 2 the broker can still know message ids of an earlier start, and would drop new messages with these ids
        options.setCleanSession(cleanSession || (qos == 2 && newSession))
        options.setTls(ssl, trustAll)
        options.setMaxMessageSize(maxMessageSizeKb)
        options.setMaxInflightQueue(maxWindow)
        // A ping has to wait behind a large message, it must not end the connection before the AckTimeout does
        options.setKeepAliveInterval((ackTimeout * ackFactor / 1000).coerceIn(MIN_KEEP_ALIVE, 65535L).toInt())
        return MqttClient.create(vertx, options)
    }

    override fun open(): Future<Unit> {
        val promise = Promise.promise<Unit>()
        val client = lock.withLock {
            enabled = true
            createClient().also { this.client = it }
        }
        client.closeHandler { connectionLost(client, "Connection closed!", true) }
        client.exceptionHandler { logger.severe(it.stackTraceToString()) }
        client.publishCompletionHandler { acknowledged(client, it) }

        val timer = vertx.setTimer(ackTimeout) {
            if (promise.tryFail("Connect timeout!")) {
                logger.warning("Mqtt broker does not answer within [$ackTimeout] ms")
                client.disconnect()
            }
        }
        client.connect(port, host).onComplete {
            vertx.cancelTimer(timer)
            logger.info("Mqtt client connect [${it.succeeded()}] [${connectErrorText(it.cause())}]")
            if (it.succeeded() && !promise.future().isComplete && connected(client)) {
                logger.fine { "Connected to MQTT broker." }
                promise.complete()
            } else {
                if (it.succeeded()) client.disconnect()
                promise.tryFail(if (it.failed()) connectErrorText(it.cause()) else "Connect failed!")
            }
        }

        return promise.future()
    }

    override fun close(): Future<Unit> {
        val promise = Promise.promise<Unit>()
        var connected = false
        val client = lock.withLock {
            enabled = false
            connected = connection != null
            connection = null
            newSession = true
            changed.signalAll()
            this.client.also { this.client = null }
        }
        // While the client is still connecting, the disconnect only ends together with the connection attempt
        if (!connected) promise.complete()
        client?.disconnect()?.onComplete {
            promise.tryComplete()
            logger.info("Mqtt client disconnect [${it.succeeded()}]")
        }
        return promise.future()
    }

    override fun isEnabled(): Boolean = lock.withLock { enabled }

    override fun onStop() = lock.withLock {
        lastProgress = System.nanoTime()
        changed.signalAll()
    }

    private fun connected(client: MqttClient): Boolean = lock.withLock {
        if (this.client !== client) return false
        connection = client
        connectionTime = System.nanoTime()
        failedConnections++
        lastProgress = connectionTime
        newSession = false
        changed.signalAll()
        return true
    }

    private fun connectionLost(client: MqttClient, reason: String, closedByBroker: Boolean) {
        val wait = lock.withLock {
            if (connection !== client) return
            connection = null
            connectionStatus.disconnected(reason)
            if (inflight.isNotEmpty()) writeFailed()
            val now = System.nanoTime()
            val lost = inflight.values.toList()
            inflight.clear()
            // A broker closes the connection when it does not accept a message, for example because of its size
            val refused = if (qos > 0 && closedByBroker) lost.singleOrNull() else null
            if (refused == null || !isRefused(refused, now)) {
                waiting.addAll(lost)
                val sorted = waiting.sortedBy { it.number }
                waiting.clear()
                waiting.addAll(sorted)
            }
            // Repeat the messages in smaller groups, to find the one that is not accepted
            lost.forEach { it.repeated = true }
            window = (lost.size / 4).coerceAtLeast(1)
            changed.signalAll()
            reconnectDelay(now)
        }
        logger.severe(reason)
        context.runOnContext {
            if (wait > 0) vertx.setTimer(wait) { reconnect(client) } else reconnect(client)
        }
    }

    // Don't connect all the time when the broker closes each connection
    private fun reconnectDelay(now: Long): Long {
        if (TimeUnit.NANOSECONDS.toMillis(now - quickReconnectsStart) >= reconnectInterval) {
            quickReconnectsStart = now
            quickReconnects = 0
        }
        if (failedConnections <= MAX_FAILED_CONNECTIONS && quickReconnects < MAX_QUICK_RECONNECTS) {
            quickReconnects++
            return 0
        }
        return reconnectInterval - TimeUnit.NANOSECONDS.toMillis(now - connectionTime)
    }

    private fun isKnownAsRefused(message: Message) =
        message.size >= refusedSize && message.size > acceptedSize || message.topic in refusedTopics

    // Connections also break for other reasons. So a message is skipped only when the broker accepts others,
    // or after a longer time when there is no other message.
    private fun isRefused(message: Message, now: Long): Boolean {
        if (message.refusals++ == 0) message.firstRefusal = now
        hasRefused = true
        if (acceptedSinceSkip && isKnownAsRefused(message)) message.othersAccepted = true
        val timeout = now - message.firstRefusal >= TimeUnit.MILLISECONDS.toNanos(ackTimeout)
        return if (message.othersAccepted) skipRefused(message)
        else if (message.refusals >= MAX_REFUSALS && timeout && waiting.none { it.refusals == 0 }) {
            skip(message)
            true
        } else false
    }

    private fun skipRefused(message: Message): Boolean {
        if (message.refusals < if (isKnownAsRefused(message)) MAX_REFUSALS_KNOWN else MAX_REFUSALS) return false
        skip(message)
        return true
    }

    private fun skip(message: Message) {
        if (message.size > acceptedSize) refusedSize = minOf(refusedSize, message.size)
        if (refusedTopics.size >= MAX_REFUSED_TOPICS) refusedTopics.clear()
        refusedTopics.add(message.topic)
        acceptedSinceSkip = false
        failedConnections = 0
        quickReconnects = (quickReconnects - message.refusals).coerceAtLeast(0)
        skipped(message.topic, message.values, "the broker closed the connection [${message.refusals}] times instead of accepting it")
    }

    private fun accepted(message: Message) {
        acceptedSize = maxOf(acceptedSize, message.size)
        if (acceptedSize >= refusedSize) refusedSize = Int.MAX_VALUE
        refusedTopics.remove(message.topic)
        acceptedSinceSkip = true
        if (hasRefused) {
            hasRefused = false
            waiting.forEach { if (it.refusals > 0) it.othersAccepted = true }
            waiting.removeIf { it.refusals > 0 && skipRefused(it) }
        }
    }

    // While it is not clear if the first message or the broker is the problem, try the message that is most different
    private fun nextMessage(): Message {
        val first = waiting.first()
        if (first.refusals == 0 || first.othersAccepted) return first
        return waiting.filter { it.refusals == 0 }.minWithOrNull(compareBy({ it.topic == first.topic }, { it.size })) ?: first
    }

    private fun canSend(message: Message): Boolean =
        inflight.isEmpty() || inflight.size < window && !message.alone && !inflight.values.first().alone

    private fun reconnect(lost: MqttClient) {
        if (lock.withLock { enabled && client === lost }) reconnect()
    }

    // Qos 0: the message is written to the connection, otherwise the broker has confirmed it
    private fun acknowledged(client: MqttClient, id: Int) {
        val message = lock.withLock {
            if (connection !== client) return
            val message = inflight.remove(id) ?: return
            if (window < maxWindow && !message.repeated) window++
            lastProgress = System.nanoTime()
            failedConnections = 0
            if (qos > 0) accepted(message)
            changed.signalAll()
            message
        }
        valuesWritten(message.values)
    }

    // A large message can need more time than the acknowledgement
    private fun written(client: MqttClient) = lock.withLock {
        if (connection === client) lastProgress = System.nanoTime()
    }

    private fun publishFailed(client: MqttClient, id: Int, error: Throwable) {
        val invalid = error is EncoderException || error is MqttException &&
            error.code() in listOf(MqttException.MQTT_INVALID_TOPIC_NAME, MqttException.MQTT_PACKET_TOO_LARGE)
        if (invalid) lock.withLock {
            if (connection !== client) return
            val message = inflight.remove(id) ?: return
            skipped(message.topic, message.values, error.toString())
            changed.signalAll()
        } else {
            // The write can fail before the close handler is called
            connectionLost(client, "Publish failed, connect again! [$error]", error !is MqttException)
            client.disconnect()
        }
    }

    private fun skipped(topic: String, values: Int, reason: String) = lock.withLock {
        skippedValues += values
        valuesLost(values)
        val now = System.nanoTime()
        if (lastSkipWarning?.let { now - it < SKIP_WARNING_NANOS } != true) {
            logger.severe("Message for topic [${topic.take(200)}] can't be sent and is skipped: $reason. Skipped values: [$skippedValues]")
            skippedValues = 0
            lastSkipWarning = now
        }
    }

    override fun writeExecutor() {
        lock.withLock {
            waiting.clear()
            inflight.clear()
            hasRefused = false
            ackFactor = 1
        }
        super.writeExecutor()
    }

    private fun publish(topic: String, payload: Buffer, values: Int) {
        val topicSize = topic.toByteArray().size
        if (topic.isEmpty() || topicSize > MAX_TOPIC_SIZE || topic.any { it == '#' || it == '+' || it == '\u0000' }) {
            skipped(topic, values, "invalid topic")
        } else if (payload.length() + topicSize + 4L > MAX_PACKET_SIZE) {
            skipped(topic, values, "[${payload.length()}] bytes are too large for MQTT")
        } else lock.withLock {
            waiting.add(Message(waiting.size, topic, payload, values))
        }
    }

    /** Sends the messages of the block and waits until all of them are acknowledged. */
    override fun flush(): Boolean {
        lock.withLock {
            while (waiting.isNotEmpty() || inflight.isNotEmpty()) {
                val client = connection
                val next = if (client == null || waiting.isEmpty()) null else nextMessage()
                next?.let { it.alone = it.refusals > 0 || isKnownAsRefused(it) }
                if (client == null) {
                    if (isStopping() || !enabled) return false
                    changed.await()
                } else if (next != null && canSend(next)) {
                    waiting.remove(next)
                    send(client, next)
                } else {
                    val wait = if (isStopping()) STOP_WAIT_NANOS else TimeUnit.MILLISECONDS.toNanos(ackTimeout * ackFactor)
                    val remaining = lastProgress + wait - System.nanoTime()
                    if (remaining > 0) {
                        changed.awaitNanos(remaining)
                    } else if (isStopping()) {
                        return false
                    } else {
                        val timeout = ackTimeout * ackFactor
                        // The message can be too large for this time
                        ackFactor = (ackFactor * 2).coerceAtMost(MAX_ACK_FACTOR)
                        connectionLost(client, "No acknowledgement within [$timeout] ms, connect again!", false)
                        client.disconnect()
                    }
                }
            }
            return true
        }
    }

    private fun send(client: MqttClient, message: Message) {
        val mqttQos = MqttQoS.valueOf(qos)
        val repeated = message.id != 0
        if (!repeated) {
            do lastMessageId = lastMessageId % MAX_MESSAGE_ID + 1 while (lastMessageId in inflight)
            message.id = lastMessageId
        }
        if (inflight.isEmpty()) lastProgress = System.nanoTime()
        inflight[message.id] = message
        try {
            client.publish(message.id, message.topic, message.payload, mqttQos, repeated && qos > 0, retained).onComplete {
                if (it.failed()) publishFailed(client, message.id, it.cause())
                else if (qos == 0) acknowledged(client, message.id)
                else written(client)
            }
        } catch (e: Exception) {
            publishFailed(client, message.id, e) // the connection was closed in this moment
        }
    }

    override fun publish(topic: Topic, payload: Buffer) {
        logger.fine { "Produce External: $topic" }
        val targetTopic = if (topicToTarget.containsKey(topic.topicName)) {
            val target = topicToTarget[topic.topicName]!!
            if (target.endsWith("#") || target.endsWith("+")) {
                if (topic.hasBrowsePath && topic.topicPath.endsWith("#") || topic.topicPath.endsWith("+")) {
                    target.dropLast(1) + topic.getBrowsePathOrNode().toString().removePrefix(topic.topicPath.dropLast(1))
                } else {
                    target.dropLast(1) + topic.topicNode
                }
            }
            else target
        } else if (this.baseTopic.isEmpty()) {
            topic.systemName + "/" + topic.getBrowsePathOrNode()
        } else {
            this.baseTopic + "/" + topic.systemName + "/" + topic.getBrowsePathOrNode()
        }
        publish(targetTopic, payload, 1)
    }

    override fun publish(topics: List<Topic>, payload: Buffer) {
        publish(this.baseTopic, payload, topics.size)
    }
}