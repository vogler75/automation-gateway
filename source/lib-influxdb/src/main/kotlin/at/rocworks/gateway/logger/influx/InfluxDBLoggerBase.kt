package at.rocworks.gateway.logger.influx

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.logger.LimitedLog
import at.rocworks.gateway.core.logger.LoggerBase
import io.vertx.core.Future
import io.vertx.core.json.JsonObject
import java.time.temporal.ChronoUnit

/** Writes the values as line protocol. [T] is the client of the InfluxDB version. */
abstract class InfluxDBLoggerBase<T : Any>(config: JsonObject) : LoggerBase(config) {
    protected val url: String = config.getString("Url") ?: ""
    protected val username: String = config.getString("Username") ?: ""
    protected val password: String = config.getString("Password") ?: ""

    private class Connection<T>(val client: T, val http: InfluxDBHttp)

    /** Milliseconds between two attempts to connect */
    internal var connectRetryPause = 5_000L
    override val connectRetryTime get() = connectRetryPause

    @Volatile
    private var connection: Connection<T>? = null
    @Volatile
    private var connecting: InfluxDBHttp? = null

    override val uniqueTimeUnit = ChronoUnit.MILLIS

    protected val session: T? get() = connection?.client

    /** Must not keep a client open when it fails. */
    internal abstract fun createClient(http: InfluxDBHttp): T

    protected abstract fun closeClient(client: T)

    /** Fails when the server is not reachable. Returns the version of the server. */
    protected abstract fun checkConnection(client: T): String

    protected abstract fun lineOf(dp: DataPoint): String

    protected abstract fun writeLines(client: T, lines: String)

    /** The server has refused to write anything, but it can be possible to repair it. */
    protected open fun repairAccess(status: Int) {}

    override fun open(): Future<Unit> {
        try {
            val connection = createConnection()
            val version = try {
                checkConnection(connection.client)
            } catch (e: Exception) {
                closeConnection(connection)
                throw e
            }
            setConnection(connection)
            logger.info("InfluxDB connected [$version]")
            return Future.succeededFuture()
        } catch (e: Exception) {
            logger.severe("InfluxDB connect failed! [${e.message}]")
            return Future.failedFuture(e)
        } finally {
            connecting = null
        }
    }

    private fun createConnection(): Connection<T> {
        val http = InfluxDBHttp()
        connecting = http
        if (isStopping()) http.cancel()
        try {
            return Connection(createClient(http), http)
        } catch (e: Exception) {
            http.close()
            throw e
        }
    }

    @Synchronized
    private fun setConnection(connection: Connection<T>) {
        this.connection?.let(::closeConnection)
        this.connection = connection
    }

    private fun closeConnection(connection: Connection<T>) {
        connection.http.cancel()
        closeClient(connection.client)
        connection.http.close()
    }

    /** Called by the writer thread. */
    protected fun replaceClient() {
        val connection = try {
            createConnection()
        } finally {
            connecting = null
        }
        synchronized(this) {
            if (isStopping()) closeConnection(connection) else setConnection(connection)
        }
    }

    override fun onStop() {
        connecting?.cancel()
    }

    @Synchronized
    override fun close(): Future<Unit> {
        connection?.let(::closeConnection)
        connection = null
        skippedPoints.flush()
        return Future.succeededFuture()
    }

    override fun isEnabled(): Boolean {
        return connection != null
    }

    // --------------------------------------------------------------------------------------------------------------

    private class Line(val dp: DataPoint, val text: String)

    /** A part of the block which is not written yet. */
    private class Part(val lines: List<Line>, var failedAt: Long? = null) {
        var failures = 0
        var proofs = 0
        var proofTime = 0L

        /** It has failed before, and other values were written since then. */
        fun isProven(written: Long) = failedAt.let { it != null && written > it }

        /** It has failed, and it is not worth to try it again before other values were written. */
        fun isUnproven(written: Long) = failures > 0 && !isProven(written)
    }

