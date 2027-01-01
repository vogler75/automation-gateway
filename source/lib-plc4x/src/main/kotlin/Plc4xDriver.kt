import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.driver.DriverBase
import at.rocworks.gateway.core.driver.MonitoredItem
import at.rocworks.gateway.core.driver.WriteException

import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.buffer.Buffer
import io.vertx.core.eventbus.Message
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject

import org.apache.plc4x.java.api.PlcConnection
import org.apache.plc4x.java.api.PlcDriverManager
import org.apache.plc4x.java.api.messages.*
import org.apache.plc4x.java.api.model.PlcSubscriptionHandle
import org.apache.plc4x.java.api.types.PlcResponseCode
import org.apache.plc4x.java.api.value.PlcValue
import java.util.Base64
import java.util.concurrent.CompletableFuture
import kotlin.concurrent.thread

class Plc4xDriver(config: JsonObject): DriverBase(config) {
    override fun getType() = Topic.SystemType.Plc

    private val url: String = config.getString("Url", "")
    @Volatile private var plc: PlcConnection? = null

    // Each start and stop begins a new generation. Connect attempts of an older one end without a result.
    @Volatile private var generation = 0
    @Volatile private var connecting = false

    private val pollingTime: Long
    private val pollingTimeout: Long
    private val pollingOldNew: Boolean
    private val writeTimeout: Long
    private val readTimeout: Long
    private val retryWaitTime: Long

    // All subscribed topics by name. Also used as lock for the connection state and the subscriptions.
    private val tags = LinkedHashMap<String, Plc4xTag>()

    init {
        val polling = config.getJsonObject("Polling", JsonObject())
        pollingTime = polling.getLong("Time", 0)
        pollingTimeout = polling.getLong("Timeout", pollingTime - (pollingTime / 20))
        pollingOldNew = polling.getBoolean("OldNew", true)
        writeTimeout = config.getLong("WriteTimeout", 250)
        readTimeout = config.getLong("ReadTimeout", 250)
        retryWaitTime = config.getLong("RetryWaitTime", 5000)
    }

    override fun start(startPromise: Promise<Void>) {
        super.start(startPromise)
        // Both timers belong to this verticle, so they end when the driver is stopped.
        vertx.setPeriodic(1000) { checkConnection() }
        if (pollingTime > 0) {
            vertx.setPeriodic(pollingTime) {
                plc?.let { if (it.isConnected) poller.poll(it) }
            }
        }
    }

    private val protocol = Plc4xProtocol(url)
    private val requests = Plc4xRequests(protocol, readTimeout, writeTimeout)

    private val poller = Plc4xPoller(logger, protocol, pollingTime, pollingTimeout, pollingOldNew, retryWaitTime,
        publish = { tag, value -> valueConsumer(tag.topic, value) },
        closeConnection = { thread(isDaemon = true) { closeConnection(it) } } // checkConnection connects again
    )

    private fun describe(code: PlcResponseCode) = if (code == PlcResponseCode.OK) "no value" else code.name

    private fun clearTagError(tag: Plc4xTag) {
        if (tag.error != null) logger.info("Tag [${tag.address}] works again.")
        tag.error = null
    }

    // ---- Connection ----

    override fun connect(): Future<Boolean> {
        val current = synchronized(tags) {
            connecting = true
            ++generation
        }
        return connectClientAsync(current)
    }

    private fun checkConnection() {
        val current = synchronized(tags) {
            val connection = plc
            if (connection == null || connection.isConnected || connecting) return
            connecting = true
            generation
        }
        logger.warning("Connection lost, reconnecting...")
        connectionStatus.disconnected("Connection lost")
        connectClientAsync(current).onComplete { logger.info("Reconnect complete with result [${it.succeeded()}]") }
    }

