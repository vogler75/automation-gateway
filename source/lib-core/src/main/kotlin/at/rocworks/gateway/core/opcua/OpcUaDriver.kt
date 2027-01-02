package at.rocworks.gateway.core.opcua

import at.rocworks.gateway.core.data.BrowsePath
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicStatus
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.driver.DriverBase
import at.rocworks.gateway.core.driver.MonitoredItem
import at.rocworks.gateway.core.driver.WriteException
import at.rocworks.gateway.core.opcua.driver.OpcUaEvents
import at.rocworks.gateway.core.opcua.driver.OpcUaGapFiller
import at.rocworks.gateway.core.opcua.driver.OpcUaHistoryReader
import at.rocworks.gateway.core.opcua.driver.OpcUaMonitoredItem
import at.rocworks.gateway.core.opcua.driver.OpcUaStructures
import at.rocworks.gateway.core.opcua.driver.OpcUaValueConverter
import at.rocworks.gateway.core.opcua.driver.OpcUaValueReader
import at.rocworks.gateway.core.opcua.driver.OpcUaValueType
import at.rocworks.gateway.core.opcua.driver.OpcUaVariableTypes
import at.rocworks.gateway.core.service.SubscribeRetry
import com.google.common.cache.CacheBuilder
import com.google.common.cache.CacheLoader
import com.google.common.cache.LoadingCache
import com.google.common.util.concurrent.UncheckedExecutionException
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.buffer.Buffer
import io.vertx.core.eventbus.Message
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.eclipse.milo.opcua.sdk.client.OpcUaClient
import org.eclipse.milo.opcua.sdk.client.OpcUaClientConfigBuilder
import org.eclipse.milo.opcua.sdk.client.SessionActivityListener
import org.eclipse.milo.opcua.sdk.client.UaSession
import org.eclipse.milo.opcua.sdk.client.identity.AnonymousProvider
import org.eclipse.milo.opcua.sdk.client.identity.IdentityProvider
import org.eclipse.milo.opcua.sdk.client.identity.UsernameProvider
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaMonitoredItem as MiloMonitoredItem
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription.SubscriptionListener
import org.eclipse.milo.opcua.sdk.client.model.objects.ServerTypeNode
import org.eclipse.milo.opcua.sdk.client.nodes.UaNode
import org.eclipse.milo.opcua.stack.core.*
import org.eclipse.milo.opcua.stack.core.Stack as MiloStack
import org.eclipse.milo.opcua.stack.core.UaServiceFaultException
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy
import org.eclipse.milo.opcua.stack.core.types.builtin.*
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.*
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.*
import org.eclipse.milo.opcua.stack.core.types.enumerated.*
import org.eclipse.milo.opcua.stack.core.types.structured.*
import org.eclipse.milo.opcua.stack.core.util.EndpointUtil
import org.eclipse.milo.opcua.stack.core.util.ExecutionQueue
import java.io.File
import java.security.Security
import java.time.Duration
import java.time.Instant
import java.util.*
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Predicate
import kotlin.concurrent.thread


class OpcUaDriver(config: JsonObject) : DriverBase(config) {
    companion object {
        private const val MIN_REPEATED_LIMIT = 100_000
        private const val REPEATED_PER_NODE = 10
        private const val STRUCTURE_RETRY_MS = 500L
        private const val MIN_EVENT_QUEUE_SIZE = 10_000
        private const val MAX_NOTIFICATIONS_WITH_EVENTS = 200
        private const val DEFAULT_HISTORY_VALUES = 10_000
        private const val MAX_HISTORY_VALUES = 100_000
        private const val MAX_HISTORY_TIME = 20_000L // ms, the clients wait for 30 seconds
    }

    override fun getType() = Topic.SystemType.Opc

    private val endpointUrl: String = config.getString("EndpointUrl", "")
    private val updateEndpointUrl: Boolean = config.getBoolean("UpdateEndpointUrl", false)

    private val securityPolicy: SecurityPolicy?
    private val identityProvider: IdentityProvider

    private val requestTimeout: Int = config.getInteger("RequestTimeout", 5000)
    private val connectTimeout: Int = config.getInteger("ConnectTimeout", 5000)
    private val keepAliveFailuresAllowed: Int = config.getInteger("KeepAliveFailuresAllowed", 0)
    private val subscriptionSamplingInterval: Double = config.getDouble("SubscriptionSamplingInterval", 0.0)

    private val monitoringParametersBufferSize : UInteger
    private val monitoringParametersBufferSizeDef = 100

    private val monitoringParametersSamplingInterval : Double
    private val monitoringParametersSamplingIntervalDef = 0.0

    private val monitoringParametersDiscardOldest : Boolean
    private val monitoringParametersDiscardOldestDef = false

    private val dataChangeTrigger : DataChangeTrigger
    private val dataChangeTriggerDef = DataChangeTrigger.StatusValueTimestamp

    private val writeParameterQueueSize : Int
    private val writeParameterQueueSizeDef = 1000

    private val writeParametersBlockSize : Int
    private val writeParametersBlockSizeDef = 100

    private val writeParametersWithTime : Boolean
    private val writeParametersWithTimeDef = false

    private val historyFillGaps : Boolean
    private val historyMaxGapHours : Int
    private val historyMaxGapHoursDef = 24
    private val historyParallelNodes : Int
    private val historyParallelNodesDef = 5
    private val historyPageSize : Int
    private val historyPageSizeDef = 1000

    private val writeSchemaToFile: Boolean = config.getBoolean("WriteSchemaToFile", false)
    private val browseProperties: Boolean = config.getBoolean("BrowseProperties", false)

    private var client: OpcUaClient? = null
    @Volatile private var subscription: OpcUaSubscription? = null

    private val defaultRetryWaitTime = 5000

    private var pathNodeIdCache: LoadingCache<String, List<Pair<NodeId, String>>>

    init {
        val securityPolicyName = config.getString("SecurityPolicy", null)
        val securityPolicyConf = config.getString("SecurityPolicyUri", null)
        securityPolicy = if (securityPolicyName != null) SecurityPolicy.fromUri("http://opcfoundation.org/UA/SecurityPolicy#$securityPolicyName")
                         else if (securityPolicyConf != null) SecurityPolicy.fromUri(securityPolicyConf) else null
        identityProvider = if (config.containsKey("UsernameProvider")) {
            val value = config.getJsonObject("UsernameProvider") as JsonObject
            UsernameProvider(value.getString("Username"), value.getString("Password"))
        } else AnonymousProvider()
        logger.fine {"RequestTimeout: [${requestTimeout}] " +
            "ConnectTimeout: [${connectTimeout}] " +
            "KeepAliveFailuresAllowed: [${keepAliveFailuresAllowed}] " +
            "SubscriptionSamplingInterval [${subscriptionSamplingInterval}]"}

        val monitoringParameters = config.getJsonObject("MonitoringParameters")
        monitoringParametersBufferSize = uint(monitoringParameters?.getInteger("BufferSize", monitoringParametersBufferSizeDef) ?: monitoringParametersBufferSizeDef)
        monitoringParametersSamplingInterval = monitoringParameters?.getDouble("SamplingInterval", monitoringParametersSamplingIntervalDef) ?: monitoringParametersSamplingIntervalDef
        monitoringParametersDiscardOldest = monitoringParameters?.getBoolean("DiscardOldest", monitoringParametersDiscardOldestDef) ?: monitoringParametersDiscardOldestDef
        val dataChangeFilterStr = monitoringParameters?.getString("DataChangeTrigger")
        dataChangeTrigger = if (dataChangeFilterStr == null) dataChangeTriggerDef else {
            DataChangeTrigger.valueOf(dataChangeFilterStr)
        }
        logger.fine {"MonitoringParameters: "+
                "BufferSize=$monitoringParametersBufferSize " +
                "SamplingInterval=$monitoringParametersSamplingInterval " +
                "DiscardOldest=$monitoringParametersDiscardOldest "+
                "DataChangeTrigger=$dataChangeTrigger"}

        val writeParameters = config.getJsonObject("WriteParameters")
        writeParameterQueueSize = writeParameters?.getInteger("QueueSize", writeParameterQueueSizeDef) ?: writeParameterQueueSizeDef
        writeParametersBlockSize = writeParameters?.getInteger("BlockSize", writeParametersBlockSizeDef) ?: writeParametersBlockSizeDef
        writeParametersWithTime = writeParameters?.getBoolean("WithTime", writeParametersWithTimeDef) ?: writeParametersWithTimeDef
        logger.fine {"WriteParameters: "+
                "QueueSize=$writeParameterQueueSize "+
                "BlockSize=$writeParametersBlockSize "+
                "WithTime=$writeParametersWithTime "}

        val historyParameters = config.getJsonObject("HistoryParameters") ?: JsonObject()
        historyFillGaps = historyParameters.getBoolean("FillGaps", false)
        historyMaxGapHours = maxOf(historyParameters.getInteger("MaxGapHours", historyMaxGapHoursDef), 1)
        historyParallelNodes = maxOf(historyParameters.getInteger("ParallelNodes", historyParallelNodesDef), 1)
        historyPageSize = maxOf(historyParameters.getInteger("PageSize", historyPageSizeDef), 1)
        logger.fine {"HistoryParameters: "+
                "FillGaps=$historyFillGaps "+
                "MaxGapHours=$historyMaxGapHours "+
                "ParallelNodes=$historyParallelNodes "+
                "PageSize=$historyPageSize"}

        val addressCache = config.getJsonObject("AddressCache") ?: JsonObject()
        val maximumSize = addressCache.getLong("MaximumSize", 1000)
        val expireAfterSeconds = addressCache.getLong("ExpireAfterSeconds", 60)

        logger.fine {"AddressCache: "+
                "MaximumSize=$maximumSize " +
                "ExpireAfterSeconds=$expireAfterSeconds"}

        pathNodeIdCache = CacheBuilder.newBuilder()
            .maximumSize(maximumSize)
            .expireAfterAccess(Duration.ofSeconds(expireAfterSeconds))
            .build(
                object : CacheLoader<String, List<Pair<NodeId, String>>>() {
                    override fun load(id: String): List<Pair<NodeId, String>> {
                        return browsePath(id)
                    }
                }
            )

        logger.fine { "Application Uri: ${KeyStoreLoader.APPLICATION_URI}" }
    }

