import org.apache.plc4x.java.api.PlcConnection
import org.apache.plc4x.java.api.model.PlcTag
import org.apache.plc4x.java.api.types.PlcResponseCode
import org.apache.plc4x.java.api.value.PlcValue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Reads and writes values for clients, next to the polling. Every address gets a result.
 *
 * With Modbus a missing answer holds up everything else until the request timeout of PLC4X, which is usually longer
 * than the timeouts here. PLC4X would execute the requests that wait in the meantime later, also the writes, although
 * the client got an error already. Therefore nothing new is sent before PLC4X has given up.
 */
class Plc4xRequests(private val protocol: Plc4xProtocol, private val readTimeout: Long, private val writeTimeout: Long) {
    private companion object {
        const val MAX_TAGS = 10 // in one request, all of them must be read within the timeout
        const val MAX_BATCH_TIME = 10_000L // clients wait 30 seconds
        const val MAX_LATE_TIME = 60_000L
    }

    private class NoAnswerException(message: String, val sent: Boolean) : Exception(message, null, false, false)

    private class Job<T>(val address: String) {
        var tag: PlcTag? = null
        var value: PlcValue? = null
        var result: Result<T>? = null

        fun fail(reason: String) {
            result = Result.failure(Exception(reason))
        }
    }

    private class Batch<T>(val group: String, val jobs: List<Job<T>>)

    /** Requests without an answer in time, for which PLC4X is still waiting */
    private val late = ConcurrentHashMap<CompletableFuture<*>, PlcConnection>()

    /** They are read last, so that the others don't have to wait for the next missing answer */
    private val silentGroups: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The results have the order of the addresses. The future never fails. */
    fun read(connection: PlcConnection, addresses: List<Any?>): CompletableFuture<List<Result<PlcValue>>> {
        val jobs = addresses.distinct().associateWith { address ->
            createJob<PlcValue>(connection, address).also { job -> protocol.unsupported(job.address)?.let(job::fail) }
        }
        val batches = jobs.values.filter { it.result == null }
            .groupBy { protocol.groupOf(it.address, it.address) }.entries.sortedBy { it.key in silentGroups }
            .flatMap { (group, jobs) -> divide(jobs.sortedBy { protocol.sortKey(it.address) }).map { Batch(group, it) } }
        return Execution(connection, batches, readTimeout, "") { jobs ->
            val started = System.nanoTime()
            val builder = connection.readRequestBuilder()
            jobs.forEachIndexed { index, job -> builder.addTag("$index", job.tag) }
            builder.build().execute().thenApply { response ->
                val codes = jobs.indices.map { response.getResponseCode("$it") }
                checkAnswer(connection, started, codes)
                jobs.forEachIndexed { index, job ->
                    val value = if (codes[index] == PlcResponseCode.OK) response.getPlcValue("$index") else null
                    when {
                        codes[index] != PlcResponseCode.OK -> job.fail(codes[index].name)
                        value == null -> job.fail("no value")
                        protocol.isUndecoded(job.address, value) -> job.fail("larger than a PDU, not supported by PLC4X")
                        else -> job.result = Result.success(value)
                    }
                }
            }
        }.start().thenApply { addresses.map { jobs.getValue(it).result!! } }
    }

    private fun <T> divide(jobs: List<Job<T>>): List<List<Job<T>>> {
        val requests = ArrayList<MutableList<Job<T>>>()
        jobs.forEach { job ->
            val last = requests.lastOrNull()?.takeIf { it.size < MAX_TAGS && protocol.isOneBlock(it.first().address, job.address) }
            if (last != null) last.add(job) else requests.add(mutableListOf(job))
        }
        return requests
    }

    /** Writes the values one after the other. The results have the same order. The future never fails. */
    fun write(connection: PlcConnection, values: List<Pair<Any?, Any?>>): CompletableFuture<List<Result<Unit>>> {
        val jobs = values.map { (address, value) ->
            createJob<Unit>(connection, address).also { if (it.result == null) setValue(connection, it, value) }
        }
        val batches = jobs.filter { it.result == null }.map { Batch(protocol.groupOf(it.address, it.address), listOf(it)) }
        return Execution(connection, batches, writeTimeout, ", the value can still be written later") { (job) ->
            val started = System.nanoTime()
            connection.writeRequestBuilder().addTag("value", job.tag, job.value).build().execute().thenApply { response ->
                val code = response.getResponseCode("value")
                checkAnswer(connection, started, listOf(code))
                if (code == PlcResponseCode.OK) job.result = Result.success(Unit) else job.fail(code.name)
            }
        }.start().thenApply { jobs.map { it.result!! } }
    }