    /** Returns false if the driver was stopped in the meantime. */
    private fun connectPlc4xDriver(current: Int): Boolean {
        val previous = synchronized(tags) { if (generation == current) plc else return false }
        previous?.let(::closeConnection) // PLC4X doesn't clean up a lost connection by itself
        val connection = PlcDriverManager.getDefault().connectionFactory.getConnection(url)
        val info = (if (connection.metadata?.isReadSupported == true) "Read " else " ") +
                (if (connection.metadata?.isWriteSupported == true) "Write " else " ") +
                if (connection.metadata?.isSubscribeSupported == true) "Subscribe " else " "
        logger.fine("This connection supports: $info")
        val subscribed = synchronized(tags) {
            if (generation != current) null else {
                plc = connection
                connecting = false
                connectionStatus.connected()
                poller.reset()
                tags.values.toList()
            }
        }
        if (subscribed == null) {
            closeConnection(connection)
            return false
        }
        if (pollingTime <= 0) subscribed.forEach { subscribeTag(connection, it) }
        return true
    }

    private fun closeConnection(connection: PlcConnection) {
        try {
            connection.close()
        } catch (e: Exception) {
            logger.fine { "Closing the connection failed [$e]" }
        }
    }

    private fun connectClientAsync(current: Int): Future<Boolean> {
        val ret = Promise.promise<Boolean>()
        connectClientThread(current, ret)
        return ret.future()
    }

    private fun connectClientThread(current: Int, ret: Promise<Boolean>) {
        thread(isDaemon = true) {
            try {
                if (connectPlc4xDriver(current)) ret.complete(true) else ret.fail("Driver was stopped")
            } catch (e: Exception) {
                logger.info("Plc4x connect failed! Wait and retry... " + e.message)
                synchronized(tags) { if (generation == current) connectionStatus.disconnected(e) }
                vertx.setTimer(retryWaitTime) { connectClientThread(current, ret) }
            } catch (e: Throwable) {
                logger.severe("Plc4x connect failed: $e")
                synchronized(tags) { if (generation == current) connecting = false }
                ret.fail(e)
            }
        }
    }

    override fun disconnect(): Future<Boolean> {
        val connection = synchronized(tags) {
            generation++
            connecting = false
            plc.also { plc = null }
        }
        val connected = connection?.isConnected == true
        connection?.let(::closeConnection)
        return Future.succeededFuture(connected)
    }

    override fun subscribeTopics(topics: List<Topic>): Map<Topic, Future<List<MonitoredItem>>> =
        topics.associateWith(::subscribeTopic)

    private fun subscribeTopic(topic: Topic): Future<List<MonitoredItem>> {
        logger.fine { "Subscribe topic [$topic]" }
        val current = plc
        val problem = when {
            topic.topicType != Topic.TopicType.Node -> "only node topics are supported"
            current == null -> "not connected"
            pollingTime <= 0 && protocol.isS7 -> "PLC4X has no subscriptions for S7 tags, please set Polling.Time"
            pollingTime <= 0 && current.metadata?.isSubscribeSupported != true -> "the connection has no subscriptions, please set Polling.Time"
            !isValidAddress(current, topic.topicNode) -> "invalid address"
            pollingTime > 0 -> protocol.unsupported(topic.topicNode)
            else -> null
        }
        if (problem != null) return Future.failedFuture(problem)
        // Take the connection together with adding the tag, a reconnect subscribes all tags which exist at that time
        val (connection, tag) = synchronized(tags) {
            tags[topic.topicName]?.let { return Future.succeededFuture(listOf(it)) }
            Pair(plc ?: return Future.failedFuture("not connected"), Plc4xTag(topic).also { tags[topic.topicName] = it })
        }
        if (pollingTime > 0) {
            poller.add(tag)
            return Future.succeededFuture(listOf(tag))
        }

        val ret = Promise.promise<List<MonitoredItem>>()
        subscribeTag(connection, tag, first = true).whenComplete { failure, error ->
            // Without a connection the topic is kept and subscribed after the reconnect
            if ((failure == null && error == null) || !connection.isConnected) {
                ret.complete(listOf(tag))
            } else {
                synchronized(tags) { tags.remove(tag.name, tag) }
                ret.fail(failure ?: error.toString())
            }
        }
        return ret.future()
    }