    val writeGetTime = if (writeParametersWithTime) { -> DateTime.nowNanos() } else { -> null }

    private fun endpointFilter(): Predicate<EndpointDescription> {
        return Predicate { e: EndpointDescription ->
            securityPolicy == null || e.securityPolicyUri == securityPolicy.uri
        }
    }

    private fun endpointUpdater(endpoint: EndpointDescription): EndpointDescription {
        return if (updateEndpointUrl) {
            val parts = endpointUrl.split("://", ":", "/")
            when {
                parts.size == 1 -> {
                    logger.fine { "Update endpoint to host [${parts[1]}]!" }
                    EndpointUtil.updateUrl(endpoint, parts[1])
                }
                parts.size > 1 -> {
                    logger.fine { "Update endpoint to host [${parts[1]}] and port [${parts[2]}]!" }
                    EndpointUtil.updateUrl(endpoint, parts[1], parts[2].toInt())
                }
                else -> {
                    logger.warning("Cannot split endpoint url [${endpoint.endpointUrl}]")
                    endpoint
                }
            }
        } else {
            endpoint
        }
    }

    private val subscriptionListener: SubscriptionListener = object : SubscriptionListener {
        override fun onStatusChanged(subscription: OpcUaSubscription, status: StatusCode) {
            logger.info("onStatusChanged: $status")
            // The server has ended it during a connection loss, but has kept the session
            if (status.value == StatusCodes.Bad_Timeout) restoreSubscription(subscription, subscribeRetry.first)
        }

        override fun onNotificationDataLost(subscription: OpcUaSubscription) {
            logger.warning("Notifications of the server are lost, values and events can be missing")
            gapFiller?.notificationsLost()
            subscription.monitoredItems.forEach { item -> (item.userObject.orElse(null) as? RequiredRefresh)?.request(item) }
        }

        override fun onTransferFailed(subscription: OpcUaSubscription, statusCode: StatusCode) {
            logger.warning("onTransferFailed: $statusCode")
            restoreSubscription(subscription, subscribeRetry.first)
        }
    }

    override fun connect(): Future<Boolean> {
        startWriter()
        gapFiller = if (historyFillGaps) OpcUaGapFiller(context, logger, historyReader, historyMaxGapHours, historyParallelNodes, historyPageSize, GapConnection()) else null
        return createClientAsync().compose {
            client!!.addSessionActivityListener(sessionListener(client!!))
            connectClientAsync()
        }.compose {
            if (stopped) return@compose Future.failedFuture("Driver is stopped")
            client!!.addFaultListener { fault -> if (!stopped) logger.warning("Service Fault: $fault") }
            createSubscription()
        }
    }

    private fun sessionListener(current: OpcUaClient) = object : SessionActivityListener {
        override fun onSessionActive(session: UaSession) {
            variableTypes.clear() // the server can have other types now
            if (client !== current) return
            connectionStatus.connected()
            gapFiller?.connected()
        }

        override fun onSessionInactive(session: UaSession) {
            if (client !== current) return
            connectionStatus.disconnected("Session is not active anymore")
            gapFiller?.disconnected()
        }

        override fun onSessionAttemptFailed(step: SessionActivityListener.AttemptStep, error: Throwable) {
            if (client === current) connectionStatus.disconnected(error)
        }
    }

    /** A subscription that the server has not kept has no id anymore, then the values follow with the new one. */
    override fun areValuesCurrent() = super.areValuesCurrent() && subscription?.subscriptionId?.isPresent == true

    private fun browseSchema(nodeId: String): JsonArray {
        logger.fine { "Start object browsing [${nodeId}]..." }
        val tree = browseNode(NodeId.parse(nodeId), recursive = true)
        logger.fine { "Object browsing finished [${nodeId}]." }
        if (writeSchemaToFile) {
            File("schema-${id}.json".lowercase()).writeText(tree.encodePrettily())
        }
        return tree
    }

    override fun disconnect(): Future<Boolean> {
        writer = null
        val current = client ?: return Future.succeededFuture(true)
        return Future.fromCompletionStage(current.disconnectAsync()).map(true)
    }

    private fun createSubscription(): Future<Boolean> {
        val next = OpcUaSubscription(client!!, subscriptionSamplingInterval)
        next.setSubscriptionListener(subscriptionListener)
        return Future.fromCompletionStage(next.createAsync(), context).map {
            // Both in one step, so that every topic is subscribed either on the old or on the new subscription
            subscription = next
            gapFiller?.subscriptionLost()
            pathNodeIdCache.invalidateAll() // the server can have other nodes now
            resubscribe(valuesFollow = true)
            true
        }
    }

    private fun restoreSubscription(lost: OpcUaSubscription, delay: Long) {
        context.runOnContext {
            if (stopped || subscription !== lost) return@runOnContext
            createSubscription().onFailure {
                logger.severe("Cannot restore subscription, try again: $it")
                connectionStatus.error(it)
                vertx.setTimer(delay) { restoreSubscription(lost, subscribeRetry.next(delay)) }
            }
        }
    }

    private fun createClientAsync(): Future<Boolean> {
        val promise = Promise.promise<Boolean>()
        createClientThread(promise)
        return promise.future()
    }

