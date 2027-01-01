package at.rocworks.gateway.core.logger

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.EventBus
import at.rocworks.gateway.core.data.MissedValues
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.service.Common
import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.ComponentLogger
import at.rocworks.gateway.core.service.ComponentMetrics
import at.rocworks.gateway.core.service.ConnectionStatus
import at.rocworks.gateway.core.service.SubscribeRetry
import at.rocworks.gateway.core.service.TopicSubscriber
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.eventbus.Message
import io.vertx.core.eventbus.MessageConsumer
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.Callable
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.concurrent.thread
import kotlin.math.roundToInt


abstract class LoggerBase(config: JsonObject) : Component(config) {
    protected val id: String = config.getString("Id", "")
    protected val logger: Logger = ComponentLogger.getLogger(this::class.java.simpleName, id)
    protected val eventBus = EventBus(logger)

    /** The logger has to report here when it loses its connection, or if a write works or not when it has no permanent one. */
    final override val connectionStatus = ConnectionStatus(config)
    final override val metrics = ComponentMetrics()

    /** False if [open] does not show whether the destination is reachable. Then the logger has to report it. */
    protected open val isConnectedWhenOpen = true

    /** The resolution of the times if the destination keeps only one value for each node and time, otherwise null. */
    protected open val uniqueTimeUnit: ChronoUnit? = null
    private val uniqueEventTimes by lazy { uniqueTimeUnit?.let { UniqueEventTimes(it) } }

    /** Whether the logger takes values that a driver has missed during a connection loss. They come after newer ones. */
    protected open val fillGaps: Boolean get() = config.getBoolean("FillGaps", true)

    protected val topicsWithConfig : List<Pair<Topic, JsonObject>>
    private val topics : List<Topic>

    /** Milliseconds between two attempts to connect */
    protected open val connectRetryTime = 5000L
    private val queueRetryWaitTime = 1000L
    private val writerStopWaitTime = 5000L
    internal var writerDrainTime = 3000L // part of the stop time

    private val writeParameterQueueTypeDefault = "MEMORY"
    private val writeParameterDiskPathDefault = "."

    private val writeParameterQueueSizeDefault = 10000
    private val writeParameterQueueSize : Int

    private val writeParameterBlockSizeDefault = 2000
    protected val writeParameterBlockSize : Int

    private val writeQueuePollTimeout : Long = 10L

    private val writeQueue : ILoggerQueue

    private var topicSubscriber: TopicSubscriber? = null
    internal var subscribeRetry = SubscribeRetry()

    init {
        logger.level = Level.parse(config.getString("LogLevel", "INFO"))

        val writeParameters = config.getJsonObject("WriteParameters")
        writeParameterQueueSize = writeParameters?.getInteger("QueueSize", writeParameterQueueSizeDefault) ?: writeParameterQueueSizeDefault
        writeParameterBlockSize = writeParameters?.getInteger("BlockSize", writeParameterBlockSizeDefault) ?: writeParameterBlockSizeDefault
        val writeParameterQueueType = writeParameters?.getString("QueueType", writeParameterQueueTypeDefault) ?: writeParameterQueueTypeDefault
        val writeParameterDiskPath = writeParameters?.getString("DiskPath", writeParameterDiskPathDefault) ?: writeParameterDiskPathDefault
        logger.info("QueueType [$writeParameterQueueType] QueueSize [$writeParameterQueueSize] BlockSize [$writeParameterBlockSize]")

        when (writeParameterQueueType) {
            "MEMORY" -> {
                writeQueue = LoggerQueueMemory(logger, writeParameterQueueSize, writeParameterBlockSize, writeQueuePollTimeout, ::valuesLost)
            }
            "DISK" -> {
                writeQueue = LoggerQueueDisk(id, logger, writeParameterQueueSize, writeParameterBlockSize, writeQueuePollTimeout, writeParameterDiskPath, ::valuesLost)
            }
            else -> {
                writeQueue = LoggerQueueMemory(logger, writeParameterQueueSize, writeParameterBlockSize, writeQueuePollTimeout, ::valuesLost)
                logger.severe("Unknown queue type [$writeParameterQueueType]! will use memory queue type!")
            }
        }

        metrics.queue = writeQueue

        topicsWithConfig = config
            .getJsonArray("Logging", JsonArray())
            .asSequence()
            .filterIsInstance<JsonObject>()
            .filter { it.getString("Topic") != null }
            .map { Pair(Topic.parseTopic(it.getString("Topic")), it) }
            .filter { it.first.dataFormat == Topic.Format.Json }
            .toList()

        topics = topicsWithConfig.map { it.first }

        logger.fine { "Valid topics: ${topics.joinToString(separator = "|") { it.topicName }}" }
    }

    override fun getComponentId(): String {
        return id
    }