    private fun isValidAddress(connection: PlcConnection, address: String) = try {
        connection.parseTagAddress(address).isPresent
    } catch (e: Exception) {
        logger.fine { "Parsing the address [$address] failed [$e]" }
        false
    }

    // ---- Subscriptions by PLC4X (Polling.Time = 0) ----

    /**
     * Returns the problem, or null. The first problem of a new tag is only logged by the client that gets it.
     * One request per tag, because PLC4X ends all subscriptions of a request with the first unsubscribe.
     */
    private fun subscribeTag(connection: PlcConnection, tag: Plc4xTag, first: Boolean = false): CompletableFuture<String?> {
        synchronized(tags) {
            if (tags[tag.name] !== tag || plc !== connection) return CompletableFuture.completedFuture("the connection was replaced")
            if (tag.subscribedOn === connection) return CompletableFuture.completedFuture(null)
            tag.subscribedOn = connection
            tag.handle = null
        }
        val response: CompletableFuture<out PlcSubscriptionResponse> = try {
            // Register the consumer with the request, otherwise the first value may be lost
            connection.subscriptionRequestBuilder().addChangeOfStateTagAddress(tag.name, tag.address) { event ->
                subscriptionConsumer(connection, tag, event)
            }.build().execute()
        } catch (e: Exception) {
            CompletableFuture.failedFuture(e)
        }
        return response.handle { result, error ->
            val problem = try {
                val code = result?.getResponseCode(tag.name)
                val handle = if (code == PlcResponseCode.OK) result.getSubscriptionHandle(tag.name) else null
                if (handle != null) {
                    val active = synchronized(tags) {
                        clearTagError(tag)
                        tag.handle = handle
                        tags[tag.name] === tag
                    }
                    if (!active) unsubscribeHandle(connection, handle) // unsubscribed in the meantime
                    null
                } else error?.toString() ?: code?.let(::describe) ?: "No response"
            } catch (e: Exception) {
                e.toString()
            }
            if (problem != null) subscribeFailed(connection, tag, problem, first)
            problem
        }
    }

    private fun subscribeFailed(connection: PlcConnection, tag: Plc4xTag, problem: String, first: Boolean) {
        synchronized(tags) {
            if (tag.subscribedOn === connection) tag.subscribedOn = null
            if (!first) {
                if (tag.error != problem) logger.severe("Subscribing to [${tag.address}] failed [$problem]")
                tag.error = problem
            }
        }
        // Does nothing if the topic was removed or if there is a new connection
        vertx.setTimer(retryWaitTime) { if (connection.isConnected) subscribeTag(connection, tag) }
    }

    private fun subscriptionConsumer(connection: PlcConnection, tag: Plc4xTag, event: PlcSubscriptionEvent) {
        try {
            val active = synchronized(tags) { tags[tag.name] === tag && tag.subscribedOn === connection }
            if (active && event.tagNames.contains(tag.name) && event.getResponseCode(tag.name) == PlcResponseCode.OK) {
                event.getPlcValue(tag.name)?.let { valueConsumer(tag.topic, it) }
            }
        } catch (e: Exception) {
            logger.severe("Processing a value of [${tag.address}] failed [$e]")
        }
    }

    private fun unsubscribeHandle(connection: PlcConnection, handle: PlcSubscriptionHandle): CompletableFuture<Boolean> = try {
        connection.unsubscriptionRequestBuilder().addHandles(handle).build().execute().handle { _, error ->
            if (error != null) logger.severe("An error occurred at unsubscribe: $error")
            error == null
        }
    } catch (e: Exception) {
        logger.severe("An exception occurred at unsubscribe: $e")
        CompletableFuture.completedFuture(false)
    }