    // PLC4X logs a stack trace if it gets an invalid address or value with a request

    private fun <T> createJob(connection: PlcConnection, address: Any?) = Job<T>(address.toString()).apply {
        tag = try {
            if (address is String) connection.parseTagAddress(address).orElse(null) else null
        } catch (_: Exception) {
            null
        }
        if (tag == null) fail("invalid address")
    }

    private fun setValue(connection: PlcConnection, job: Job<*>, value: Any?) {
        if (value == null) return job.fail("no value")
        job.value = try {
            connection.parseTagValue(job.tag, value).orElse(null)
        } catch (_: Exception) {
            null
        }
        if (job.value == null) job.fail("invalid value [${value.toString().take(100)}]")
    }

    private fun checkAnswer(connection: PlcConnection, started: Long, codes: List<PlcResponseCode>) {
        if (protocol.isUnanswered(connection, started, codes)) throw NoAnswerException("no answer", true)
    }

    private inner class Execution<T>(
        private val connection: PlcConnection,
        batches: List<Batch<T>>,
        private val timeout: Long,
        private val lateEffect: String,
        private val send: (List<Job<T>>) -> CompletableFuture<Unit>
    ) {
        private val queue = ArrayDeque(batches)
        private val maxTime = if (batches.sumOf { it.jobs.size } == 1) timeout else maxOf(MAX_BATCH_TIME, timeout)
        private val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxTime)
        private val silent = HashSet<String>() // groups
        private var answered = false

        fun start(): CompletableFuture<Unit> {
            while (true) {
                val batch = queue.removeFirstOrNull() ?: return CompletableFuture.completedFuture(Unit)
                val problem = when {
                    !connection.isConnected -> "not connected"
                    batch.group in silent -> "no answer to the request before"
                    silent.size > 1 && !answered -> "the device doesn't answer"
                    System.nanoTime() - end >= 0 -> "the whole request took longer than [$maxTime] ms"
                    else -> null
                } ?: return execute(batch).thenComposeAsync { start() }
                batch.jobs.forEach { it.fail(problem) }
            }
        }

        private fun execute(batch: Batch<T>): CompletableFuture<Unit> {
            val open = late.filterValues { it === connection }.keys
            return CompletableFuture.allOf(*open.toTypedArray()).handle { _, _ -> }
                .orTimeout(maxOf(end - System.nanoTime(), 0), TimeUnit.NANOSECONDS)
                .handle { _, error ->
                    if (error == null) sendInTime(batch.jobs)
                    else CompletableFuture.failedFuture(NoAnswerException("still waiting for the answer to an earlier request", false))
                }
                .thenCompose { it }
                .handle { _, error -> completed(batch, if (error is CompletionException) error.cause ?: error else error) }
        }

        private fun sendInTime(jobs: List<Job<T>>): CompletableFuture<Unit> {
            val answer = CompletableFuture<Unit>()
            // The jobs are not changed anymore after the timeout
            val copies = jobs.map { job -> Job<T>(job.address).also { it.tag = job.tag; it.value = job.value } }
            val response = try {
                send(copies)
            } catch (e: Exception) {
                CompletableFuture.failedFuture(e)
            }
            response.whenComplete { _, error -> if (error == null) answer.complete(Unit) else answer.completeExceptionally(error) }
            return answer.orTimeout(timeout, TimeUnit.MILLISECONDS).handle { _, error ->
                val cause = if (error is CompletionException) error.cause ?: error else error
                if (!response.isDone) {
                    val open = response.copy().orTimeout(MAX_LATE_TIME, TimeUnit.MILLISECONDS)
                    late[open] = connection
                    open.whenComplete { _, _ -> late.remove(open) }
                }
                when (cause) {
                    null -> jobs.zip(copies).forEach { (job, copy) -> job.result = copy.result }
                    is TimeoutException -> throw NoAnswerException(if (response.isDone) "no answer" else "no answer within [$timeout] ms$lateEffect", true)
                    else -> throw cause
                }
            }
        }

        private fun completed(batch: Batch<T>, error: Throwable?) {
            if (error is NoAnswerException) {
                if (error.sent) {
                    silent.add(batch.group)
                    silentGroups.add(batch.group)
                }
            } else if (connection.isConnected) {
                answered = true
                silentGroups.remove(batch.group)
            }
            if (error != null) batch.jobs.forEach { it.fail(error.message ?: error.toString()) }
            if (error is NoAnswerException || batch.jobs.size == 1) return
            // PLC4X joins neighbours, so one of them can fail all others. Read each of them on its own.
            batch.jobs.filter { it.result!!.isFailure }.forEach { queue.add(Batch(batch.group, listOf(it))) }
        }
    }
}