    private fun createClientThread(promise: Promise<Boolean>) {
        if (stopped) return promise.fail("Driver is stopped")
        thread {
            try {
                client = OpcUaClient.create(
                    endpointUrl,
                    { endpoints: List<EndpointDescription> ->
                        endpoints.stream()
                            .filter(endpointFilter())
                            .map { endpoint: EndpointDescription -> endpointUpdater(endpoint) }
                            .findFirst()
                    },
                    { transport -> transport.setConnectTimeout(uint(connectTimeout)) }
                ) { configBuilder: OpcUaClientConfigBuilder ->
                    configBuilder
                        .setApplicationName(LocalizedText.english(KeyStoreLoader.APPLICATION_NAME))
                        .setApplicationUri(KeyStoreLoader.APPLICATION_URI)
                        .setCertificateIdentity(
                            KeyStoreLoader.keyStoreLoader.clientKeyPair,
                            *KeyStoreLoader.keyStoreLoader.clientCertificateChain
                        )
                        .setIdentityProvider(identityProvider)
                        .setRequestTimeout(uint(requestTimeout))
                        .setKeepAliveFailuresAllowed(uint(keepAliveFailuresAllowed))
                }.also(structures::prepare)
                logger.fine { "OpcUaClient created." }
                promise.complete(true)
            } catch (e: UaException) {
                logger.severe("OpcUaClient create failed! Wait and retry... " + e.message)
                connectionStatus.disconnected(e)
                vertx.setTimer(defaultRetryWaitTime.toLong()) { createClientThread(promise) }
            } catch (e: Exception) {
                promise.fail(e)
            }
        }
    }

    private fun connectClientAsync(): Future<Boolean> {
        val promise = Promise.promise<Boolean>()
        connectClient(promise)
        return promise.future()
    }

    private fun connectClient(promise: Promise<Boolean>) {
        if (stopped) {
            promise.fail("Driver is stopped")
        } else if (client == null) {
            promise.fail("ConnectClientAsync where client==null!")
        } else {
            client!!.connectAsync().whenComplete { _, e ->
                if (e == null) {
                    logger.info("OpcUaClient connected [${id}] [${endpointUrl}]")
                    if (stopped) client!!.disconnectAsync() // it was stopped during this attempt
                    promise.complete(true)
                } else {
                    logger.info("OpcUaClient connect failed! Wait and retry... " + e.message)
                    connectionStatus.disconnected(e)
                    vertx.setTimer(defaultRetryWaitTime.toLong()) { connectClient(promise) }
                }
            }
        }
    }

    private fun rdToNodeId(rd: ReferenceDescription): NodeId {
        return rd.nodeId.toNodeId(client!!.namespaceTable).get()
    }

    override fun browseHandler(message: Message<JsonObject>) {
        // Not ordered, a large subscription can keep the other worker busy
        vertx.executeBlocking(Callable {
            val node = message.body().getString("NodeId", "")
            val startNodeId = NodeId.parseOrNull(node) ?: throw Exception("Browse of [$node] failed: Invalid node id")
            if (!connectionStatus.isConnected) throw Exception("Browse failed: not connected")
            val reverse = message.body().getBoolean("Reverse", false)
            browseNode(startNodeId, recursive = reverse, reverse = reverse, maxWait = requestTimeout + 1000L)
        }, false).onSuccess {
            message.reply(JsonObject().put("Ok", true).put("Result", it))
        }.onFailure {
            val error = it.message ?: it.toString()
            logger.warning(error)
            message.reply(JsonObject().put("Ok", false).put("Error", error))
        }
    }

    private fun getNodeData(nodeId: NodeId): JsonObject {
        val node: UaNode = client!!.addressSpace.getNode(nodeId)
        val item = JsonObject()
        item.put("NodeId", nodeId.toParseableString())
        item.put("NodeClass", node.readNodeClass().toString())
        item.put("BrowseName", node.readBrowseName().name)
        item.put("DisplayName", node.readDisplayName().text)
        return item
    }

    override fun schemaHandler(message: Message<JsonObject>) {
        val body = message.body()
        val nodeIds = if (body.containsKey("NodeId")) listOf(body.getString("NodeId"))
        else body.getJsonArray("NodeIds") ?: JsonArray(listOf("i=85"))
        thread {
            try {
                val schema = JsonArray()
                nodeIds.filterIsInstance<String>().forEach { nodeId ->
                    logger.fine { "Browse from NodeId [${nodeId}]" }
                    val item = getNodeData(NodeId.parse(nodeId))
                    item.put("Nodes", browseSchema(nodeId))
                    schema.add(item)
                }
                message.reply(schema)
            } catch (e: Exception) {
                message.fail(-1, "Reading the schema failed: ${e.message ?: e}")
            }
        }
    }

    override fun getComponentGroup(): ComponentGroup {
        return ComponentGroup.Driver
    }

    override fun subscribeTopics(topics: List<Topic>): Map<Topic, Future<List<MonitoredItem>>> {
        val current = subscription
        val promises = topics.associateWith { Promise.promise<List<MonitoredItem>>() }

        // Milo synchronizes monitored items with a blocking call. Serialize changes on a worker.
        fun subscribe(topics: List<Topic>, action: (OpcUaSubscription) -> Unit) {
            context.executeBlocking(Callable {
                if (stopped) throw Exception("Driver is stopped")
                action(current ?: throw Exception("Missing OPC UA subscription"))
            }).onFailure { e -> topics.forEach { promises.getValue(it).tryFail(e) } }
        }

        val (events, values) = topics.partition { it.topicType == Topic.TopicType.Event }
        events.forEach { topic ->
            subscribe(listOf(topic)) { subscribeEvents(it, topic, promises.getValue(topic)) }
        }
        val (nodes, paths) = values.partition { it.topicType == Topic.TopicType.Node }
        if (nodes.isNotEmpty()) subscribe(nodes) { subscribeNodes(it, nodes, promises) }
        paths.forEach { topic ->
            subscribe(listOf(topic)) { promises.getValue(topic).complete(subscribePath(it, topic)) }
        }
        return promises.mapValues { it.value.future() }
    }

    private fun writeValue(node: String, value: Any?, status: StatusCode = StatusCode.GOOD): Future<Boolean> {
        val request = createWriteRequest(node, value, status)
        writeValuesQueued(listOf(request))
        return request.promise.future()
    }

    /** The promise has failed already if the node id is not valid. */
    private fun createWriteRequest(node: String?, value: Any?, status: StatusCode = StatusCode.GOOD): WriteRequest {
        val nodeId = node?.let(NodeId::parseOrNull)
        val request = WriteRequest(nodeId ?: NodeId.NULL_VALUE, value, status, writeGetTime(), Promise.promise())
        request.promise.future().onComplete { countWrite(it.succeeded()) }
        if (nodeId == null) writeFailed(request, "Write to [$node] failed: Invalid node id")
        return request
    }

    private fun writeFailed(request: WriteRequest, message: String) {
        logger.warning(message)
        request.promise.fail(WriteException(message))
    }

    override fun publishTopic(topic: Topic, value: Buffer): Future<Boolean> =
        if (topic.topicType == Topic.TopicType.Event) refuseWrite(topic) else writeValue(topic.topicNode, value)

    override fun publishTopic(topic: Topic, value: TopicValue): Future<Boolean> {
        if (topic.topicType == Topic.TopicType.Event) return refuseWrite(topic)
        val status = if (value.isStatusGood()) StatusCode.GOOD else OpcUaValueConverter.toStatusCode(value.statusCode)
        return writeValue(topic.topicNode, value.value, status)
    }

    private fun refuseWrite(topic: Topic): Future<Boolean> {
        val message = "Write to [${topic.topicName}] failed: Events can't be written"
        logger.warning(message)
        countWrite(false)
        return Future.failedFuture(WriteException(message))
    }

    private class WriteRequest(val nodeId: NodeId, val value: Any?, val status: StatusCode, val time: DateTime?, val promise: Promise<Boolean>)

    private val writeValueQueue = ArrayBlockingQueue<List<WriteRequest>>(writeParameterQueueSize) // a batch is one entry
    private val variableTypes = OpcUaVariableTypes()

    private val structures = OpcUaStructures(logger)
    private val structureQueue = ExecutionQueue(MiloStack.sharedExecutor())
    private val structureReadQueue = ExecutionQueue(MiloStack.sharedExecutor()) // requests don't wait for a new connection
    private val queuedValues = ConcurrentHashMap<String, Int>() // the number of values in the queue by topic name

    @Volatile private var writer: Thread? = null