    override fun getComponentConfig(): JsonObject {
        return this.config
    }

    final override fun getComponentGroup(): ComponentGroup {
        return ComponentGroup.Logger
    }

    @Volatile
    final override var isConnecting = false
        private set

    abstract fun open(): Future<Unit>
    abstract fun close(): Future<Unit>

    fun connect(connectPromise: Promise<Void>) = connect(connectPromise, currentRun)

    private fun connect(connectPromise: Promise<Void>, run: Run?) {
        vertx.executeBlocking(Callable {
            try {
                if (run?.stopped == true) {
                    connectPromise.fail("Logger is stopped")
                    return@Callable
                }
                isConnecting = true
                open().onComplete { result ->
                    isConnecting = false
                    if (run?.stopped == true) {
                        if (result.succeeded()) closeConnection()
                        connectPromise.fail("Logger is stopped")
                    } else if (result.succeeded()) {
                        if (isConnectedWhenOpen) connectionStatus.connected()
                        connectPromise.complete()
                    } else {
                        connectionStatus.disconnected(result.cause())
                        logger.warning("Connect failed!")
                        vertx.setTimer(connectRetryTime) { connect(connectPromise, run) }
                    }
                }
            } catch (e: Exception) {
                isConnecting = false
                logger.warning("Error in connect [${e.message}]")
                if (run?.stopped != true) connectionStatus.disconnected(e)
                connectPromise.fail(e)
            }
        })
    }

    abstract fun isEnabled(): Boolean

    @Volatile
    private var reconnectOngoing = false
    protected fun reconnect() {
        if (!reconnectOngoing) {
            logger.info("Reconnect...")
            reconnectOngoing = true
            val promise = Promise.promise<Void>()
            promise.future().onComplete {
                reconnectOngoing = false
            }
            connect(promise)
        }
    }

    private var busConsumerQueryHistory: MessageConsumer<JsonObject>? = null
    private var busConsumerExecuteSQL: MessageConsumer<JsonObject>? = null
    private var busConsumerMissedValues: MessageConsumer<JsonObject>? = null

    private var periodicMetricCalculator: Long = 0

    /** One start and stop cycle. A component can be started again, but only after the previous cycle has ended. */
    private class Run {
        @Volatile var stopped = false
        @Volatile var active = false // the queue is open and the writer thread is running
        @Volatile var draining = false // stops as soon as there is nothing that would get lost
        var lastQueueError: String? = null
        val writerEnded: Promise<Void> = Promise.promise()
        val ended: Promise<Void> = Promise.promise()
    }

    @Volatile
    private var currentRun: Run? = null

    /** The logger is stopped, but the writer thread can still be working on its last block. */
    protected fun isStopping(): Boolean = currentRun?.stopped ?: true

    /** Called when the logger is stopped, before it waits for the writer thread. */
    protected open fun onStop() {}

    private fun isWriterDone(run: Run) = run.stopped || run.draining && writeQueue.getUnsavedCount() == 0

    private fun writerThread(run: Run) = thread(start = true) {
        try {
            while (!isWriterDone(run) && !isEnabled()) Thread.sleep(100)
            if (!isWriterDone(run)) logger.info("Writer thread started with queue size [${writeQueue.getCapacity()}]")
            lastActivity = System.nanoTime()
            while (!isWriterDone(run)) {
                writeExecutor()
                checkIdleConnection(run)
            }
        } finally {
            run.writerEnded.complete()
        }
    }

    /** Milliseconds without values until the connection is checked */
    internal var idleCheckTime = 10_000L
    private var lastActivity = 0L // belongs to the writer thread

    private fun checkIdleConnection(run: Run) {
        if (System.nanoTime() - lastActivity < idleCheckTime * 1_000_000) return
        try {
            if (isEnabled() && checkConnection()) connectionStatus.connected()
        } catch (e: Exception) {
            if (!run.stopped) connectionStatus.disconnected(e)
        }
        lastActivity = System.nanoTime()
    }

    /**
     * Called by the writer thread when there was nothing to write for a while. For loggers with a permanent connection,
     * which would not notice its loss without values. Returns false if nothing was checked, and fails if it is lost.
     */
    protected open fun checkConnection(): Boolean = false

    override fun start(startPromise: Promise<Void>) {
        super.start()
        val previous = currentRun
        val run = Run()
        currentRun = run
        stopRun(previous).onComplete { openQueue(run, startPromise) }
    }

    override fun stop(stopPromise: Promise<Void>) {
        super.stop()
        stopRun(currentRun).onComplete(stopPromise)
        connectionStatus.stopped()
    }

