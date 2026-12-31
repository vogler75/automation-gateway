package at.rocworks.gateway.core.logger

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.EventBus
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.service.Common
import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.ComponentLogger
import at.rocworks.gateway.core.service.ServiceHandler
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.eventbus.Message
import io.vertx.core.eventbus.MessageConsumer
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.servicediscovery.Status
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Callable
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.concurrent.thread
import kotlin.math.roundToInt


abstract class LoggerBase(config: JsonObject) : Component(config) {
    protected val id: String = config.getString("Id", "")
    protected val logger: Logger = ComponentLogger.getLogger(this::class.java.simpleName, id)
    protected val eventBus = EventBus(logger)

    protected val topicsWithConfig : List<Pair<Topic, JsonObject>>
    private val topics : List<Topic>
    private val services : List<Pair<Topic.SystemType, String>>

    /** Milliseconds between two attempts to connect */
    protected open val connectRetryTime = 5000L
    private val queueRetryWaitTime = 1000L
    private val writerStopWaitTime = 5000L

    private val writeParameterQueueTypeDefault = "MEMORY"
    private val writeParameterDiskPathDefault = "."

    private val writeParameterQueueSizeDefault = 10000
    private val writeParameterQueueSize : Int

    private val writeParameterBlockSizeDefault = 2000
    protected val writeParameterBlockSize : Int

    private val writeQueuePollTimeout : Long = 10L

    private val writeQueue : ILoggerQueue