    private fun startWriter() {
        thread(start = false, isDaemon = true) {
            while (writer === Thread.currentThread() && !stopped) {
                val requests = ArrayList<WriteRequest>()
                var got = writeValueQueue.poll(1, TimeUnit.SECONDS)?.let(requests::addAll) ?: false
                while (got && requests.size < writeParametersBlockSize) {
                    got = writeValueQueue.poll()?.let(requests::addAll) ?: false
                }
                requests.chunked(maxOf(writeParametersBlockSize, 1)).forEach { block ->
                    try {
                        writeValues(client!!, block)
                    } catch (e: Exception) {
                        logger.warning("Write value threw exception [${e.message}]")
                        block.forEach { it.promise.tryFail(WriteException("Write to [${it.nodeId.toParseableString()}] failed: ${e.message}")) }
                    }
                }
            }
            if (stopped) generateSequence { writeValueQueue.poll() }.flatten().forEach {
                it.promise.tryFail(WriteException("Write to [${it.nodeId.toParseableString()}] failed: The driver is stopped"))
            }
        }.also {
            writer = it
            it.start()
        }
    }

    /** The types are read here and not before the queue, so that the values are written in the order of the requests. */
    private fun writeValues(client: OpcUaClient, requests: List<WriteRequest>) {
        val known = requests.map { it.nodeId }.filterTo(HashSet(), variableTypes::contains)
        val repeat = HashSet<WriteRequest>()

        fun fail(request: WriteRequest, reason: String?, canRepeat: Boolean) {
            if (canRepeat && request.nodeId in known) { // the node can have another type now
                variableTypes.remove(request.nodeId)
                repeat.add(request)
                return
            }
            writeFailed(request, "Write to [${request.nodeId.toParseableString()}] failed: $reason")
        }

        val types = variableTypes.get(client, requests.map { it.nodeId })
        val currentValues = variableTypes.readValues(client, types.filterValues { it.getOrNull()?.type?.isAbstract == true }.keys.toList())
        val held = HashSet<NodeId>()
        val writes = requests.mapNotNull { request ->
            if (request.nodeId in held) { // must not overtake the one that is repeated
                repeat.add(request)
                return@mapNotNull null
            }
            val type = types.getValue(request.nodeId)
            try {
                val variable = type.getOrThrow()
                val current = currentValues[request.nodeId] ?: OpcUaValueConverter.NO_VALUE
                val variant = OpcUaValueConverter.toVariant(request.value, variable.type, variable.valueRank, current)
                Pair(request, DataValue(variant, request.status, request.time))
            } catch (e: Exception) {
                fail(request, e.message, type.isSuccess)
                if (request in repeat) held.add(request.nodeId)
                null
            }
        }
        val results = if (writes.isEmpty()) emptyList() else client.writeValues(writes.map { it.first.nodeId }, writes.map { it.second })
        check(results.size == writes.size) { "The server returned ${results.size} instead of ${writes.size} results" }
        val lastWritten = HashMap<NodeId, Int>()
        results.forEachIndexed { index, result -> if (result.isGood) lastWritten[writes[index].first.nodeId] = index }
        writes.zip(results).forEachIndexed { index, (write, result) ->
            val (request, dataValue) = write
            if (result.isGood) request.promise.complete(true)
            else fail(
                request,
                "${OpcUaVariableTypes.statusText(result)} for ${dataValue.value.dataType.map { it.name }.orElse("")} [${OpcUaValueConverter.shorten(request.value)}]",
                result.value == StatusCodes.Bad_TypeMismatch && index > (lastWritten[request.nodeId] ?: -1) // never over a newer value
            )
        }
        if (repeat.isNotEmpty()) writeValues(client, requests.filter { it in repeat })
    }

    private var lastWriteFailures = 0
    private fun writeValuesQueued(requests: List<WriteRequest>) {
        val open = requests.filter { !it.promise.future().isComplete }
        if (open.isEmpty()) return
        try {
            writeValueQueue.add(open)
            if (lastWriteFailures > 0) {
                logger.severe("Add to write queue: Ok [${lastWriteFailures} missed writes]")
                lastWriteFailures = 0
            }
        } catch (e: IllegalStateException) {
            if (lastWriteFailures == 0) {
                logger.severe("Add to write queue: ${e.message}")
            }
            lastWriteFailures++
            open.forEach { it.promise.fail(WriteException("Write to [${it.nodeId.toParseableString()}] failed: ${e.message}")) }
        }
    }

    override fun readServerInfo(): JsonObject {
        val result = JsonObject()
        val serverNode = client!!.addressSpace.getObjectNode(
            NodeIds.Server,
            NodeIds.ServerType
        ) as ServerTypeNode

        // Read properties of the Server object...
        val server = JsonArray()
        val namespace = JsonArray()
        result.put("Server", server)
        result.put("Namespace", namespace)
        serverNode.serverArray.forEach { server.add(it) }
        Arrays.stream(serverNode.namespaceArray).forEach { namespace.add(it) }
        val serverStatusNode = serverNode.serverStatusNode
        result.put("BuildInfo", serverStatusNode.buildInfo.toString())
        result.put("StartTime", serverStatusNode.startTime.javaInstant.toString())
        result.put("CurrentTime", serverStatusNode.currentTime.javaInstant.toString())
        result.put("ServerStatus", serverStatusNode.state.toString())
        return result
    }

    override fun readHandler(message: Message<JsonObject>) {
        val node = message.body().getValue("NodeId")
        val nodes = when (node) {
            is String -> listOf(node)
            is JsonArray -> node.toList()
            else -> return message.fail(-1, "Invalid NodeId in read request")
        }
        val nodeIds = nodes.map { (it as? String)?.let(NodeId::parseOrNull) }
        val errors = nodes.zip(nodeIds) { name, nodeId -> if (nodeId == null) "Read of [$name] failed: Invalid node id" else null }
        val failed = errors.any { it != null }
        if (failed) logger.warning(errors.first { it != null })

        fun reply(values: List<DataValue>, session: OpcUaStructures.Session?, mayRead: Boolean) {
            val remaining = values.iterator()
            val results = nodeIds.map { if (it == null) null else fromDataValue(remaining.next(), session, mayRead).withJsonValue().encodeToJson() }
            val reply = JsonObject().put("Ok", !failed).put("Result", if (node is String) results.single() else JsonArray(results))
            if (failed) reply.put("Error", if (node is String) errors.single() else JsonArray(errors))
            message.reply(reply)
        }

        try {
            val valid = nodeIds.filterNotNull()
            if (valid.isEmpty()) return reply(emptyList(), null, false)
            client!!.readValuesAsync(0.0, TimestampsToReturn.Both, valid)
                .orTimeout(requestTimeout + 1000L, TimeUnit.MILLISECONDS) // without a session Milo waits for the next attempt to connect
                .whenComplete { values, error ->
                    val session = structures.session
                    fun complete(mayRead: Boolean) = try {
                        if (error == null) reply(values, session, mayRead) else message.fail(-1, "Read failed: ${error.message ?: "no answer"}")
                    } catch (e: OpcUaStructures.NotReadException) {
                        throw e
                    } catch (e: Throwable) {
                        message.fail(-1, "Read failed: ${e.message ?: e}")
                    }
                    try {
                        complete(mayRead = false)
                    } catch (e: OpcUaStructures.NotReadException) {
                        structureReadQueue.submit { complete(mayRead = true) }
                    }
                }
        } catch (e: Exception) {
            message.fail(-1, "Read failed: ${e.message ?: e}")
        }
    }

    private val historyReader = OpcUaHistoryReader({ client }, requestTimeout + 1000L)

    /** Null if it is not wanted. Gaps are forgotten when the driver is stopped. */
    @Volatile internal var gapFiller: OpcUaGapFiller? = null
        private set

    private inner class GapConnection : OpcUaGapFiller.Connection {
        override val isConnected get() = connectionStatus.isConnected
        override val isStopped get() = stopped
        override fun getLoggers(topic: Topic) = this@OpcUaDriver.getLoggers(topic)
        override fun send(logger: String, values: List<DataPoint>) = eventBus.requestAddMissedValues(vertx, logger, values)
        override fun convert(values: List<DataValue>): CompletableFuture<List<TopicValue>> {
            val session = structures.session
            return fromDataValues(values).thenApply {
                if (structures.session !== session) throw OpcUaStructures.ConnectionLostException(null) // can be read again in the new one
                it
            }
        }
        override fun readServerTime(): CompletableFuture<DateTime> =
            client!!.readValuesAsync(0.0, TimestampsToReturn.Neither, listOf(NodeIds.Server_ServerStatus_CurrentTime))
                .orTimeout(requestTimeout + 1000L, TimeUnit.MILLISECONDS)
                .thenApply { it.single().value.value as DateTime }
    }