    private fun openQueue(run: Run, startPromise: Promise<Void>) {
        if (run.stopped) {
            startPromise.tryComplete()
            run.ended.tryComplete()
            return
        }
        connectionStatus.started()
        vertx.executeBlocking(Callable { writeQueue.open() }, false).onComplete { result ->
            if (result.succeeded()) {
                if (run.stopped) closeQueue(run) else startRun(run)
            } else {
                val error = result.cause().toString()
                if (error != run.lastQueueError) logger.severe("Can't open the queue, try again until it works [$error]")
                run.lastQueueError = error
                connectionStatus.disconnected(result.cause())
                vertx.setTimer(queueRetryWaitTime) { openQueue(run, startPromise) }
            }
            // Don't wait for the queue or the connection, because Vert.x can only stop components that are started
            startPromise.tryComplete()
        }
    }

    private fun startRun(run: Run) {
        run.active = true
        reconnectOngoing = false

        val connectPromise = Promise.promise<Void>()
        connectPromise.future().onFailure {
            if (!run.stopped) {
                logger.severe("Failed to start [${it.message}]")
                stopRun(run)
            }
        }
        connect(connectPromise, run)

        busConsumerQueryHistory = vertx.eventBus().consumer("${Common.BUS_ROOT_URI_LOG}/$id/QueryHistory", ::queryHandler)
        busConsumerExecuteSQL = vertx.eventBus().consumer("${Common.BUS_ROOT_URI_LOG}/$id/ExecuteSQL", ::sqlHandler)
        busConsumerMissedValues = vertx.eventBus().consumer("${Common.BUS_ROOT_URI_LOG}/$id/AddMissedValues", ::missedValuesHandler)

        periodicMetricCalculator = vertx.setPeriodic(1000, ::metricCalculator)
        writerThread(run)
        topicSubscriber = TopicSubscriber(vertx, logger, id, topics, subscribeRetry, ::subscriptionsFailed, missedValues = fillGaps, onMessage = ::valueConsumerDataPoint).also { it.start() }
    }

    /** The returned future completes when the writer thread has ended and the queue is closed. */
    private fun stopRun(run: Run?): Future<Void> {
        if (run == null) return Future.succeededFuture()
        if (run.stopped || run.draining) return run.ended.future()
        if (isFinalStop && run.active && !writeQueue.isPersistent) run.draining = true else stopWriter(run)
        if (!run.active) return run.ended.future() // completed by openQueue

        busConsumerQueryHistory?.unregister()
        busConsumerExecuteSQL?.unregister()
        busConsumerMissedValues?.unregister()
        vertx.cancelTimer(periodicMetricCalculator)
        topicSubscriber?.stop()

        val drainTimer = if (run.draining) vertx.setTimer(writerDrainTime) { stopWriter(run) } else null

        // Let the writer finish its block, but a closed connection can be the only way to end it
        val context = vertx.getOrCreateContext()
        var connectionClosed: Future<*>? = null
        val timer = vertx.setTimer(writerStopWaitTime) {
            logger.warning("Writer thread is still busy, close the connection...")
            connectionClosed = closeConnection()
        }
        run.writerEnded.future().onComplete {
            context.runOnContext {
                vertx.cancelTimer(timer)
                drainTimer?.let(vertx::cancelTimer)
                stopWriter(run)
                if (isFinalStop) reportUnsavedValues()
                // The queue does not wait for the connection, another logger can be waiting for the file
                val queueClosed = vertx.executeBlocking(Callable { writeQueue.close() }, false)
                Future.join(connectionClosed ?: closeConnection(), queueClosed).onComplete { run.ended.complete() }
            }
        }
        return run.ended.future()
    }

    private fun stopWriter(run: Run) {
        if (run.stopped) return
        run.stopped = true
        onStop()
    }

    private fun reportUnsavedValues() {
        val count = writeQueue.getUnsavedCount()
        if (count == 0) return
        logger.warning("[$count] values of the memory queue could not be written and are lost")
        valuesLost(count)
    }

    private fun closeQueue(run: Run) {
        vertx.executeBlocking(Callable { writeQueue.close() }, false).onComplete { run.ended.tryComplete() }
    }

    private fun closeConnection(): Future<*> {
        val closed = vertx.executeBlocking(Callable { close() })
        // The client can still be busy with the last values
        return (if (isFinalStop) closed.compose { it } else closed).onFailure {
            logger.warning("Error closing the connection [$it]")
        }
    }

    abstract fun writeExecutor()

    /** Only values that the destination has got */
    protected fun valuesWritten(count: Int) {
        metrics.valuesOut.addAndGet(count.toLong())
    }

    /** Values that are never written */
    protected fun valuesLost(count: Int) {
        metrics.valuesLost.addAndGet(count.toLong())
    }

    /** An attempt to write has failed, no matter if it is repeated. */
    protected fun writeFailed() {
        metrics.writeFailures.incrementAndGet()
    }