    companion object {
        private const val MAX_BLOCK_FAILURES = 2
        private const val MAX_POINT_FAILURES = 20
        private const val MAX_LAST_ATTEMPTS = 3
        private const val MAX_FAILURES_IN_ROW = 5
        private const val MAX_RESPONSES_IN_ROW = 100
        private const val MAX_UNPROVEN_POINTS = 10_000
        private const val MAX_RETRY_AFTER = 60_000L
        private const val FAILURE_LOG_INTERVAL_NANOS = 60_000_000_000L
    }

    /** Milliseconds between two attempts, longer after each failure up to the maximum */
    internal var retryPause = 1_000L
    internal var maxRetryPause = 10_000L

    // All of this belongs to the writer thread
    private var writer: Thread? = null
    private val pending = ArrayDeque<Part>()
    private var written = 0L
    private var recoveredAt = 0L // when values were written which had failed before, as a count of written values
    private var extendedAt = -1L
    private var failedAttempts = 0
    private var isFailureLogged = false
    private val failureLogTimes = HashMap<String, Long>()

    private val skippedPoints = LimitedLog(logger, "values were skipped, because they can not be written", 10)

    override fun writeExecutor() {
        if (connection == null) {
            Thread.sleep(100)
            return
        }
        skippedPoints.flushAfterInterval()

        // After a restart the queue starts again with everything that is not committed
        if (writer !== Thread.currentThread()) {
            writer = Thread.currentThread()
            pending.clear()
            extendedAt = -1
            failedAttempts = 0
        }

        if (pending.isEmpty()) {
            val block = ArrayList<DataPoint>()
            if (pollDatapointBlock { block.add(it) } == 0) return
            addPart(block)
        }

        val before = written
        val failure = writePending()
        if (failure != null) {
            // If others were written, the values can be the reason
            if (failure.isUnavailable || written == before) connectionStatus.disconnected(failure.message ?: "Write failed")
            else connectionStatus.error(failure.message ?: "Write failed")
            logFailure(failure)
            pauseAfter(failure)
        } else if (pending.isEmpty()) {
            commitDatapointBlock()
            if (isFailureLogged) logger.info("Values are written again")
            isFailureLogged = false
        }
    }

    private fun addPart(points: List<DataPoint>) {
        val lines = points.mapNotNull { dp ->
            try {
                Line(dp, lineOf(dp))
            } catch (e: Exception) { // for example a time outside the range of a timestamp
                skip(dp, e.toString())
                null
            }
        }
        if (lines.isNotEmpty()) pending.addFirst(Part(lines))
    }

    /** Returns the failure when the rest must be repeated after a pause. */
    private fun writePending(): WriteFailure? {
        val writtenBefore = written
        var failuresInRow = 0
        while (pending.isNotEmpty()) {
            val part = pending.removeFirst()
            val failure = write(part)
            if (failure == null) {
                failuresInRow = 0
            } else if (failure.isRejection) {
                if (part.lines.size == 1 || failure.droppedPoints == part.lines.size) {
                    part.lines.forEach { skip(it.dp, failure.message) }
                } else {
                    split(part)
                }
            } else if (failure.isUnavailable) {
                pending.addFirst(part)
                repair(failure)
                return failure
            } else {
                // The values can be the reason, for example when a proxy or a crash of the server ends the request
                failuresInRow++
                handleUnclearFailure(part, failure)
                val maxFailures = if (failure.status > 0 && written > writtenBefore) MAX_RESPONSES_IN_ROW else MAX_FAILURES_IN_ROW
                if (pending.isNotEmpty() && (failuresInRow >= maxFailures || pending.first().isUnproven(written))) {
                    if (!addEvidence()) return failure
                }
            }
            // The rest stays in the queue
            if (isStopping()) return null
        }
        return null
    }

    /** Rejected values often have the same field or are too old, so the order keeps them together. */
    private fun split(part: Part) {
        val lines = part.lines.sortedWith(
            compareBy({ it.dp.topic.systemName }, { numberOf(it.dp) == null }, { it.dp.value.sourceTime() })
        )
        val half = lines.size / 2
        listOf(lines.subList(half, lines.size), lines.subList(0, half)).forEach {
            pending.addFirst(Part(it, written))
        }
    }

