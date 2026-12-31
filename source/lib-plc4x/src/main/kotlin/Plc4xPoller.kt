import org.apache.plc4x.java.api.PlcConnection
import org.apache.plc4x.java.api.exceptions.PlcRuntimeException
import org.apache.plc4x.java.api.messages.PlcReadResponse
import org.apache.plc4x.java.api.types.PlcResponseCode
import org.apache.plc4x.java.api.value.PlcValue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

/**
 * Reads the subscribed tags in batches, one poll at a time.
 *
 * PLC4X joins the tags of a request to blocks, so one unreadable address can fail its neighbours, and with Modbus
 * a missing answer fails the whole request. A failed batch therefore leaves the regular requests. It is read again
 * after them, and divided where it stops being readable. These repairs get a small share of the time only, so that
 * slow failures don't hold up the good tags. Divided batches are joined again after a while.
 */
class Plc4xPoller(
    private val logger: Logger,
    url: String,
    private val pollingTime: Long,
    private val pollingTimeout: Long,
    private val onlyChanges: Boolean,
    private val retryWaitTime: Long,
    private val rejoinTime: Long = 60_000,
    private val publish: (Plc4xTag, PlcValue) -> Unit,
    private val closeConnection: (PlcConnection) -> Unit
) {
    private companion object {
        const val MAX_SILENT_POLLS = 3
        const val PARALLEL_REQUESTS = 4
        const val MAX_REJOIN_TIME = 3_600_000L
        val NUMBER = Regex("\\d+")
    }

    private class Batch(val group: String, var tags: List<Plc4xTag>) {
        var triedAt = 0L
        var failed = false // not part of the regular requests
        var waited = false // failed for good or without an answer, so it was scheduled for a later retry
        var silent = false // there was no answer
        var retryAt = 0L

        // Search for the longest readable beginning of a failed batch, as number of tags
        var readable = 0
        var unreadable = Int.MAX_VALUE
        var next = Int.MAX_VALUE

        fun restartSearch() {
            readable = 0
            unreadable = Int.MAX_VALUE
            next = Int.MAX_VALUE
        }

        var rejoinAt: Long? = null // was divided from another batch
        var rejoined = false // joined again, but not yet read successfully
    }

    private class Poll(val connection: PlcConnection, regular: List<Batch>) {
        val started = System.nanoTime()
        val queue = ArrayDeque(regular)
        val unanswered = ArrayList<Batch>()
        var unansweredInRow = 0
        var answered = false
        val answeredGroups = HashSet<String>()
        var failure: String? = null
    }

    // Everything below is guarded by the lock
    private val lock = Any()
    private val batches = ArrayList<Batch>()
    private val rejoinTimes = HashMap<String, Long>() // by group
    private var currentPoll: Poll? = null
    private var nextRepairAt = System.nanoTime()
    private var nextSilentRepairAt = System.nanoTime() // each of them costs a timeout
    private var silentPolls = 0
    private var failing = false
    private var slow = false

    private val isS7 = url.startsWith("s7", ignoreCase = true)
    private val isModbus = url.startsWith("modbus", ignoreCase = true)

    // The S7 driver of PLC4X 1.0.0 returns wrong values with code OK if a block of joined tags exceeds a PDU
    // (240 bytes or more). Ten values of up to 8 bytes always fit, including the gaps between them.
    private val maxTags = if (isS7) 10 else Int.MAX_VALUE

    /** Returns the reason if PLC4X can't read this kind of address although it is valid. */
    fun unsupported(address: String): String? =
        if (isModbus && address.contains("STRING(", ignoreCase = true)) "PLC4X can't read Modbus strings with a length" else null

    fun add(tag: Plc4xTag) = synchronized(lock) {
        val group = groupOf(tag)
        val batch = batches.firstOrNull { it.group == group && !it.failed && it.rejoinAt == null && it.tags.size < maxTags }
        if (batch != null) {
            batch.tags += tag
        } else {
            // Join them later
            batches.filter { it.group == group && it.failed && it.rejoinAt == null }
                .forEach { it.rejoinAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(rejoinTime) }
            batches.add(Batch(group, listOf(tag)))
        }
        Unit
    }

    fun remove(tag: Plc4xTag) = synchronized(lock) {
        tag.active = false
        batches.forEach { batch ->
            if (tag in batch.tags) {
                batch.tags -= tag
                batch.restartSearch()
            }
        }
        batches.removeIf { it.tags.isEmpty() }
        Unit
    }

    /** There is a new connection, so try everything again. The batches take turns, because they are sorted by triedAt. */
    fun reset() = synchronized(lock) {
        currentPoll = null
        silentPolls = 0
        nextRepairAt = System.nanoTime()
        nextSilentRepairAt = nextRepairAt
        batches.forEach {
            it.failed = false
            it.waited = false
            it.restartSearch()
        }
    }

    /** Only tags of the same group share a request. */
    private fun groupOf(tag: Plc4xTag): String {
        val address = tag.address
        return when {
            isS7 && listOf("[", "STRING", "DTL").any { address.contains(it, ignoreCase = true) } -> "alone ${tag.name}"
            // Units and register types are separate, because one of them may never answer
            isModbus -> (if (address.first().isDigit()) address.take(1) else address.substringBefore(':')) + address.substringAfter('{', "")
            else -> ""
        }
    }

    fun poll(connection: PlcConnection) {
        val poll = synchronized(lock) {
            currentPoll?.let {
                // PLC4X queues requests without a limit. Never start a poll before the previous one is finished.
                if (it.connection === connection) {
                    checkDuration(it)
                    return
                }
            }
            rejoinBatches()
            val regular = batches.filter { !it.failed }.sortedWith(compareBy({ it.silent }, { it.triedAt })) // probably dead ones last
            if (regular.isEmpty() && nextRepair() == null) return
            Poll(connection, regular).also { currentPoll = it }
        }
        val requests = List(PARALLEL_REQUESTS) { readQueue(poll) }
        CompletableFuture.allOf(*requests.toTypedArray())
            .thenCompose { repair(poll, 0) }
            .whenComplete { _, error ->
                if (error != null) logger.severe("An error occurred at polling: $error")
                finish(poll)
            }
    }

    private fun readQueue(poll: Poll): CompletableFuture<Unit> {
        val batch = synchronized(lock) { if (isSilent(poll)) null else poll.queue.removeFirstOrNull() }
        return if (batch == null) CompletableFuture.completedFuture(Unit)
        else read(poll, batch).thenComposeAsync { readQueue(poll) }
    }

    /** Don't wait for the timeout of every single request if the PLC is gone. */
    private fun isSilent(poll: Poll) = poll.unansweredInRow >= if (poll.answered) PARALLEL_REQUESTS else 1

    private fun nextRepair(): Batch? {
        val now = System.nanoTime()
        return batches.filter {
            it.failed && now - it.retryAt >= 0 && now - (if (it.silent) nextSilentRepairAt else nextRepairAt) >= 0
        }.minWithOrNull(compareBy({ it.waited }, { it.retryAt }))
    }

    private fun repair(poll: Poll, used: Long): CompletableFuture<Unit> {
        val batch = synchronized(lock) { if (isSilent(poll)) null else nextRepair() }
            ?: return CompletableFuture.completedFuture(Unit)
        val started = System.nanoTime()
        return read(poll, batch).thenComposeAsync { answered ->
            val now = System.nanoTime()
            val total = if (answered) used + now - started else used
            synchronized(lock) {
                if (!answered) nextSilentRepairAt = now + 9 * (now - started)
                else if (total >= TimeUnit.MILLISECONDS.toNanos(pollingTime) / 4) nextRepairAt = now + 3 * total
            }
            repair(poll, total)
        }
    }

    /** Reads a batch with one request. Returns false if there was no answer. The future never fails. */
    private fun read(poll: Poll, batch: Batch): CompletableFuture<Boolean> {
        val started = System.nanoTime()
        val (all, tags) = synchronized(lock) {
            batch.triedAt = started
            Pair(batch.tags, batch.tags.take(batch.next))
        }
        if (tags.isEmpty()) return CompletableFuture.completedFuture(true) // unsubscribed in the meantime
        val response: CompletableFuture<out PlcReadResponse> = try {
            val builder = poll.connection.readRequestBuilder()
            tags.forEach { builder.addTagAddress(it.name, it.address) }
            builder.build().execute()
        } catch (e: Exception) {
            CompletableFuture.failedFuture(e)
        }
        return response.handle { result, error ->
            val failures = LinkedHashMap<Plc4xTag, String>()
            var answered = true
            var problem: String? = null
            if (result == null) {
                val cause = if (error is CompletionException) error.cause ?: error else error
                problem = cause?.toString() ?: "No response"
                // PLC4X may also fail to decode an answer
                answered = cause is RuntimeException && cause !is PlcRuntimeException && poll.connection.isConnected
                tags.forEach { failures[it] = problem }
            } else {
                var internalErrors = 0
                tags.forEach { tag ->
                    val code = result.getResponseCode(tag.name)
                    if (code == PlcResponseCode.INTERNAL_ERROR) internalErrors++
                    val value = if (code == PlcResponseCode.OK) result.getPlcValue(tag.name) else null
                    when {
                        code != PlcResponseCode.OK -> failures[tag] = code.name
                        value == null -> failures[tag] = "no value"
                        isUndecoded(tag, value) -> failures[tag] = "larger than a PDU, not supported by PLC4X"
                        else -> deliver(poll, tag, value)
                    }
                }
                // This is how S7 reports a missing answer
                if (internalErrors == tags.size &&
                    (!poll.connection.isConnected || System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(1))) {
                    answered = false
                    problem = "No answer from the PLC"
                }
            }
            synchronized(lock) {
                if (poll === currentPoll) {
                    if (!answered) {
                        poll.unanswered.add(batch)
                        poll.unansweredInRow++
                        poll.failure = problem
                        batch.silent = true
                        if (batch.group !in poll.answeredGroups) {
                            // The whole unit is probably gone, so don't wait for the timeout of each of its batches
                            batches.forEach { if (it.failed && it.group == batch.group) it.silent = true }
                        }
                    } else {
                        poll.answered = true
                        poll.answeredGroups.add(batch.group)
                        poll.unansweredInRow = 0
                        batch.silent = false
                        when {
                            batch.tags !== all -> batch.restartSearch() // subscriptions changed, so read it again
                            failures.isEmpty() -> succeeded(batch, tags)
                            else -> failed(batch, tags, failures)
                        }
                    }
                }
            }
            answered
        }.exceptionally { error ->
            logger.severe("Processing a response failed: $error")
            true
        }
    }

    // S7 values which don't fit into a PDU are returned as raw bytes, whatever their type is
    private fun isUndecoded(tag: Plc4xTag, value: PlcValue) =
        isS7 && value.getObject() is ByteArray && !tag.address.substringAfterLast(':').startsWith("BYTE", ignoreCase = true)

    private fun deliver(poll: Poll, tag: Plc4xTag, value: PlcValue) {
        val text = value.toString()
        val changed = synchronized(lock) {
            if (!tag.active || poll !== currentPoll) return // unsubscribed or reconnected in the meantime
            val changed = tag.lastValue != text
            tag.lastValue = text
            changed
        }
        if (changed || !onlyChanges) try {
            publish(tag, value)
        } catch (e: Exception) {
            logger.severe("Processing a value of [${tag.address}] failed [$e]")
        }
    }

    private fun succeeded(batch: Batch, tags: List<Plc4xTag>) {
        val recovered = tags.filter { it.error != null }.onEach { it.error = null }
        if (recovered.isNotEmpty()) logger.info("${describe(recovered)} works again.")
        if (batch.waited) {
            // Whatever the reason was, it may be gone for the others too
            batches.forEach { if (it.failed && it.group == batch.group) it.retryAt = System.nanoTime() }
        }
        batch.waited = false
        if (tags.size < batch.tags.size) {
            batch.readable = tags.size
            continueSearch(batch, "")
        } else {
            if (batch.rejoined) rejoinTimes.remove(batch.group)
            batch.rejoined = false
            batch.failed = false
            batch.restartSearch()
        }
    }

    private fun failed(batch: Batch, tags: List<Plc4xTag>, failures: Map<Plc4xTag, String>) {
        when {
            batch.tags.size == 1 -> giveUp(batch, failures.values.first())
            failures.size < tags.size -> {
                // PLC4X has used several blocks, and not all of them are readable
                split(batch, failures.keys)
                batch.failed = false
                batch.waited = false
                batch.restartSearch()
            }
            !batch.failed -> {
                // Try it once more before dividing it, it may be a temporary problem
                batch.tags = batch.tags.sortedBy(::sortKey)
                batch.failed = true
                batch.waited = false
                batch.retryAt = System.nanoTime()
                batch.restartSearch()
            }
            else -> {
                batch.waited = false
                batch.unreadable = tags.size
                continueSearch(batch, failures.values.first())
            }
        }
    }

    /** Divide the batch if the longest readable beginning is known. An unreadable address is behind it. */
    private fun continueSearch(batch: Batch, error: String) {
        batch.retryAt = System.nanoTime()
        if (batch.unreadable == 1) {
            giveUp(split(batch, setOf(batch.tags.first())), error)
            batch.restartSearch()
        } else if (batch.unreadable - batch.readable == 1) {
            split(batch, batch.tags.take(batch.readable).toSet()).failed = false
            batch.restartSearch()
        } else {
            batch.next = (batch.readable + batch.unreadable) / 2
        }
    }

    /** Moves the tags to a new failed batch, which is read next. */
    private fun split(batch: Batch, tags: Set<Plc4xTag>): Batch {
        val now = System.nanoTime()
        val time = rejoinTimes[batch.group] ?: rejoinTime
        if (batch.rejoined) rejoinTimes[batch.group] = minOf(time * 2, MAX_REJOIN_TIME)
        batch.rejoined = false
        batch.rejoinAt = now + TimeUnit.MILLISECONDS.toNanos(time)
        val (moved, kept) = batch.tags.partition { it in tags }
        batch.tags = kept
        return Batch(batch.group, moved.sortedBy(::sortKey)).also {
            it.failed = true
            it.retryAt = now
            it.triedAt = batch.triedAt
            it.rejoinAt = batch.rejoinAt
            batches.add(it)
        }
    }

    private fun giveUp(batch: Batch, error: String) {
        batch.failed = true
        batch.waited = true
        batch.retryAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(retryWaitTime)
        val changed = batch.tags.filter { it.error != error }.onEach { it.error = error }
        if (changed.isNotEmpty()) logger.warning("${describe(changed)} can't be read, trying again later: $error")
    }

    private fun describe(tags: List<Plc4xTag>) =
        "Tag [${tags.first().address}]" + if (tags.size > 1) " and [${tags.size - 1}] more" else ""

    /** Neighbours stay together if the numbers in the address are sorted by value. */
    private fun sortKey(tag: Plc4xTag) = tag.address.replace(NUMBER) { it.value.padStart(10, '0') }

    private fun rejoinBatches() {
        val now = System.nanoTime()
        val groups = batches.filter { !it.failed && it.rejoinAt?.let { at -> now - at >= 0 } == true }.map { it.group }.toSet()
        groups.forEach { group ->
            val parts = batches.filter { it.group == group && !it.failed }
            if (parts.size == 1) {
                if (batches.none { it.group == group && it.failed }) parts.first().rejoinAt = null
            } else {
                batches.removeAll(parts.toSet())
                parts.flatMap { it.tags }.sortedBy(::sortKey).chunked(maxTags).forEach {
                    batches.add(Batch(group, it).apply { rejoined = true })
                }
            }
        }
    }

    private fun finish(poll: Poll): Unit = synchronized(lock) {
        if (currentPoll !== poll) return // there is a new connection
        currentPoll = null
        poll.unanswered.filter { it in batches }.forEach {
            // Without any answer it is a problem of the connection and not of the tags
            if (poll.answered || it.failed) {
                val same = if (it.group in poll.answeredGroups) listOf(it) else batches.filter { other -> other.group == it.group }
                same.forEach { other ->
                    other.silent = true
                    giveUp(other, poll.failure ?: "No answer")
                }
            }
        }
        if (poll.answered) {
            silentPolls = 0
            if (failing) logger.info("Polling works again.")
            failing = false
            if (!checkDuration(poll)) slow = false
        } else if (poll.unanswered.isNotEmpty()) {
            if (!failing) logger.warning("Polling failed, trying again until it works: ${poll.failure}")
            failing = true
            silentPolls++
            if (silentPolls >= MAX_SILENT_POLLS && poll.connection.isConnected) {
                // A connection can be dead without being closed, for example after a network failure
                silentPolls = 0
                logger.warning("No answer to [$MAX_SILENT_POLLS] polls in a row, closing the connection.")
                closeConnection(poll.connection)
            }
        }
    }

    private fun checkDuration(poll: Poll): Boolean {
        val tooLong = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - poll.started) > pollingTimeout
        if (tooLong && !slow) {
            slow = true
            logger.warning("Polling takes longer than [$pollingTimeout] ms. The next poll starts when the current one is finished.")
        }
        return tooLong
    }
}