    private fun subscriptionsFailed(count: Int) {
        metrics.subscriptionFailures.addAndGet(count.toLong())
    }

    private fun valueConsumerDataPoint(data: DataPoint) {
        logger.fine("Consume Internal: ${data.topic}")

        metrics.valuesIn.incrementAndGet()

        try {
            val topic = data.topic
            val value = data.value
            if (value.hasNoValue()) return
            logger.finest { "Got value $topic $value" }
            val times = if (topic.topicType == Topic.TopicType.Event) uniqueEventTimes else null
            writeQueue.add(times?.apply(data) ?: data)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /** One half of the queue stays free for current values. The driver sends the values that are not accepted again later. */
    private fun missedValuesHandler(message: Message<JsonObject>) {
        val values = (message.body().getValue("Values") as MissedValues).values
        val accepted = values.takeWhile { point ->
            (writeQueue.getSize() * 2L < writeQueue.getCapacity()).also { if (it) valueConsumerDataPoint(point) }
        }
        message.reply(JsonObject().put("Accepted", accepted.size))
    }

    private fun valueConsumerJsonObject(data: JsonObject) {
        metrics.valuesIn.incrementAndGet()
        try {
            val topic = Topic.decodeFromJson(data.getJsonObject("Topic"))
            val value = TopicValue.decodeFromJson(data.getJsonObject("Value"))
            if (!value.hasValue()) return
            logger.finest { "Got value $topic $value" }
            val measurement = DataPoint(topic, value)
            writeQueue.add(measurement)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    protected fun pollDatapointBlock(execute: (DataPoint)->Unit): Int = writeQueue.pollBlock(execute).also {
        if (it > 0) lastActivity = System.nanoTime()
    }

    protected fun extendDatapointBlock(maxCount: Int, execute: (DataPoint)->Unit): Int = writeQueue.extendBlock(maxCount, execute)

    protected fun commitDatapointBlock() = writeQueue.pollCommit()

    private var t1: Instant = Instant.now()
    private var lastInput = 0L
    private var lastOutput = 0L
    @Suppress("UNUSED_PARAMETER")
    private fun metricCalculator(jobId: Long) {
        val t2 = Instant.now()
        val d = Duration.between(t1, t2).toMillis() / 1000.0
        val input = metrics.valuesIn.get()
        val output = metrics.valuesOut.get()
        if (d>0) {
            val topic = "logger/${this.id}/metrics"
            val vsInput = ((input - lastInput) / d).roundToInt()
            val vsOutput = ((output - lastOutput) / d).roundToInt()
            val result = JsonObject()
            result.put("Input v/s", vsInput)
            result.put("Output v/s", vsOutput)
            result.put("Queue Size", writeQueue.getSize())
            getAdditionalMetrics().forEach {
                result.put(it.key, it.value)
            }
            eventBus.publishJsonValue(vertx, topic, result)
        }
        t1 = t2
        lastInput = input
        lastOutput = output
    }

    open fun getAdditionalMetrics(): JsonObject {
        return JsonObject()
    }

    open fun queryExecutor(
        system: String,
        nodeId: String,
        fromTimeMS: Long,
        toTimeMS: Long,
        result: (Boolean, List<List<Any?>>?) -> Unit // [[sourcetime, servertime, value, statuscode]]
    ) {
        logger.warning("Function queryExecutor not implemented!")
        result(false, null)
    }

    private fun queryHandler(message: Message<JsonObject>) {
        val request = message.body()
        val system = request.getString("System")
        val nodeId = request.getString("NodeId")
        val t1 = request.getLong("T1") // ms
        val t2 = request.getLong("T2") // ms

        vertx.executeBlocking(Callable {
            val timing1 = Instant.now()
            queryExecutor(system, nodeId, t1, t2) { ok, result ->
                val timing2 = Instant.now()
                logger.fine { "Query [${system}/${nodeId}] executed in [${Duration.between(timing1, timing2).toMillis()}] ms" }
                val response = JsonObject().put("Ok", ok)
                if (ok) response.put("Result", result)
                message.reply(response)
            }
        })
    }

    open fun sqlExecutor(sql: String, result: (Boolean, List<List<Any?>>) -> Unit) {
        result(true, listOf(listOf<Any?>("Not implemented")))
    }

    private fun sqlHandler(message: Message<JsonObject>) {
        val request = message.body()
        val sql = request.getString("SQL")
        vertx.executeBlocking(Callable {
            val timing1 = Instant.now()
            sqlExecutor(sql) { ok, result ->
                val timing2 = Instant.now()
                logger.fine("SQL [${sql}] executed in [${Duration.between(timing1, timing2).toMillis()}] ms")
                val response = JsonObject().put("Ok", ok)
                if (ok) response.put("Result", result)
                message.reply(response)
            }
        })
    }
}