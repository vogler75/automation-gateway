package at.rocworks.gateway.core.dashboard

import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.ComponentHandler
import at.rocworks.gateway.core.service.ComponentMetrics
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

/** Keeps the last hour of the metrics in memory. It has its own thread, a queue can be locked while it writes to the disk. */
class DashboardSampler(private val logger: Logger) {
    companion object {
        const val INTERVAL_SECONDS = 5L
        const val MAX_MINUTES = 60
        internal const val MAX_SAMPLES = (MAX_MINUTES * 60 / INTERVAL_SECONDS).toInt()
    }

    /** Values per second since the previous sample, lost is the number of values in this time. Null if it is not known. */
    data class ComponentSample(val time: Instant, val connected: Boolean, val inRate: Double?, val outRate: Double?, val lost: Double?, val queueSize: Int?)
    data class GatewaySample(val time: Instant, val cpuCores: Double?, val heapUsed: Long?, val inRate: Double?, val outRate: Double?, val lost: Double?)

    private class Counters(val metrics: ComponentMetrics) {
        val valuesIn = metrics.valuesIn.get()
        val valuesOut = metrics.valuesOut.get()
        val valuesLost = metrics.valuesLost.get()
    }

    private class History {
        val samples = ArrayDeque<ComponentSample>()
        var counters: Counters? = null
    }

    private val components = HashMap<String, History>()
    private val gateway = ArrayDeque<GatewaySample>()
    private var previousNanos: Long? = null
    private var previousCpu: Long? = null
    private var executor: ScheduledExecutorService? = null
    private var stopped = false

    @Synchronized
    fun start() {
        if (stopped || executor != null) return
        executor = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "dashboard-sampler").also { it.isDaemon = true } }.also {
            it.scheduleWithFixedDelay(::trySample, 0, INTERVAL_SECONDS, TimeUnit.SECONDS)
        }
    }

    @Synchronized
    fun stop() {
        stopped = true
        executor?.shutdownNow()
        executor = null
    }

    private fun trySample() {
        try {
            sample(ComponentHandler.getAllComponents(), Instant.now(), System.nanoTime(), GatewayRuntime.cpuNanos())
        } catch (e: Exception) { // it would not be called again
            logger.warning("Can't read the metrics for the dashboard: $e")
        }
    }

    internal fun sample(records: List<ComponentHandler.ComponentRecord>, time: Instant, nanos: Long, cpuNanos: Long?) {
        // Read first, so that a queue that is locked does not block the queries
        val current = records.map { record ->
            val metrics = record.component?.metrics
            Triple(record, metrics?.let(::Counters), metrics?.queue?.getSize())
        }
        val heapUsed = GatewayRuntime.heapUsed()
        synchronized(this) {
            val seconds = previousNanos?.let { (nanos - it) / 1e9 }?.takeIf { it > 0 }
            components.keys.retainAll(records.map(::keyOf).toSet())
            val samples = current.map { (record, counters, queueSize) ->
                val history = components.getOrPut(keyOf(record)) { History() }
                val previous = history.counters
                history.counters = counters

                fun added(value: (Counters) -> Long): Double? {
                    if (counters == null || previous == null || seconds == null) return null
                    // The counters of a component that was replaced start again
                    val start = if (previous.metrics.origin === counters.metrics.origin) value(previous) else 0
                    return (value(counters) - start).toDouble()
                }

                val isLogger = record.group == Component.ComponentGroup.Logger
                val state = ComponentState.of(record).state
                ComponentSample(
                    time,
                    state == ComponentState.Connected || state == ComponentState.Running,
                    added { it.valuesIn }?.div(seconds!!),
                    added { it.valuesOut }?.div(seconds!!),
                    if (isLogger) added { it.valuesLost } else null,
                    queueSize
                ).also { add(history.samples, it) }
            }.zip(records)

            fun sum(group: Component.ComponentGroup, value: (ComponentSample) -> Double?) =
                if (seconds == null) null else samples.filter { it.second.group == group }.sumOf { value(it.first) ?: 0.0 }

            val cores = previousCpu?.let { previous -> if (seconds == null) null else cpuNanos?.let { (it - previous) / 1e9 / seconds } }
            add(gateway, GatewaySample(
                time, cores?.coerceAtLeast(0.0), heapUsed,
                sum(Component.ComponentGroup.Driver) { it.inRate },
                sum(Component.ComponentGroup.Logger) { it.outRate },
                sum(Component.ComponentGroup.Logger) { it.lost }
            ))
            previousNanos = nanos
            previousCpu = cpuNanos
        }
    }

    private fun keyOf(record: ComponentHandler.ComponentRecord) = "${record.type}/${record.id}"

    private fun <T> add(samples: ArrayDeque<T>, sample: T) {
        samples.addLast(sample)
        if (samples.size > MAX_SAMPLES) samples.removeFirst()
    }

    private fun startOf(minutes: Int, now: Instant) = now.minusSeconds(minutes.coerceIn(1, MAX_MINUTES) * 60L)

    /** The oldest sample first, empty if the component is not known yet */
    @Synchronized
    fun getSamples(record: ComponentHandler.ComponentRecord, minutes: Int, now: Instant = Instant.now()): List<ComponentSample> =
        startOf(minutes, now).let { start -> components[keyOf(record)]?.samples?.filter { it.time >= start }.orEmpty() }

    @Synchronized
    fun getGatewaySamples(minutes: Int, now: Instant = Instant.now()): List<GatewaySample> =
        startOf(minutes, now).let { start -> gateway.filter { it.time >= start } }

    @Synchronized
    fun getCpuCores(): Double? = gateway.lastOrNull()?.cpuCores
}