    override fun historyHandler(message: Message<JsonObject>) {
        val request = message.body()
        val node = request.getString("NodeId", "")
        fun fail(error: Throwable) {
            val text = "History of [$node] failed: ${OpcUaHistoryReader.causeOf(error).let { it.message ?: it.toString() }}"
            logger.warning(text)
            message.reply(JsonObject().put("Ok", false).put("Error", text))
        }
        try {
            val nodeId = NodeId.parseOrNull(node) ?: throw Exception("Invalid node id")
            val start = Instant.parse(request.getString("From"))
            val end = Instant.parse(request.getString("To"))
            if (start > end) throw Exception("The start [$start] is after the end [$end]")
            val maxValues = request.getInteger("MaxValues") ?: DEFAULT_HISTORY_VALUES
            if (maxValues < 1) throw Exception("MaxValues must be greater than 0")
            if (!connectionStatus.isConnected) throw Exception("not connected")
            readHistory(nodeId, DateTime(start), DateTime(end), minOf(maxValues, MAX_HISTORY_VALUES)).thenCompose { (values, incomplete) ->
                fromDataValues(values).thenAccept { results ->
                    val reply = JsonObject().put("Ok", true).put("Result", JsonArray(results.map { it.withJsonValue().encodeToJson() }))
                    if (incomplete != null) reply.put("Error", "History of [$node] is not complete: $incomplete")
                    message.reply(reply)
                }
            }.exceptionally {
                fail(it)
                null
            }
        } catch (e: Exception) {
            fail(e)
        }
    }

    /** Returns the values sorted by time, and the reason if some are missing at the end. */
    private fun readHistory(nodeId: NodeId, start: DateTime, end: DateTime, maxValues: Int): CompletableFuture<Pair<List<DataValue>, String?>> {
        val deadline = System.nanoTime() + MAX_HISTORY_TIME * 1_000_000
        val values = ArrayList<DataValue>()
        val range = historyReader.Range(nodeId, start, end)

        fun finish(reason: String?): CompletableFuture<Pair<List<DataValue>, String?>> =
            CompletableFuture.completedFuture(Pair(values.sortedBy { it.sourceTime?.utcTime ?: 0 }, reason))

        fun readNext(): CompletableFuture<Pair<List<DataValue>, String?>> {
            val remaining = (deadline - System.nanoTime()) / 1_000_000
            if (remaining <= 0) {
                range.release()
                return finish("Reading takes longer than [${MAX_HISTORY_TIME / 1000}] seconds")
            }
            val count = minOf(historyPageSize, maxValues - values.size + 1) // one more shows that there are others
            return range.next(count, remaining).handle { page, error ->
                if (error != null) return@handle if (values.isEmpty()) CompletableFuture.failedFuture(error)
                else finish(OpcUaHistoryReader.causeOf(error).let { it.message ?: it.toString() })
                page.filterTo(values) { (it.sourceTime?.utcTime ?: 0) <= end.utcTime }
                if (values.size > maxValues) {
                    range.release()
                    values.subList(maxValues, values.size).clear()
                    finish("There are more than [$maxValues] values, only the first ones are returned")
                } else if (range.isComplete) finish(null) else readNext()
            }.thenCompose { it }
        }

        return readNext().thenCompose { result ->
            if (result.first.isNotEmpty()) return@thenCompose CompletableFuture.completedFuture(result)
            historyReader.hasHistory(listOf(nodeId)).thenApply { if (it.single()) result else throw Exception("The node has no history that can be read") }
        }
    }

    override fun writeHandler(message: Message<JsonObject>) {
        when (val node = message.body().getValue("NodeId")) {
            is String -> {
                writeValue(node, message.body().getValue("Value") ?: "").onComplete {
                    val reply = JsonObject().put("Ok", it.succeeded() && it.result())
                    if (it.failed()) reply.put("Error", it.cause().message)
                    message.reply(reply)
                }
            }
            is JsonArray -> {
                val values = message.body().getValue("Value") as? JsonArray ?: JsonArray()
                val requests = node.mapIndexed { index, item ->
                    createWriteRequest(item as? String, if (index < values.size()) values.getValue(index) else null)
                }
                writeValuesQueued(requests)
                val results = requests.map { it.promise.future() }
                Future.join(results).onComplete {
                    val reply = JsonObject().put("Ok", JsonArray(results.map { it.succeeded() && it.result() }))
                    if (it.failed()) reply.put("Error", JsonArray(results.map { result -> result.cause()?.message }))
                    message.reply(reply)
                }
            }
            else -> {
                val err = String.format("Invalid format in write request!")
                message.reply(JsonObject().put("Ok", false).put("Error", err))
                logger.severe(err)
            }
        }
    }

    private fun subscribeNodes(current: OpcUaSubscription, topics: List<Topic>, promises: Map<Topic, Promise<List<MonitoredItem>>>) {
        val (valid, invalid) = topics.partition { NodeId.parseOrNull(it.topicNode) != null }
        invalid.forEach { promises.getValue(it).fail("Invalid node id") }
        val results = createMonitoredItems(current, valid)
        results.items.forEach { (topic, item) -> promises.getValue(topic).complete(listOf(item)) }
        results.errors.forEach { (topic, error) -> promises.getValue(topic).fail(error) }
    }

    /** At least one node of the path must work. */
    private fun subscribePath(current: OpcUaSubscription, topic: Topic): List<MonitoredItem> {
        logger.fine { "Subscribe path [${topic.topicPath}]" }
        val resolved = try {
            pathNodeIdCache.get(topic.topicPath)
        } catch (e: UncheckedExecutionException) {
            throw e.cause ?: e
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }.map { (nodeId, path) ->
            topic.copy(topicNode = nodeId.toParseableString(), browsePath = BrowsePath(path))
        }
        val results = createMonitoredItems(current, resolved)
        // Browse again the next time, otherwise a node that appears later is never found
        if (resolved.isEmpty() || results.errors.isNotEmpty()) pathNodeIdCache.invalidate(topic.topicPath)
        return itemsOfPath(topic, results)
    }

    private fun itemsOfPath(topic: Topic, results: MonitoredItemResults): List<MonitoredItem> {
        if (results.items.isEmpty() && results.errors.isEmpty()) throw Exception("No nodes found")
        val errors = results.errors.map { (node, error) -> "[${node.topicNode}] ($error)" }
        if (results.items.isEmpty()) throw Exception("No node works: " + SubscribeRetry.describe(errors))
        if (errors.isNotEmpty()) logger.warning("Failed to monitor nodes of [${topic.topicName}]: " + SubscribeRetry.describe(errors))
        return results.items.map { it.second }
    }

    private class MonitoredItemResults(val items: List<Pair<Topic, MonitoredItem>>, val errors: List<Pair<Topic, String>>)

    private fun createMonitoredItems(current: OpcUaSubscription, topics: List<Topic>): MonitoredItemResults {
        val filter = DataChangeFilter(dataChangeTrigger, uint(DeadbandType.None.value), 0.0)
        return createMonitoredItems(current, topics) { topic ->
            MiloMonitoredItem.newDataItem(NodeId.parse(topic.topicNode)).apply {
                setSamplingInterval(monitoringParametersSamplingInterval)
                setQueueSize(monitoringParametersBufferSize)
                setDiscardOldest(monitoringParametersDiscardOldest)
                setFilter(filter)
                val node = gapFiller?.getNode(topic)
                setDataValueListener { _, data ->
                    node?.received(data, isOutdated = subscription !== current)
                    valueConsumer(topic, data)
                }
            }
        }
    }