    private val messageConsumers = mutableListOf<MessageConsumer<DataPoint>>()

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
                writeQueue = LoggerQueueMemory(logger, writeParameterQueueSize, writeParameterBlockSize, writeQueuePollTimeout)
            }
            "DISK" -> {
                writeQueue = LoggerQueueDisk(id, logger, writeParameterQueueSize, writeParameterBlockSize, writeQueuePollTimeout, writeParameterDiskPath)
            }
            else -> {
                writeQueue = LoggerQueueMemory(logger, writeParameterQueueSize, writeParameterBlockSize, writeQueuePollTimeout)
                logger.severe("Unknown queue type [$writeParameterQueueType]! will use memory queue type!")
            }
        }

        topicsWithConfig = config
            .getJsonArray("Logging", JsonArray())
            .asSequence()
            .filterIsInstance<JsonObject>()
            .filter { it.getString("Topic") != null }
            .map { Pair(Topic.parseTopic(it.getString("Topic")), it) }
            .filter { it.first.dataFormat == Topic.Format.Json }
            .toList()

        topics = topicsWithConfig.map { it.first }

        services = topics.map { Pair(it.systemType, it.systemName) }.distinct()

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
                open().onComplete { result ->
                    if (run?.stopped == true) {
                        if (result.succeeded()) closeConnection()
                        connectPromise.fail("Logger is stopped")
                    } else if (result.succeeded()) {
                        connectPromise.complete()
                    } else {
                        logger.warning("Connect failed!")
                        vertx.setTimer(connectRetryTime) { connect(connectPromise, run) }
                    }
                }
            } catch (e: Exception) {
                logger.warning("Error in connect [${e.message}]")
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

    private var periodicMetricCalculator: Long = 0

    /** One start and stop cycle. A component can be started again, but only after the previous cycle has ended. */
    private class Run {
        @Volatile var stopped = false
        @Volatile var active = false // the queue is open and the writer thread is running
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

    private fun writerThread(run: Run) = thread(start = true) {
        try {
            while (!run.stopped && !isEnabled()) Thread.sleep(1000)
            if (!run.stopped) logger.info("Writer thread started with queue size [${writeQueue.getCapacity()}]")
            while (!run.stopped) {
                writeExecutor()
            }
        } finally {
            run.writerEnded.complete()
        }
    }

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
    }

    private fun openQueue(run: Run, startPromise: Promise<Void>) {
        if (run.stopped) {
            startPromise.tryComplete()
            run.ended.tryComplete()
            return
        }
        vertx.executeBlocking(Callable { writeQueue.open() }, false).onComplete { result ->
            if (result.succeeded()) {
                if (run.stopped) closeQueue(run) else startRun(run)
            } else {
                val error = result.cause().toString()
                if (error != run.lastQueueError) logger.severe("Can't open the queue, try again until it works [$error]")
                run.lastQueueError = error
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

        periodicMetricCalculator = vertx.setPeriodic(1000, ::metricCalculator)
        writerThread(run)
        subscribeTopics(run)
    }

    /** The returned future completes when the writer thread has ended and the queue is closed. */
    private fun stopRun(run: Run?): Future<Void> {
        if (run == null) return Future.succeededFuture()
        if (run.stopped) return run.ended.future()
        run.stopped = true
        onStop()
        if (!run.active) return run.ended.future() // completed by openQueue

        busConsumerQueryHistory?.unregister()
        busConsumerExecuteSQL?.unregister()
        vertx.cancelTimer(periodicMetricCalculator)
        unsubscribeTopics()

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
                // The queue does not wait for the connection, another logger can be waiting for the file
                val queueClosed = vertx.executeBlocking(Callable { writeQueue.close() }, false)
                Future.join(connectionClosed ?: closeConnection(), queueClosed).onComplete { run.ended.complete() }
            }
        }
        return run.ended.future()
    }

    private fun closeQueue(run: Run) {
        vertx.executeBlocking(Callable { writeQueue.close() }, false).onComplete { run.ended.tryComplete() }
    }

    private fun closeConnection(): Future<*> = vertx.executeBlocking(Callable { close() }).onFailure {
        logger.warning("Error closing the connection [$it]")
    }

    private fun subscribeTopics(run: Run) {
        val handler = ServiceHandler(vertx, logger)
        fun onComplete(ok: Boolean, consumer: MessageConsumer<DataPoint>) {
            if (ok && !run.stopped) messageConsumers.add(consumer) else if (ok) consumer.unregister()
        }
        fun onMessage(@Suppress("UNUSED_PARAMETER") topic: Topic, message: Message<DataPoint>) {
            valueConsumerDataPoint(message.body())
        }
        services.forEach { it ->
            handler.observeService(it.first.name, it.second) { service ->
                logger.info("Service [${service.name}] changed status [${service.status}]")
                if (service.status == Status.UP && !run.stopped) {
                    topics
                        .filter { it.systemType.name == service.type && it.systemName == service.name }
                        .forEach { topic -> eventBus.requestSubscribeTopic(vertx, this.id, topic, ::onComplete, ::onMessage ) }
                }
            }
        }
    }

    private fun unsubscribeTopics() {
        messageConsumers.forEach { it.unregister() }
        messageConsumers.clear()
        eventBus.requestUnsubscribeTopics(vertx, this.id, topics) { _, _ -> }
    }

    abstract fun writeExecutor()

    private var valueCounterInput : Int = 0
    @Volatile var valueCounterOutput : Int = 0

    private fun valueConsumerDataPoint(data: DataPoint) {
        logger.fine("Consume Internal: ${data.topic}")

        valueCounterInput++

        try {
            val topic = data.topic
            val value = data.value
            if (value.hasNoValue()) return
            logger.finest { "Got value $topic $value" }
            writeQueue.add(data)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun valueConsumerJsonObject(data: JsonObject) {
        valueCounterInput++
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

    protected fun pollDatapointBlock(execute: (DataPoint)->Unit): Int = writeQueue.pollBlock(execute)

    protected fun extendDatapointBlock(maxCount: Int, execute: (DataPoint)->Unit): Int = writeQueue.extendBlock(maxCount, execute)

    protected fun commitDatapointBlock() = writeQueue.pollCommit()

    private var t1: Instant = Instant.now()
    @Suppress("UNUSED_PARAMETER")
    private fun metricCalculator(jobId: Long) {
        val t2 = Instant.now()
        val d = Duration.between(t1, t2).toMillis() / 1000.0
        if (d>0) {
            val topic = "logger/${this.id}/metrics"
            val vsInput = (valueCounterInput / d).roundToInt()
            val vsOutput = (valueCounterOutput / d).roundToInt()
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
        valueCounterInput = 0
        valueCounterOutput = 0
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