package at.rocworks.gateway.core.service

import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import java.lang.management.MemoryUsage

/** Writes the metrics of the drivers, the loggers and the Java runtime in the text format of Prometheus. */
object PrometheusMetrics {
    const val CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8"

    private class Sample(val labels: List<Pair<String, String>>, val value: Number, val suffix: String = "")

    fun format(components: List<ComponentHandler.ComponentRecord>): String {
        val result = StringBuilder()
        addComponents(result, components.filter { it.isActive })
        addRuntime(result)
        return result.toString()
    }

    private fun add(result: StringBuilder, name: String, type: String, help: String, samples: List<Sample>) {
        if (samples.isEmpty()) return
        result.append("# HELP $name $help\n# TYPE $name $type\n")
        samples.forEach { sample ->
            result.append(name).append(sample.suffix)
            if (sample.labels.isNotEmpty()) {
                result.append(sample.labels.joinToString(",", "{", "}") { (label, value) -> "$label=\"${escape(value)}\"" })
            }
            result.append(' ').append(sample.value).append('\n')
        }
    }

    private fun escape(value: String) = value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

    private fun addComponents(result: StringBuilder, components: List<ComponentHandler.ComponentRecord>) {
        // A component that was not created has no metrics, but it is not connected
        fun component(name: String, type: String, help: String, value: (ComponentHandler.ComponentRecord) -> Number?) =
            add(result, "gateway_component_$name", type, help, components.mapNotNull { component ->
                value(component)?.let { Sample(listOf("type" to component.type.name, "id" to component.id), it) }
            })

        fun isLogger(component: ComponentHandler.ComponentRecord) = component.group == Component.ComponentGroup.Logger

        component("connected", "gauge", "Whether the driver or logger is connected (1) or not (0).") {
            it.getConnection()?.let { connection -> if (connection.state == ConnectionStatus.State.Connected) 1 else 0 }
        }
        component("values_in_total", "counter", "Values that a driver received from its device, or a logger from the drivers.") {
            it.component?.metrics?.valuesIn?.get()
        }
        component("values_out_total", "counter", "Values that were written to the device or destination.") {
            it.component?.metrics?.valuesOut?.get()
        }
        component("values_lost_total", "counter", "Values of a logger that are never written.") {
            if (isLogger(it)) it.component?.metrics?.valuesLost?.get() else null
        }
        component("write_failures_total", "counter", "Values that a driver could not write, or failed attempts of a logger to write.") {
            it.component?.metrics?.writeFailures?.get()
        }
        component("subscription_failures_total", "counter", "Failed attempts to subscribe to a topic.") {
            it.component?.metrics?.subscriptionFailures?.get()
        }
        component("subscribed_topics", "gauge", "Topics that are subscribed at a driver.") {
            it.component?.metrics?.subscribedTopics?.invoke()
        }
        component("queue_values", "gauge", "Values in the memory queue of a logger.") {
            it.component?.metrics?.queue?.let { queue -> if (queue.isSizeInBytes) null else queue.getSize() }
        }
        component("queue_capacity_values", "gauge", "Number of values that fit into the memory queue of a logger.") {
            it.component?.metrics?.queue?.let { queue -> if (queue.isSizeInBytes) null else queue.getCapacity() }
        }
        component("queue_bytes", "gauge", "Used bytes of the disk queue of a logger.") {
            it.component?.metrics?.queue?.let { queue -> if (queue.isSizeInBytes) queue.getSize() else null }
        }
        component("queue_capacity_bytes", "gauge", "Size of the disk queue of a logger in bytes.") {
            it.component?.metrics?.queue?.let { queue -> if (queue.isSizeInBytes) queue.getCapacity() else null }
        }
    }

    // The names are the ones of the Java client library of Prometheus, so that existing dashboards work
    private fun addRuntime(result: StringBuilder) {
        fun runtime(name: String, type: String, help: String, samples: () -> List<Sample>) = try {
            add(result, name, type, help, samples())
        } catch (e: Exception) {
            // not available in this runtime, for example in a native executable
        } catch (e: LinkageError) {
            // the same
        }

        fun value(name: String, type: String, help: String, value: () -> Number?) =
            runtime(name, type, help) { listOfNotNull(value()?.let { Sample(emptyList(), it) }) }

        val memory = ManagementFactory.getMemoryMXBean()
        fun memory(name: String, help: String, value: (MemoryUsage) -> Long) = runtime("jvm_memory_$name", "gauge", help) {
            listOf("heap" to memory.heapMemoryUsage, "nonheap" to memory.nonHeapMemoryUsage)
                .filter { value(it.second) >= 0 } // -1 if there is no limit
                .map { Sample(listOf("area" to it.first), value(it.second)) }
        }
        memory("used_bytes", "Used bytes of a memory area.") { it.used }
        memory("committed_bytes", "Committed bytes of a memory area.") { it.committed }
        memory("max_bytes", "Maximum bytes of a memory area.") { it.max }

        val bufferPools = { ManagementFactory.getPlatformMXBeans(BufferPoolMXBean::class.java) }
        runtime("jvm_buffer_pool_used_bytes", "gauge", "Used bytes of a buffer pool.") {
            bufferPools().map { Sample(listOf("pool" to it.name), it.memoryUsed) }
        }
        runtime("jvm_gc_collection_seconds", "summary", "Time spent in a garbage collector.") {
            ManagementFactory.getGarbageCollectorMXBeans().filter { it.collectionCount >= 0 }.flatMap {
                val labels = listOf("gc" to it.name)
                listOf(Sample(labels, it.collectionCount, "_count"), Sample(labels, it.collectionTime / 1000.0, "_sum"))
            }
        }

        val threads = ManagementFactory.getThreadMXBean()
        value("jvm_threads_current", "gauge", "Current number of threads.") { threads.threadCount }
        value("jvm_threads_daemon", "gauge", "Current number of daemon threads.") { threads.daemonThreadCount }
        value("jvm_threads_peak", "gauge", "Highest number of threads.") { threads.peakThreadCount }
        value("jvm_threads_started_total", "counter", "Number of threads that were started.") { threads.totalStartedThreadCount }
        value("jvm_classes_currently_loaded", "gauge", "Number of loaded classes.") { ManagementFactory.getClassLoadingMXBean().loadedClassCount }

        value("process_start_time_seconds", "gauge", "Start time of the process since the Unix epoch in seconds.") {
            ManagementFactory.getRuntimeMXBean().startTime / 1000.0
        }
        val system = ManagementFactory.getOperatingSystemMXBean()
        value("process_cpu_seconds_total", "counter", "Used CPU time of the process in seconds.") {
            (system as? com.sun.management.OperatingSystemMXBean)?.processCpuTime?.takeIf { it >= 0 }?.let { it / 1_000_000_000.0 }
        }
        value("process_open_fds", "gauge", "Number of open file descriptors.") {
            (system as? com.sun.management.UnixOperatingSystemMXBean)?.openFileDescriptorCount
        }
        value("process_max_fds", "gauge", "Maximum number of open file descriptors.") {
            (system as? com.sun.management.UnixOperatingSystemMXBean)?.maxFileDescriptorCount
        }
    }
}