    private fun createMonitoredItems(current: OpcUaSubscription, topics: List<Topic>, createItem: (Topic) -> MiloMonitoredItem): MonitoredItemResults {
        val requested = topics.associateBy(createItem)
        val results = try {
            current.addMonitoredItems(requested.keys.toList())
            current.createMonitoredItems { it in requested }.associateBy { it.monitoredItem() }
        } catch (e: Exception) {
            current.removeMonitoredItems(requested.keys.toList())
            throw e
        }
        val items = ArrayList<Pair<Topic, MonitoredItem>>()
        val errors = ArrayList<Pair<Topic, String>>()
        requested.forEach { (item, topic) ->
            val result = results[item]
            if (result?.isGood == true) {
                items.add(Pair(topic, OpcUaMonitoredItem(item)))
            } else {
                current.removeMonitoredItem(item)
                errors.add(Pair(topic, result?.let { OpcUaVariableTypes.statusText(it.operationResult().orElse(it.serviceResult())) } ?: "No result"))
            }
        }
        return MonitoredItemResults(items, errors)
    }

    private fun subscribeEvents(current: OpcUaSubscription, topic: Topic, promise: Promise<List<MonitoredItem>>) {
        if (Topic.splitTopic(topic.topicPath.ifEmpty { topic.topicNode }).any { it == "#" || it == "+" }) throw Exception("Wildcards are not supported for events")
        val items = if (topic.topicPath.isEmpty()) {
            if (NodeId.parseOrNull(topic.topicNode) == null) throw Exception("Invalid node id")
            val results = createEventItems(current, listOf(topic))
            results.errors.firstOrNull()?.let { throw Exception(it.second) }
            results.items.map { it.second }
        } else {
            val nodes = browsePath(topic.topicPath, NodeClass.Object).map { (nodeId, path) ->
                topic.copy(topicNode = nodeId.toParseableString(), browsePath = BrowsePath(path))
            }
            itemsOfPath(topic, createEventItems(current, nodes))
        }
        promise.complete(items)
        // Conditions that have changed without a subscription send no event, for example during an outage
        context.runOnContext { items.forEach { refreshConditions(current, (it as OpcUaMonitoredItem).item) } }
    }

    private fun createEventItems(current: OpcUaSubscription, topics: List<Topic>): MonitoredItemResults {
        fun create(topics: List<Topic>, withConditions: Boolean) = createMonitoredItems(current, topics) { topic ->
            val refresh = RequiredRefresh(current)
            MiloMonitoredItem.newEventItem(NodeId.parse(topic.topicNode), OpcUaEvents.createFilter(withConditions)).apply {
                setQueueSize(uint(maxOf(monitoringParametersBufferSize.toLong(), MIN_EVENT_QUEUE_SIZE.toLong())))
                setDiscardOldest(monitoringParametersDiscardOldest)
                setUserObject(refresh)
                setEventValueListener { item, fields -> eventConsumer(topic, item, fields, refresh) }
            }
        }

        val errors = topics.associateWith(::checkEventNotifier)
        val valid = topics.filter { errors[it] == null }
        if (valid.isNotEmpty()) limitNotifications(current)
        val results = create(valid, withConditions = true)
        // Servers without conditions can refuse a filter with fields of types that they don't know
        val simple = create(results.errors.map { it.first }, withConditions = false)
        simple.items.forEach { (topic, _) ->
            logger.warning("The server refuses the fields of conditions for [${topic.topicName}], its events have only the common fields: ${results.errors.find { it.first == topic }?.second}")
        }
        return MonitoredItemResults(results.items + simple.items, errors.mapNotNull { (topic, error) -> error?.let { Pair(topic, it) } } + simple.errors)
    }

    /**
     * A server can lose all events of a message that is larger than the limit of 2 MB, so a message must not contain a whole queue.
     * Without events the subscription keeps the default, because many small messages are slower for values.
     */
    private fun limitNotifications(current: OpcUaSubscription) {
        val limit = uint(MAX_NOTIFICATIONS_WITH_EVENTS)
        if (current.maxNotificationsPerPublish != limit) current.setMaxNotificationsPerPublish(limit)
        try {
            current.modify() // does nothing if the server has the limit already
        } catch (e: UaException) {
            logger.warning("Cannot limit the size of the messages with events, large bursts can get lost: ${e.message}")
        }
    }

    /** Returns the reason if the node has no events. Some servers accept the subscription nevertheless. */
    private fun checkEventNotifier(topic: Topic): String? {
        val attribute = ReadValueId(NodeId.parse(topic.topicNode), AttributeId.EventNotifier.uid(), null, QualifiedName.NULL_VALUE)
        val value = client!!.read(0.0, TimestampsToReturn.Neither, listOf(attribute)).results.orEmpty().single()
        val notifier = value.value.value
        return when {
            value.statusCode.isBad && value.statusCode.value != StatusCodes.Bad_AttributeIdInvalid -> OpcUaVariableTypes.statusText(value.statusCode)
            notifier is UByte && notifier.toInt() and 1 != 0 -> null
            else -> "The node does not support events"
        }
    }

    private fun eventConsumer(topic: Topic, item: MiloMonitoredItem, fields: Array<Variant>, refresh: RequiredRefresh) {
        try {
            val event = OpcUaEvents.read(fields)
            logger.finest { "Got event $topic ${event.value}" }
            when (event.type) {
                NodeIds.RefreshStartEventType, NodeIds.RefreshEndEventType -> return
                NodeIds.RefreshRequiredEventType -> return refresh.request(item)
                NodeIds.EventQueueOverflowEventType -> logger.warning("The server has lost events of [${topic.topicName}], its queue was full")
            }
            publishEvent(DataPoint(topic, event.value))
        } catch (e: Exception) {
            logger.severe("Exception at event of [${topic.topicName}]: $e")
        }
    }

    /** The shortest time in milliseconds between two refreshes that the server requires for a topic. Each can overflow its queue again. */
    internal var minRefreshInterval = 60_000L

    /** The conditions have to be refreshed, because the server demands it with an event or because notifications are lost. */
    private inner class RequiredRefresh(private val current: OpcUaSubscription) {
        private val pending = AtomicBoolean()
        @Volatile private var last: Long? = null

        fun request(item: MiloMonitoredItem) {
            if (!pending.compareAndSet(false, true)) return
            val elapsed = last?.let { (System.nanoTime() - it) / 1_000_000 } ?: minRefreshInterval
            vertx.setTimer(maxOf(minRefreshInterval - elapsed, 1)) {
                last = System.nanoTime()
                pending.set(false)
                context.runOnContext { refreshConditions(current, item) }
            }
        }
    }

    /** The last one of the refreshes, they run one after the other because a server refuses several at the same time. */
    private var refreshes: Future<*> = Future.succeededFuture<Any>()

    /** The server sends the current state of all conditions that need attention. To be called on the context of the driver. */
    private fun refreshConditions(current: OpcUaSubscription, item: MiloMonitoredItem) {
        refreshes = refreshes.transform { _ ->
            val subscriptionId = current.subscriptionId.orElse(null)
            val itemId = item.monitoredItemId.orElse(null)
            if (stopped || subscription !== current || subscriptionId == null || itemId == null) return@transform Future.succeededFuture()
            callMethod(NodeIds.ConditionType, NodeIds.ConditionType_ConditionRefresh2, subscriptionId, itemId).recover {
                // For all topics, older servers have only this one. Without an answer the first call can still be running.
                if (it is MethodException && !it.isRefreshInProgress) callMethod(NodeIds.ConditionType, NodeIds.ConditionType_ConditionRefresh, subscriptionId)
                else Future.failedFuture(it)
            }.onFailure {
                logger.info("The server can't send the current state of its conditions: ${it.message}")
                if (it is MethodException && it.isRefreshInProgress) (item.userObject.orElse(null) as? RequiredRefresh)?.request(item)
            }
        }
    }

    private fun refreshAllConditions(): Future<Boolean> {
        val result = Promise.promise<Boolean>()
        context.runOnContext {
            refreshes = refreshes.transform { _ ->
                val subscriptionId = subscription?.subscriptionId?.orElse(null)
                if (subscriptionId == null) Future.failedFuture("no subscription")
                else callMethod(NodeIds.ConditionType, NodeIds.ConditionType_ConditionRefresh, subscriptionId)
            }.onComplete(result)
        }
        return result.future()
    }