    /**
     * Values are only the reason for a failure if they fail again after other values were written.
     * A single value must fail many times in this way before it is skipped, because a server can also fail at random.
     * It does fail at random if it accepts something that it has refused before, so such a time does not count.
     */
    private fun handleUnclearFailure(part: Part, failure: WriteFailure) {
        val isProven = part.isProven(written)
        val isRandom = part.failedAt.let { it != null && recoveredAt > it }
        val now = System.nanoTime()
        if (isProven && !isRandom && (part.proofs == 0 || now - part.proofTime >= retryPause * 1_000_000)) {
            part.proofs++
            part.proofTime = now
        }
        part.failures++
        part.failedAt = written
        when {
            isProven && part.lines.size > 1 -> split(part)
            part.proofs >= MAX_POINT_FAILURES -> if (!isWrittenAtLast(part)) skip(part.lines.first().dp, failure.message)
            else -> pending.addLast(part) // try others first
        }
    }

    /** A load balancer can send every second request to a broken server, and this value was always one of them. */
    private fun isWrittenAtLast(part: Part) = (1..MAX_LAST_ATTEMPTS).any { write(part) == null }

    /**
     * Without other values it would stay unclear if the rest of the block or the server is the reason.
     * Returns true if there are enough new values to go on without a pause.
     */
    private fun addEvidence(): Boolean {
        if (!pending.all { it.isUnproven(written) }) return false
        val part = pending.firstOrNull { it.lines.size > 1 }
        // One more block is enough as long as nothing can be written
        if ((part == null || written > extendedAt) && pending.size < writeParameterBlockSize + MAX_UNPROVEN_POINTS) {
            val points = ArrayList<DataPoint>()
            if (extendDatapointBlock(writeParameterBlockSize) { points.add(it) } > 0) {
                extendedAt = written
                addPart(points)
                return points.size == writeParameterBlockSize
            }
        }
        if (part != null && part.failures >= MAX_BLOCK_FAILURES) {
            pending.remove(part)
            split(part)
        }
        return false
    }

    private fun write(part: Part): WriteFailure? {
        try {
            val client = session ?: return WriteFailure(0, "Not connected", isSent = false)
            writeLines(client, part.lines.joinToString("\n") { it.text })
        } catch (e: Exception) {
            writeFailed()
            return generateSequence<Throwable>(e) { it.cause }.filterIsInstance<WriteFailure>().firstOrNull()
                ?: WriteFailure(0, e.toString(), e)
        }
        valuesWritten(part.lines.size)
        connectionStatus.connected()
        written += part.lines.size
        if (part.failures > 0) recoveredAt = written
        failedAttempts = 0
        return null
    }

    private fun repair(failure: WriteFailure) {
        if (isStopping()) return
        try {
            repairAccess(failure.status)
        } catch (e: Exception) {
            logger.fine { "Error repairing the access [${e.message}]" }
        }
    }

    private fun logFailure(failure: WriteFailure) {
        if (isStopping()) return
        val kind = "${failure.status} ${failure.cause?.javaClass}"
        val now = System.nanoTime()
        val last = failureLogTimes[kind]
        if (last != null && now - last < FAILURE_LOG_INTERVAL_NANOS) return
        failureLogTimes[kind] = now
        isFailureLogged = true
        logger.severe("Error writing batch, repeat it until it works [${failure.message}]")
    }

    private fun pauseAfter(failure: WriteFailure) {
        failedAttempts++
        val pause = maxOf(minOf(failedAttempts * retryPause, maxRetryPause), minOf(failure.retryAfterMs, MAX_RETRY_AFTER))
        val end = System.nanoTime() + pause * 1_000_000
        while (!isStopping() && System.nanoTime() < end) Thread.sleep(minOf(pause, 100))
    }

    private fun skip(dp: DataPoint, reason: String?) {
        valuesLost(1)
        skippedPoints.add {
            "Value of [${dp.topic.topicName}] with source time [${dp.value.sourceTimeAsISO()}] skipped, it can not be written [$reason]"
        }
    }

    /** InfluxDB has no number for NaN and Infinity, they are written as text. */
    protected fun numberOf(dp: DataPoint): Double? = dp.value.valueAsDouble()?.takeIf { it.isFinite() }
}
