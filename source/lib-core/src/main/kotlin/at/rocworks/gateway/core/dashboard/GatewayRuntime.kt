package at.rocworks.gateway.core.dashboard

import java.lang.management.ManagementFactory
import java.time.Instant

/** The process of the gateway. Some values are not available in every runtime, for example in a native executable. */
object GatewayRuntime {
    private fun <T> orNull(value: () -> T?): T? = try {
        value()
    } catch (e: Exception) {
        null
    } catch (e: LinkageError) {
        null
    }

    fun cpuNanos(): Long? = orNull {
        (ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean)?.processCpuTime?.takeIf { it >= 0 }
    }

    fun heapUsed(): Long? = orNull { ManagementFactory.getMemoryMXBean().heapMemoryUsage.used }
    fun heapMax(): Long? = orNull { ManagementFactory.getMemoryMXBean().heapMemoryUsage.max.takeIf { it >= 0 } } // -1 if there is no limit
    fun threads(): Int? = orNull { ManagementFactory.getThreadMXBean().threadCount }
    fun startTime(): Instant? = orNull { Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().startTime) }
    fun uptimeSeconds(): Double? = orNull { ManagementFactory.getRuntimeMXBean().uptime / 1000.0 }

    fun java() = describe("java.version", "java.vm.name")
    fun os() = listOfNotNull(System.getProperty("os.name"), System.getProperty("os.version")).joinToString(" ") +
        (System.getProperty("os.arch")?.let { " ($it)" } ?: "")

    private fun describe(version: String, name: String) =
        (System.getProperty(version) ?: "") + (System.getProperty(name)?.let { " ($it)" } ?: "")
}