    override fun conditionHandler(message: Message<JsonObject>) {
        val request = message.body()
        val operation = request.getString("Operation")
        val condition = request.getString("ConditionId", "")
        val result = if (!connectionStatus.isConnected) Future.failedFuture("not connected") else when (operation) {
            "Acknowledge" -> callCondition(condition, NodeIds.AcknowledgeableConditionType_Acknowledge, request)
            "Confirm" -> callCondition(condition, NodeIds.AcknowledgeableConditionType_Confirm, request)
            "Refresh" -> refreshAllConditions()
            else -> Future.failedFuture("Invalid operation")
        }
        result.onSuccess {
            message.reply(JsonObject().put("Ok", true))
        }.onFailure {
            val error = (if (operation == "Refresh") "Refresh of the conditions" else "$operation of [$condition]") + " failed: ${it.message}"
            logger.warning(error)
            message.reply(JsonObject().put("Ok", false).put("Error", error))
        }
    }

    private fun callCondition(condition: String, method: NodeId, request: JsonObject): Future<Boolean> = try {
        val conditionId = NodeId.parseOrNull(condition) ?: throw Exception("Invalid node id")
        val eventId = OpcUaValueConverter.toVariant(request.getString("EventId"), OpcUaValueType.of(OpcUaDataType.ByteString)).value!!
        val comment = request.getString("Comment")?.let { LocalizedText(it) } ?: LocalizedText.NULL_VALUE
        callMethod(conditionId, method, eventId, comment)
    } catch (e: Exception) {
        Future.failedFuture(e)
    }

    /** The server has refused the call */
    private class MethodException(status: StatusCode) : Exception(OpcUaVariableTypes.statusText(status)) {
        val isRefreshInProgress = status.value == StatusCodes.Bad_RefreshInProgress
    }

    private fun callMethod(objectId: NodeId, methodId: NodeId, vararg arguments: Any): Future<Boolean> {
        val call = CallMethodRequest(objectId, methodId, arguments.map { Variant(it) }.toTypedArray())
        val response = client!!.callAsync(listOf(call)).orTimeout(requestTimeout + 1000L, TimeUnit.MILLISECONDS)
        return Future.fromCompletionStage(response, context).transform {
            val status = it.result()?.results?.singleOrNull()?.statusCode
            val error = it.cause().let { cause -> if (cause is CompletionException) cause.cause else cause }
            when {
                status?.isGood == true -> Future.succeededFuture(true)
                status != null -> Future.failedFuture(MethodException(status))
                error is UaServiceFaultException -> Future.failedFuture(MethodException(error.statusCode))
                error is TimeoutException -> Future.failedFuture("no answer, the server can still execute it")
                else -> Future.failedFuture(error?.message ?: "no result")
            }
        }
    }

    private fun getRootNodeIdOfName(item: String) = when (item) {
        "Root" -> "i=84"
        "Objects" -> "i=85"
        "Types" -> "i=86"
        "Views" -> "i=87"
        else -> item
    }

    override fun unsubscribeTopics(topics: List<Topic>, items: List<MonitoredItem>): Future<Boolean> {
        gapFiller?.remove(topics)
        if (items.isEmpty()) return Future.succeededFuture(true)
        val current = subscription ?: return Future.failedFuture("Missing OPC UA subscription")
        return context.executeBlocking(Callable {
            current.removeMonitoredItems(items.map { (it as OpcUaMonitoredItem).item })
            current.deleteMonitoredItems().all { it.isGood }
        }).map { it == true }
    }

