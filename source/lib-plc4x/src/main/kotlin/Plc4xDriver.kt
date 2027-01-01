import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.driver.DriverBase
import at.rocworks.gateway.core.driver.MonitoredItem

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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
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

    private val isS7 = url.startsWith("s7", ignoreCase = true)

    private val poller = Plc4xPoller(logger, url, pollingTime, pollingTimeout, pollingOldNew, retryWaitTime,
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

    override fun shutdown() {
        disconnect()
    }

    override fun subscribeTopics(topics: List<Topic>): Map<Topic, Future<List<MonitoredItem>>> =
        topics.associateWith(::subscribeTopic)

    private fun subscribeTopic(topic: Topic): Future<List<MonitoredItem>> {
        logger.fine { "Subscribe topic [$topic]" }
        val current = plc
        val problem = when {
            topic.topicType != Topic.TopicType.Node -> "only node topics are supported"
            current == null -> "not connected"
            pollingTime <= 0 && isS7 -> "PLC4X has no subscriptions for S7 tags, please set Polling.Time"
            pollingTime <= 0 && current.metadata?.isSubscribeSupported != true -> "the connection has no subscriptions, please set Polling.Time"
            !isValidAddress(current, topic.topicNode) -> "invalid address"
            pollingTime > 0 -> poller.unsupported(topic.topicNode)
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
                value.getIndex(0).`object`
            }
            else -> value.`object`
        }
        return TopicValue(value = data)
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
        TODO("Not yet implemented")
    }

    override fun readHandler(message: Message<JsonObject>) {
        val node = message.body().getValue("NodeId")
        when {
            plc?.metadata?.isReadSupported == false -> {
                message.reply(JsonObject().put("Ok", false).put("Error", "Read not supported!"))
            }
            node != null && node is String -> {
                try {
                    if (!isConnected()) {
                        message.reply(JsonObject().put("Ok", false).put("Result", "Not connected!"))
                    } else {
                        val builder: PlcReadRequest.Builder = plc!!.readRequestBuilder()
                        builder.addTagAddress("value", node)
                        val request = builder.build()
                        val response = request.execute()
                        response.orTimeout(readTimeout, TimeUnit.MILLISECONDS)
                        response.whenComplete { readResponse, throwable ->
                            if (readResponse != null) {
                                try {
                                    val result = toValue(readResponse.getPlcValue("value")).encodeToJson()
                                    message.reply(JsonObject().put("Ok", true).put("Result", result))
                                } catch (e: Exception) {
                                    e.printStackTrace()
                                }
                            } else {
                                logger.severe("An error occurred: $throwable")
                                val result = JsonObject().put("Value", throwable.toString())
                                message.reply(JsonObject().put("Ok", false).put("Result", result))
                            }
                        }
                    }
                } catch (e: Exception)  {
                    val result = JsonObject().put("Value", e.message)
                    message.reply(JsonObject().put("Ok", false).put("Result", result))
                }
            }
            node != null && node is JsonArray -> {
                message.reply(JsonObject().put("Ok", false))
            }
            else -> {
                val err = String.format("Invalid format in read request!")
                message.reply(JsonObject().put("Ok", false))
                logger.severe(err)
            }
        }
    }

    override fun writeHandler(message: Message<JsonObject>) {
        val node = message.body().getValue("NodeId")
        when {
            plc?.metadata?.isWriteSupported == false -> {
                message.reply(JsonObject().put("Ok", false).put("Error", "Write not supported!"))
            }
            node != null && node is String -> {
                val value = message.body().getString("Value", "")
                writeValueAsync(node, value).onComplete {
                    message.reply(JsonObject().put("Ok", it.succeeded() && it.result()))
                }
            }
            node != null && node is JsonArray -> {
                logger.warning("Write of array not yet implemented!")
            }
            else -> {
                val err = String.format("Invalid format in write request!")
                message.reply(JsonObject().put("Ok", false))
                logger.severe(err)
            }
        }
    }

    private fun isConnected() = plc != null && plc!!.isConnected

    private fun writeValueAsync(node: String, value: Any): Future<Boolean> {
        val promise = Promise.promise<Boolean>()
        promise.future().onComplete { if (it.result() != true) countWrite(false) }
        try {
            if (!isConnected()) {
                promise.complete(false)
            } else {
                val builder: PlcWriteRequest.Builder = plc!!.writeRequestBuilder()
                builder.addTagAddress("value", node, value)
                val request = builder.build()
                val response = request.execute()
                response.orTimeout(writeTimeout, TimeUnit.MILLISECONDS)
                response.whenComplete { writeResponse, throwable ->
                    if (writeResponse != null) {
                        logger.finest { "Write response [${writeResponse.getResponseCode("value")}]" }
                        promise.complete(true)
                        countWrite(writeResponse.getResponseCode("value") == PlcResponseCode.OK)
                    } else {
                        logger.severe("Write error [$throwable]")
                        promise.complete(false)
                    }
                }
            }
        } catch (e: Exception) {
            logger.severe("Write exception [${e.message}]")
            promise.complete(false)
        }
        return promise.future()
    }

    override fun browseHandler(message: Message<JsonObject>) {
        TODO("Not yet implemented")
    }

    override fun schemaHandler(message: Message<JsonObject>) {
        TODO("Not yet implemented")
    }

    override fun getComponentGroup(): ComponentGroup {
        return ComponentGroup.Driver
    }
}