    private fun toValue(value: PlcValue): TopicValue {
        val data = when {
            value.isStruct && value.keys.isNotEmpty() -> {
                value.struct[value.keys.first()]?.`object`
            }
            value.isList && value.list.isNotEmpty() -> {
                val first = value.getIndex(0).`object`
                // A list with one element can also be a single value, depending on the protocol
                if (first is ByteArray || value.list.size == 1) first else value.list.map { it.`object` }
            }
            else -> value.`object`
        }
        return when (data) {
            is ByteArray -> TopicValue(value = Base64.getUrlEncoder().withoutPadding().encodeToString(data)) // the same text as in JSON
            is List<*> -> TopicValue(value = data).withJsonValue()
            else -> TopicValue(value = data)
        }
    }

    private fun valueConsumer(topic: Topic, data: PlcValue) {
        logger.finest { "Got value [${topic.topicName}] [$data]" }
        try {
            val value = toValue(data)
            publishDataPoint(DataPoint(topic, value))
        } catch (e: java.lang.Exception) {
            e.printStackTrace()
        }
    }

    override fun unsubscribeTopics(topics: List<Topic>, items: List<MonitoredItem>): Future<Boolean> {
        val connection = plc
        val removed = items.filterIsInstance<Plc4xTag>()
        removed.forEach(poller::remove)
        val handles = synchronized(tags) {
            removed.onEach { tags.remove(it.name, it) }
                .filter { it.subscribedOn === connection }.mapNotNull { it.handle }
        }
        if (connection == null || !connection.isConnected || handles.isEmpty()) return Future.succeededFuture(true)
        val ret = Promise.promise<Boolean>()
        val results = handles.map { unsubscribeHandle(connection, it) }
        CompletableFuture.allOf(*results.toTypedArray()).whenComplete { _, _ -> ret.complete(results.all { it.join() }) }
        return ret.future()
    }

    override fun publishTopic(topic: Topic, value: Buffer): Future<Boolean> {
        val ret = Promise.promise<Boolean>()
        try {
            when (topic.topicType) {
                Topic.TopicType.Node -> {
                    writeValueAsync(topic.topicNode, value.toString()).onComplete(ret)
                }
                else -> {
                    logger.warning("Item type [${topic.topicType}] not yet implemented!")
                }
            }
        } catch (e: Exception) {
            ret.fail(e)
        }
        return ret.future()
    }

    override fun publishTopic(topic: Topic, value: TopicValue): Future<Boolean> {
        val ret = Promise.promise<Boolean>()
        try {
            when (topic.topicType) {
                Topic.TopicType.Node -> {
                    if (value.hasValue()) writeValueAsync(topic.topicNode, value.value!!).onComplete(ret)
                }
                else -> {
                    logger.warning("Item type [${topic.topicType}] not yet implemented!")
                }
            }
        } catch (e: Exception) {
            ret.fail(e)
        }
        return ret.future()
    }

    override fun readServerInfo(): JsonObject {
        throw UnsupportedOperationException("PLC4X drivers have no server information")
    }

    /** Replies with an error if the request is not possible at all. */
    private fun getConnection(message: Message<JsonObject>, operation: String, isSupported: (PlcConnection) -> Boolean): PlcConnection? {
        val node = message.body().getValue("NodeId")
        val connection = plc
        val problem = when {
            node !is String && node !is JsonArray -> "invalid format of the request"
            connection == null || !connection.isConnected -> "not connected"
            !isSupported(connection) -> "not supported by this connection"
            else -> return connection
        }
        refuse(message, "$operation failed: $problem")
        return null
    }

    private fun refuse(message: Message<JsonObject>, error: String) {
        logger.warning(error)
        message.reply(JsonObject().put("Ok", false).put("Error", error))
    }

    private fun describe(operation: String, address: Any?, error: Throwable) = "$operation [$address] failed: ${error.message ?: error}"

    private fun logErrors(errors: List<String?>) {
        val failed = errors.filterNotNull()
        if (failed.isNotEmpty()) logger.warning(failed.first() + if (failed.size > 1) ", and [${failed.size - 1}] more of [${errors.size}]" else "")
    }