    private fun valueConsumer(topic: Topic, data: DataValue) {
        try {
            logger.finest { "Got value $topic $data" }
            val session = structures.session
            // A value without a structure, for example a bad status, must not overtake the ones that wait for their type
            val value = if (queuedValues.containsKey(topic.topicName)) null else try {
                fromDataValue(data, session, mayRead = false)
            } catch (e: OpcUaStructures.NotReadException) {
                null
            }
            if (value != null) publishValue(topic, value) else queueValue(topic, data, session)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /** The types of structures are read from the server, this must not block the thread of the subscription. */
    private fun queueValue(topic: Topic, data: DataValue, session: OpcUaStructures.Session?) {
        queuedValues.merge(topic.topicName, 1, Int::plus)
        structureQueue.submit {
            try {
                while (!stopped) {
                    try {
                        publishValue(topic, fromDataValue(data, session, mayRead = true))
                        break
                    } catch (e: OpcUaStructures.ConnectionLostException) {
                        logger.fine { "${e.message}, try again: ${e.cause?.message}" }
                        Thread.sleep(STRUCTURE_RETRY_MS)
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                queuedValues.computeIfPresent(topic.topicName) { _, count -> if (count > 1) count - 1 else null }
            }
        }
    }

    private fun publishValue(topic: Topic, value: TopicValue) {
        if (value.hasNoValue() || value.value is ULong) {
            changeLastStatus(topic, value.statusCode)
            return
        }

        try {
            publishDataPoint(DataPoint(topic, value))
        } catch (e: Exception) {
            val type = if (value.value != null) value.value::class.qualifiedName else "?"
            logger.severe("Exception at topic: ${topic.topicPath}, datatype: $type, value ${value.value}, exception: ${e.message} ")
        }
    }

    /** A node that was found on the way through the address space, [item] is its entry in a browse result */
    private class BrowseStep(val nodeId: NodeId, val path: String, val parent: BrowseStep? = null, val item: JsonObject = JsonObject()) {
        fun child(nodeId: NodeId, name: String, item: JsonObject = JsonObject()) =
            BrowseStep(nodeId, if (path.isEmpty()) name else "$path/$name", this, item)

        fun comesFrom(nodeId: NodeId) = generateSequence(this) { it.parent }.any { it.nodeId == nodeId }
    }

    /**
     * References can form loops, and with cross references the number of ways to a node grows exponentially.
     * Every node is browsed only once, and the number of additional names for known nodes is limited.
     * The limit grows with the number of different nodes, so that large servers can have several names for every node.
     * With [maxWait], in ms for each request, a bad status of a node is an error too.
     */
    private inner class Browser(private val start: String, private val reverse: Boolean = false, private val maxWait: Long? = null, private val onError: (NodeId, UaException) -> Unit) {
        private val references = HashMap<NodeId, List<ReferenceDescription>>()
        private val found = HashSet<NodeId>()
        private var repeated = 0
        private var omitted = 0
        private var tLast = Instant.now()
        var counter = 0
            private set

        fun getReferences(nodeId: NodeId) = references.getOrPut(nodeId) { browseReferences(nodeId) }

        fun startLevel() = found.clear()

        /** Returns false if the node is known already and there are too many additional names. Nodes of other servers have no [nodeId]. */
        fun accept(nodeId: NodeId?): Boolean {
            if (nodeId != null && found.add(nodeId)) return true
            if (repeated < maxOf(MIN_REPEATED_LIMIT, REPEATED_PER_NODE * found.size)) {
                repeated++
                return true
            }
            omitted++
            return false
        }

        fun logOmitted() {
            if (omitted > 0) logger.warning("Browsing [$start] finds the same nodes on too many different paths, [$omitted] further names and everything below them are left out.")
        }

        private fun browseReferences(nodeId: NodeId): List<ReferenceDescription> {
            val result = ArrayList<ReferenceDescription>()

            fun addResult(references: List<ReferenceDescription>) {
                references.filterTo(result) { getReferenceTypeName(it) != null }
                counter += references.size
                val tNow = Instant.now()
                if (Duration.between(tLast, tNow).seconds > 1) {
                    tLast = tNow
                    logger.fine { "Browsed [${counter}] items..." }
                }
            }

            val browse = BrowseDescription(
                nodeId,
                if (reverse) BrowseDirection.Inverse else BrowseDirection.Forward,
                NodeIds.References,
                true,
                uint(NodeClass.Object.value or NodeClass.Variable.value),
                uint(BrowseResultMask.All.value)
            )

            try {
                var page = if (maxWait == null) client!!.browse(browse) else await(client!!.browseAsync(browse), maxWait)
                while (true) {
                    if (maxWait != null && page.statusCode.isBad) throw UaException(page.statusCode.value, OpcUaVariableTypes.statusText(page.statusCode))
                    addResult(page.references.orEmpty().asList())
                    val continuation = page.continuationPoint
                    if (continuation == null || !continuation.isNotNull) break
                    val next = if (maxWait == null) client!!.browseNext(false, listOf(continuation))
                    else await(client!!.browseNextAsync(false, listOf(continuation)), maxWait)
                    page = next.results.orEmpty().single()
                }
            } catch (e: UaException) {
                onError(nodeId, e)
            }

            return result
        }

        /** Without a session Milo waits for the next attempt to connect. */
        private fun <T> await(response: CompletableFuture<T>, time: Long): T = try {
            response.get(time, TimeUnit.MILLISECONDS)
        } catch (e: ExecutionException) {
            throw UaException(e.cause ?: e)
        } catch (_: TimeoutException) {
            throw UaException(StatusCodes.Bad_Timeout, "no answer")
        }
    }

    private fun getReferenceTypeName(rd: ReferenceDescription) = when (rd.referenceTypeId) {
        NodeIds.Organizes -> "Organizes"
        NodeIds.HasComponent -> "HasComponent"
        NodeIds.HasProperty -> "HasProperty"
        else -> null
    }

    private fun isObjectOrVariable(rd: ReferenceDescription) = rd.nodeClass === NodeClass.Object || rd.nodeClass === NodeClass.Variable

    /** With [maxWait] it fails if the [nodeId] itself can't be browsed, otherwise the result is empty then. */
    private fun browseNode(nodeId: NodeId, recursive: Boolean=false, reverse: Boolean=false, maxWait: Long?=null): JsonArray {
        val tStart = Instant.now()
        val browser = Browser(nodeId.toParseableString(), reverse, maxWait) { node, e ->
            if (maxWait != null && node == nodeId) throw Exception("Browse of [${nodeId.toParseableString()}] failed: ${e.message}")
            logger.severe("Browsing nodeId [${node}] exception: [${e.message}]")
        }

        val root = BrowseStep(nodeId, "")
        browser.accept(nodeId)
        val queue = ArrayDeque(listOf(root))
        while (queue.isNotEmpty()) {
            val step = queue.removeFirst()
            val nodes = JsonArray()
            step.item.put("Nodes", nodes)
            browser.getReferences(step.nodeId).forEach { rd ->
                val item = JsonObject()
                val child = rd.nodeId.toNodeId(client!!.namespaceTable).orElse(null)
                    ?.let { step.child(it, rd.browseName.name ?: "", item) }
                if (!browser.accept(child?.nodeId)) return@forEach
                item.put("BrowseName", rd.browseName.name)
                item.put("BrowsePath", child?.path ?: rd.browseName.name)
                item.put("DisplayName", rd.displayName.text)
                item.put("NodeId", rd.nodeId.toParseableString())
                item.put("NodeClass", rd.nodeClass.toString())
                item.put("ReferenceType", getReferenceTypeName(rd))
                nodes.add(item)
                if (recursive && child != null && isObjectOrVariable(rd)) {
                    item.put("Nodes", JsonArray())
                    if (!step.comesFrom(child.nodeId)) queue.add(child)
                }
            }
        }
        browser.logOmitted()

        val duration = Duration.between(tStart, Instant.now())
        val seconds = duration.seconds + duration.nano/1_000_000_000.0
        if (seconds > 1.0) {
            logger.warning("Browsing nodes took long time: [${nodeId}] with [${browser.counter}] items in [${seconds}] seconds [${browser.counter / seconds}] items/s.")
        }

        return root.item.getJsonArray("Nodes")
    }

    private fun browsePath(path: String, resultClass: NodeClass = NodeClass.Variable): List<Pair<NodeId, String>> {
        val tStart = Instant.now()
        val items = Topic.splitTopic(path)
        logger.finest { "Browse address [$path] [${items.joinToString("|")}]" }
        var error: UaException? = null
        val browser = Browser(path) { _, e -> error = e }

        fun find(step: BrowseStep, item: String): List<Pair<BrowseStep, NodeClass?>> {
            val isWildcard = item == "#" || item == "+"
            val result = browser.getReferences(step.nodeId)
                .filter { isObjectOrVariable(it) }
                .filter { if (isWildcard) browseProperties || it.referenceTypeId != NodeIds.HasProperty else item == it.browseName.name }
                .mapNotNull { rd ->
                    rd.nodeId.toNodeId(client!!.namespaceTable).orElse(null)?.let { Pair(step.child(it, rd.browseName.name ?: ""), rd.nodeClass) }
                }
                .distinctBy { (child, _) -> Pair(child.nodeId, child.path) } // there can be several references to the same node
                .filter { (child, _) -> (item != "#" || !step.comesFrom(child.nodeId)) && browser.accept(child.nodeId) }
            logger.finest { "Find ${step.nodeId.toParseableString()} | $item | ${step.path} >>> Found: ${result.joinToString { it.first.path }}" }
            return result
        }

        val resolvedNodeIds = LinkedHashSet<Pair<NodeId, String>>()
        val levels = items.drop(1)
        val end = levels.indexOf("#").let { if (it < 0) levels.lastIndex else it }
        if (end < levels.lastIndex) logger.warning("Everything after # is ignored in [$path]")
        var steps = listOfNotNull(NodeId.parseOrNull(getRootNodeIdOfName(items.first()))?.let { BrowseStep(it, items.first()) })
        levels.take(end + 1).forEachIndexed { index, item ->
            browser.startLevel()
            val next = ArrayList<BrowseStep>()
            val queue = ArrayDeque(steps)
            while (queue.isNotEmpty()) {
                find(queue.removeFirst(), item).forEach { (child, nodeClass) ->
                    if (index == end && nodeClass === resultClass) resolvedNodeIds.add(Pair(child.nodeId, child.path))
                    if (item == "#") queue.add(child) else next.add(child)
                }
            }
            steps = next
        }
        browser.logOmitted()

        error?.let {
            if (resolvedNodeIds.isEmpty()) throw it
            logger.severe("Browsing [$path] is not complete, exception: [${it.message}]")
        }
        val duration = Duration.between(tStart, Instant.now())
        val seconds = duration.seconds + duration.nano/1_000_000_000.0
        if (seconds > 0.100)
            logger.warning("Browsing childs took long time: [${path}] took [${seconds}]s for [${resolvedNodeIds.size}]")
        return resolvedNodeIds.toList()
    }

    /** Does not block, also if the types of structures have to be read first. */
    private fun fromDataValues(values: List<DataValue>): CompletableFuture<List<TopicValue>> {
        val session = structures.session
        val result = CompletableFuture<List<TopicValue>>()
        fun complete(mayRead: Boolean) = try {
            result.complete(values.map { fromDataValue(it, session, mayRead) })
        } catch (e: OpcUaStructures.NotReadException) {
            throw e
        } catch (e: Throwable) {
            result.completeExceptionally(e)
        }
        try {
            complete(mayRead = false)
        } catch (e: OpcUaStructures.NotReadException) {
            structureReadQueue.submit { complete(mayRead = true) }
        }
        return result
    }

    private fun fromDataValue(v: DataValue, session: OpcUaStructures.Session?, mayRead: Boolean): TopicValue {
        val statusCode = StatusCodes.lookup(v.statusCode.value).map { it.first() }.orElse(if (v.statusCode.isGood) TopicStatus.GOOD else TopicStatus.BAD)
        return TopicValue(
            value = OpcUaValueReader.toValue(v.value.value) { structures.toJson(it, session, mayRead) },
            statusCode = statusCode,
            sourceTime = v.sourceTime?.javaInstant ?: Instant.EPOCH,
            serverTime = v.serverTime?.javaInstant ?: Instant.EPOCH,
            //sourcePicoseconds = v.sourcePicoseconds?.toInt() ?: 0,
            //serverPicoseconds = v.serverPicoseconds?.toInt() ?: 0,
        )
    }
}