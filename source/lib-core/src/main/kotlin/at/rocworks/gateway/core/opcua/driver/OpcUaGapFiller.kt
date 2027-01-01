package at.rocworks.gateway.core.opcua.driver

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.service.SubscribeRetry
import io.vertx.core.Context
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.eventbus.ReplyException
import io.vertx.core.eventbus.ReplyFailure
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant
import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger

/**
 * Gives the values that were missed during a connection loss to the loggers, from the history of the server.
 *
 * A gap is between the last value before the loss and the first ones after it. It stays until all its values are
 * delivered, so a new connection loss only interrupts it. Everything runs on the [context] of the driver, except
 * [Node.received].
 */
class OpcUaGapFiller(
    private val context: Context,
    private val logger: Logger,
    private val reader: OpcUaHistoryReader,
    private val maxGapHours: Int,
    private val parallelNodes: Int,
    private val pageSize: Int,
    private val connection: Connection
) {
    interface Connection {
        val isConnected: Boolean
        val isStopped: Boolean

        /** The ids of the loggers that want to have missed values of the topic */
        fun getLoggers(topic: Topic): Collection<String>

        /** Returns how many of the values the logger has taken. The others have to be sent again later. */
        fun send(logger: String, values: List<DataPoint>): Future<Int>

        fun convert(values: List<DataValue>): CompletableFuture<List<TopicValue>>
        fun readServerTime(): CompletableFuture<DateTime>
    }

    /** Without a [value] all values with this [time] are missing. */
    private class Limit(val time: Long, val value: Variant?)

    private class Gap(var start: Limit) {
        var end: Limit? = null // open until the values arrive again
        var attempts = 0

        /** What the subscription has delivered by time, a server can still have queued a part of the missed values. */
        private val received = HashMap<Long, MutableList<Variant>>()
        private var receivedSince = 0L

        val isReceiving get() = end == null && received.isNotEmpty()

        /** Returns whether it is the first value. */
        fun add(limit: Limit): Boolean {
            if (received.isEmpty()) receivedSince = System.nanoTime()
            received.getOrPut(limit.time) { ArrayList(1) }.add(limit.value!!)
            return received.size == 1
        }

        fun isReceivingFor(ms: Long) = isReceiving && System.nanoTime() - receivedSince >= ms * 1_000_000

        fun isMissing(data: DataValue) = data.sourceTime.let { time ->
            time != null && time.isNotNull && time.utcTime <= end!!.time && received[time.utcTime]?.contains(data.value) != true
        }
    }

    inner class Node(val topic: Topic) {
        private var last: Limit? = null
        private val gaps = ArrayDeque<Gap>()

        private val openGap get() = gaps.peekLast()?.takeIf { it.end == null }

        /** To be called for everything that the subscription delivers. It [isOutdated] if it comes from a former subscription. */
        fun received(data: DataValue, isOutdated: Boolean) {
            // A bad status often has no time, then it tells nothing about the gap
            val limit = Limit(data.sourceTime?.takeIf { it.isNotNull }?.utcTime ?: return, data.value)
            val isFirst = synchronized(this) {
                val open = openGap
                val gap = when {
                    isOutdated -> null.also { if (open?.isReceiving == false) open.start = limit }
                    open != null -> open.takeIf { connection.isConnected } // otherwise it was sent before the connection loss
                    data.statusCode.isOverflowSet && isAfterConnect() -> last?.let(::Gap)?.also(gaps::add)
                    else -> null
                }
                val isFirst = gap?.add(limit) == true
                if (gap != null && isComplete(gap)) close(gap, last!!) // a running filling can take long
                last = limit
                isFirst
            }
            if (isFirst) context.runOnContext { schedule(startDelay) }
        }

        @Synchronized
        internal fun openGap() {
            val start = last ?: return
            val open = openGap
            if (open != null && !open.isReceiving) return
            if (open != null) close(open, start)
            gaps.add(Gap(start))
        }

        /** The server needs some time to deliver everything from its queue. */
        private fun isComplete(gap: Gap) = gap.isReceivingFor(startDelay * 3 / 4)

        /** Returns whether there is a gap that is complete. */
        @Synchronized
        internal fun closeGap(): Boolean {
            openGap?.let { if (isComplete(it)) close(it, last!!) }
            return gaps.peekFirst()?.end != null
        }

        /** For a node that has not changed. */
        @Synchronized
        internal fun closeUnchangedGap(time: Long) {
            openGap?.let { if (!it.isReceiving) close(it, Limit(time, null)) }
        }

        private fun close(gap: Gap, end: Limit) {
            if (end.time <= gap.start.time) gaps.remove(gap) else gap.end = end
        }

        @get:Synchronized
        internal val isReceiving get() = openGap?.isReceiving == true

        @Synchronized
        private fun nextGap(): Gap? = gaps.peekFirst()?.takeIf { it.end != null }

        @Synchronized
        private fun remove(gap: Gap) = gaps.remove(gap)

        internal fun removeGaps() {
            while (true) remove(nextGap() ?: return)
        }

        /** Fills all gaps that have an end. */
        internal fun fill(filling: Filling): Future<Void> = repeatUntilDone {
            val gap = nextGap() ?: return@repeatUntilDone Future.succeededFuture(true)
            val end = gap.end!!
            if (gap.start.time < end.time - maxGapHours * TICKS_PER_HOUR) {
                gap.start = Limit(end.time - maxGapHours * TICKS_PER_HOUR, null)
                filling.shortened.add(topic)
            }
            filling.addPeriod(gap.start.time, end.time)
            fillGap(gap, filling).transform { result ->
                if (result.succeeded()) remove(gap) else failed(gap, result.cause(), filling)
                Future.succeededFuture(result.failed())
            }
        }

        internal fun failed(error: Throwable, filling: Filling) {
            nextGap()?.let { failed(it, error, filling) }
        }

        private fun failed(gap: Gap, error: Throwable, filling: Filling) {
            val cause = OpcUaHistoryReader.causeOf(error)
            if (connection.isConnected) gap.attempts++
            if (cause is OpcUaHistoryReader.RefusedException && cause.isFinal || gap.attempts >= MAX_ATTEMPTS) {
                remove(gap)
                filling.failures.add(Pair(topic, cause.message ?: cause.toString()))
                if (nextGap() != null) filling.hasRetries = true
            } else {
                logger.fine { "Reading the history of [${topic.topicName}] failed, try again: $cause" }
                filling.interrupted.add(topic)
                filling.hasRetries = true
            }
        }

        private fun fillGap(gap: Gap, filling: Filling): Future<Void> {
            val start = gap.start
            val range = reader.Range(NodeId.parse(topic.topicNode), DateTime(start.time), DateTime(gap.end!!.time))
            var isFirst = true
            return repeatUntilDone {
                val answer = range.next(pageSize).thenCompose { values ->
                    val later = if (isFirst && start.value != null) OpcUaHistoryReader.valuesAfter(values, start.time, start.value) else values
                    val missing = later.filter(gap::isMissing)
                    isFirst = false
                    connection.convert(missing).thenApply { Pair(missing, it) }
                }
                Future.fromCompletionStage(answer, context).compose { (missing, values) ->
                    val points = values.filter { it.hasValue() }.map { DataPoint(topic, it) }
                    deliver(topic, points).map {
                        filling.values += points.size
                        if (missing.isNotEmpty()) {
                            gap.start = Limit(missing.last().sourceTime!!.utcTime, missing.last().value)
                            gap.attempts = 0
                        }
                        range.isComplete
                    }
                }
            }.onFailure { range.release() }
        }
    }

    /** What is filled at once, for the log */
    internal class Filling {
        var topics = 0
        var values = 0L
        var withoutHistory = 0
        var hasRetries = false
        val shortened = HashSet<Topic>()
        val interrupted = ArrayList<Topic>()
        val failures = ArrayList<Pair<Topic, String>>()
        private var start = Long.MAX_VALUE
        private var end = 0L

        fun addPeriod(start: Long, end: Long) {
            this.start = minOf(this.start, start)
            this.end = maxOf(this.end, end)
        }

        override fun toString() = listOfNotNull(
            "Filled the gaps of [$topics] topics with [$values] values from the history of the server",
            if (end > 0) "period [${DateTime(start).javaInstant}] to [${DateTime(end).javaInstant}]" else null,
            if (withoutHistory > 0) "[$withoutHistory] topics have no history" else null,
            if (shortened.isNotEmpty()) "only the newest part of [${shortened.size}] gaps was read, because they are longer than MaxGapHours" else null,
            if (interrupted.isNotEmpty()) "[${interrupted.size}] topics are not complete and are continued later" else null,
            if (failures.isNotEmpty()) "[${failures.size}] gaps could not be filled: " + SubscribeRetry.describe(failures.map { "[${it.first.topicName}] (${it.second})" }) else null
        ).joinToString(", ")
    }

    // Milliseconds
    internal var startDelay = 2_000L // the first values of other nodes arrive in the meantime, and the server completes its history
    internal var retryDelay = 10_000L
    internal var queueDelay = 200L
    internal var lossDelay = 5_000L

    private val nodes = ConcurrentHashMap<Topic, Node>() // each resolved node of a topic
    @Volatile private var connectedAt = System.nanoTime()
    private var timer: Long? = null
    private var isFilling = false
    private val interruptions = AtomicInteger() // what was waiting for unchanged nodes has to start again
    private var hasUnchangedGaps = false

    private fun isAfterConnect() = System.nanoTime() - connectedAt < AFTER_CONNECT_NANOS

    fun getNode(topic: Topic): Node = nodes.computeIfAbsent(topic, ::Node)

    fun remove(topics: Collection<Topic>) {
        val names = topics.mapTo(HashSet()) { it.topicName }
        nodes.keys.removeIf { it.topicName in names }
    }

    /**
     * The connection is lost. If the server keeps the subscription, it delivers the values of its queue later. But not all
     * servers tell if the queue was too small, so the history has to show that nothing is missing. Can be called on any thread.
     */
    fun disconnected() {
        interruptions.incrementAndGet()
        nodes.values.forEach { it.openGap() }
    }

    /** There is a session again, gaps that were interrupted can be continued. Can be called on any thread. */
    fun connected() {
        connectedAt = System.nanoTime()
        interruptions.incrementAndGet()
        context.runOnContext {
            schedule(startDelay)
            if (hasUnchangedGaps) closeUnchangedGaps()
        }
    }

    /** The subscription is a new one. To be called before the topics are subscribed again. */
    fun subscriptionLost() {
        nodes.keys.removeIf { connection.getLoggers(it).isEmpty() }
        disconnected()
        hasUnchangedGaps = false // all nodes get a value again
    }

    /**
     * The subscription goes on, but without the values that the server could not keep. The nodes that change again tell
     * the end of the gap. For the others it is the current time, because the lost value can be the last one.
     * Later than that the reason is not the connection, and could come again and again. Can be called on any thread.
     */
    fun notificationsLost() {
        if (!isAfterConnect()) return
        context.runOnContext {
            disconnected() // can be open already, or closed by a value that came after the lost ones
            closeUnchangedGaps()
        }
    }

    /** If the connection is lost in the meantime, the values of the next one can still belong to the gaps. */
    private fun closeUnchangedGaps() {
        hasUnchangedGaps = true
        val current = interruptions.get()
        context.owner().setTimer(lossDelay) {
            if (interruptions.get() != current) return@setTimer
            Future.fromCompletionStage(connection.readServerTime(), context).onSuccess { time ->
                if (interruptions.get() != current) return@onSuccess
                hasUnchangedGaps = false
                nodes.values.forEach { it.closeUnchangedGap(time.utcTime - lossDelay * TICKS_PER_MS) }
                schedule(0)
            }.onFailure { logger.fine { "Can't read the time of the server: $it" } } // the next value or connection closes the gap
        }
    }

    private fun schedule(delay: Long) {
        if (timer != null || isFilling || connection.isStopped) return
        timer = context.owner().setTimer(maxOf(delay, 1)) {
            timer = null
            fill()
        }
    }

    private fun fill() {
        if (connection.isStopped || !connection.isConnected) return // continues with connected()
        val (wanted, unused) = nodes.values.filter { it.closeGap() }.partition { connection.getLoggers(it.topic).isNotEmpty() }
        unused.forEach { it.removeGaps() }
        if (wanted.isEmpty()) return scheduleNext()
        isFilling = true
        val filling = Filling()
        filling.topics = wanted.size
        selectWithHistory(ArrayDeque(wanted.chunked(MAX_NODES_PER_READ)), filling).compose { selected ->
            val queue = ArrayDeque(selected)
            Future.join(List(parallelNodes) { repeatUntilDone { queue.poll()?.fill(filling)?.map(false) ?: Future.succeededFuture(true) } })
        }.onComplete {
            isFilling = false
            if (it.failed()) logger.severe("Filling the gaps failed: ${it.cause()}")
            if (filling.failures.isEmpty()) logger.info(filling.toString()) else logger.warning(filling.toString())
            if (filling.hasRetries) schedule(retryDelay) else scheduleNext()
        }
    }

    /** For the nodes whose values have arrived in the meantime */
    private fun scheduleNext() {
        if (nodes.values.any { it.isReceiving || it.closeGap() }) schedule(startDelay)
    }

    private fun selectWithHistory(blocks: ArrayDeque<List<Node>>, filling: Filling, selected: List<Node> = emptyList()): Future<List<Node>> {
        val block = blocks.poll() ?: return Future.succeededFuture(selected)
        return Future.fromCompletionStage(reader.hasHistory(block.map { NodeId.parse(it.topic.topicNode) }), context).transform { result ->
            if (result.failed()) block.forEach { it.failed(result.cause(), filling) }
            val (with, without) = block.zip(result.result().orEmpty()).partition { it.second }
            without.forEach { it.first.removeGaps() }
            filling.withoutHistory += without.size
            selectWithHistory(blocks, filling, selected + with.map { it.first })
        }
    }

    /** Completes when all loggers have taken the values, so the slowest one determines the speed. */
    private fun deliver(topic: Topic, values: List<DataPoint>): Future<*> =
        Future.all(connection.getLoggers(topic).map { deliver(it, topic, values) })

    private fun deliver(logger: String, topic: Topic, values: List<DataPoint>): Future<Void> {
        var sent = 0
        return repeatUntilDone {
            if (connection.isStopped) return@repeatUntilDone Future.failedFuture("Driver is stopped")
            if (sent == values.size || logger !in connection.getLoggers(topic)) return@repeatUntilDone Future.succeededFuture(true)
            val block = values.subList(sent, minOf(sent + MAX_VALUES_PER_MESSAGE, values.size)).toList()
            connection.send(logger, block).transform { result ->
                val count = result.result() ?: 0
                sent += count
                when {
                    (result.cause() as? ReplyException)?.failureType() == ReplyFailure.NO_HANDLERS -> Future.succeededFuture(true) // the logger is gone
                    count == block.size -> Future.succeededFuture(false)
                    else -> Promise.promise<Boolean>().also { context.owner().setTimer(queueDelay) { _ -> it.complete(false) } }.future()
                }
            }
        }
    }

    /** A chain of futures would grow with each step. */
    private fun repeatUntilDone(step: () -> Future<Boolean>): Future<Void> {
        val done = Promise.promise<Void>()
        fun next() {
            step().onComplete { if (it.failed()) done.fail(it.cause()) else if (it.result()) done.complete() else next() }
        }
        next()
        return done.future()
    }

    companion object {
        private const val TICKS_PER_MS = 10_000L
        private const val TICKS_PER_HOUR = 3_600_000 * TICKS_PER_MS
        private const val MAX_ATTEMPTS = 3
        private const val MAX_NODES_PER_READ = 50
        private const val MAX_VALUES_PER_MESSAGE = 500
        private const val AFTER_CONNECT_NANOS = 120_000_000_000L
    }
}