    override fun readHandler(message: Message<JsonObject>) {
        val connection = getConnection(message, "Read") { it.metadata?.isReadSupported != false } ?: return
        val node = message.body().getValue("NodeId")
        val addresses = if (node is JsonArray) node.toList() else listOf(node)
        requests.read(connection, addresses).thenApply { values ->
            val results = values.map { it.mapCatching(::encodeValue) }
            val errors = addresses.zip(results) { address, result -> result.exceptionOrNull()?.let { describe("Read of", address, it) } }
            logErrors(errors)
            val failed = errors.any { it != null }
            val reply = JsonObject().put("Ok", !failed)
            if (node is JsonArray) {
                reply.put("Result", JsonArray(results.map { it.getOrNull() }))
                if (failed) reply.put("Error", JsonArray(errors))
            } else {
                if (failed) reply.put("Error", errors.single()) else reply.put("Result", results.single().getOrNull())
            }
            reply
        }.whenComplete { reply, error ->
            if (reply != null) message.reply(reply) else refuse(message, "Read failed: $error")
        }
    }

    private fun encodeValue(value: PlcValue): JsonObject {
        val result = toValue(value)
        if (result.hasNoValue() || (result.value as? JsonArray)?.isEmpty == true) throw Exception("no value")
        return result.withJsonValue().encodeToJson()
    }

    override fun writeHandler(message: Message<JsonObject>) {
        val connection = getConnection(message, "Write") { it.metadata?.isWriteSupported != false }
        val node = message.body().getValue("NodeId")
        if (connection == null) {
            repeat(if (node is JsonArray) node.size() else 1) { countWrite(false) }
            return
        }
        val value = message.body().getValue("Value")
        val values = if (node is JsonArray) {
            val list = value as? JsonArray ?: JsonArray()
            node.mapIndexed { index, address -> Pair(address, if (index < list.size()) list.getValue(index) else null) }
        } else {
            listOf(Pair(node, value ?: ""))
        }
        writeValues(connection, values).whenComplete { errors, error ->
            when {
                errors == null -> refuse(message, "Write failed: $error")
                node is JsonArray -> {
                    val reply = JsonObject().put("Ok", JsonArray(errors.map { it == null }))
                    if (errors.any { it != null }) reply.put("Error", JsonArray(errors))
                    message.reply(reply)
                }
                else -> {
                    val reply = JsonObject().put("Ok", errors.single() == null)
                    errors.single()?.let { reply.put("Error", it) }
                    message.reply(reply)
                }
            }
        }
    }

    /** Returns the error of each value, or null if it was written. */
    private fun writeValues(connection: PlcConnection, values: List<Pair<Any?, Any?>>): CompletableFuture<List<String?>> =
        requests.write(connection, values).thenApply { results ->
            val errors = values.zip(results) { (address, _), result -> result.exceptionOrNull()?.let { describe("Write to", address, it) } }
            errors.forEach { countWrite(it == null) }
            logErrors(errors)
            errors
        }

    private fun writeValueAsync(node: String, value: Any): Future<Boolean> {
        val connection = plc?.takeIf { it.isConnected }
        if (connection == null) {
            countWrite(false)
            return Future.failedFuture(WriteException("Write to [$node] failed: not connected"))
        }
        val promise = Promise.promise<Boolean>()
        writeValues(connection, listOf(Pair(node, value))).whenComplete { errors, error ->
            val problem = if (errors == null) error.toString() else errors.single()
            if (problem == null) promise.complete(true) else promise.fail(WriteException(problem))
        }
        return promise.future()
    }

    override fun browseHandler(message: Message<JsonObject>) = refuse(message, "PLC4X drivers can't browse")

    override fun schemaHandler(message: Message<JsonObject>) = refuse(message, "PLC4X drivers have no schema")

    override fun getComponentGroup(): ComponentGroup {
        return ComponentGroup.Driver
    }
}
