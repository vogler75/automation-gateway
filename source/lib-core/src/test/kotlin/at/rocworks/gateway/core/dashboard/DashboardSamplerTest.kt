package at.rocworks.gateway.core.dashboard

import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.Component.ComponentType
import at.rocworks.gateway.core.service.ComponentHandler.ComponentRecord
import at.rocworks.gateway.core.service.ComponentMetrics
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.logging.Logger

class DashboardSamplerTest {
    private class Fake(override val metrics: ComponentMetrics) : Component(JsonObject()) {
        override fun getComponentGroup() = ComponentGroup.None
        override fun getComponentId() = ""
        override fun getComponentConfig() = config
    }

    private val start = Instant.parse("2027-01-02T10:00:00Z")
    private val sampler = DashboardSampler(Logger.getLogger("test"))
    private var seconds = 0L

    private fun record(type: ComponentType, id: String) = ComponentRecord(id, type, JsonObject().put("Enabled", true), Fake(ComponentMetrics()))
    private val ComponentRecord.metrics get() = component!!.metrics!!

    private fun sample(vararg records: ComponentRecord, after: Long = 5, cpuNanos: Long? = null) {
        seconds += after
        sampler.sample(records.toList(), now(), seconds * 1_000_000_000, cpuNanos)
    }

    private fun now() = start.plusSeconds(seconds)
    private fun last(record: ComponentRecord) = sampler.getSamples(record, 60, now()).last()
    private fun lastOfGateway() = sampler.getGatewaySamples(60, now()).last()

    @Test
    fun `rates are values per second`() {
        val driver = record(ComponentType.MqttDriver, "a")
        val second = record(ComponentType.OpcUaDriver, "a")
        val logger = record(ComponentType.MqttLogger, "a")
        val server = ComponentRecord("a", ComponentType.MqttServer, JsonObject().put("Enabled", true), null)
        driver.metrics.valuesIn.set(1000)
        sample(driver, second, logger, server, cpuNanos = 1_000_000_000)
        assertNull(last(driver).inRate)
        assertNull(lastOfGateway().run { inRate ?: outRate ?: lost ?: cpuCores })
        driver.metrics.valuesIn.addAndGet(100)
        driver.metrics.valuesOut.addAndGet(5)
        second.metrics.valuesIn.addAndGet(50)
        logger.metrics.valuesIn.addAndGet(70)
        logger.metrics.valuesOut.addAndGet(60)
        logger.metrics.valuesLost.addAndGet(3)
        sample(driver, second, logger, server, after = 10, cpuNanos = 16_000_000_000) // the real time counts, not the interval
        assertEquals(listOf<Any?>(10.0, 0.5, null, false), last(driver).run { listOf(inRate, outRate, lost, connected) })
        assertEquals(listOf<Any?>(7.0, 6.0, 3.0), last(logger).run { listOf(inRate, outRate, lost) })
        assertEquals(listOf(null, null, null, null), last(server).run { listOf(inRate, outRate, lost, queueSize) })
        assertEquals(listOf<Any?>(15.0, 6.0, 3.0, 1.5), lastOfGateway().run { listOf(inRate, outRate, lost, cpuCores) })
        assertTrue(lastOfGateway().heapUsed!! > 0)
        assertEquals(1.5, sampler.getCpuCores())
    }

    @Test
    fun `a component that is replaced has no negative rates`() {
        val old = record(ComponentType.MqttLogger, "a")
        old.metrics.valuesOut.set(1000)
        old.metrics.valuesLost.set(10)
        sample(old)
        listOf(10L, 2000L).forEach { value -> // also if the new counter is already higher
            val new = record(ComponentType.MqttLogger, "a")
            new.metrics.valuesOut.set(value)
            sample(new)
            assertEquals(listOf<Any?>(value / 5.0, 0.0), last(new).run { listOf(outRate, lost) })
        }
        assertEquals(3, sampler.getSamples(old, 60, now()).size)
    }

    @Test
    fun `a component that is started again continues`() {
        val old = record(ComponentType.MqttLogger, "a")
        old.metrics.valuesOut.set(1000)
        sample(old)
        val new = record(ComponentType.MqttLogger, "a")
        new.component!!.continueFrom(old.component!!)
        assertEquals(1000, new.metrics.valuesOut.get())
        new.metrics.valuesOut.addAndGet(10)
        sample(new)
        assertEquals(2.0, last(new).outRate)
    }

    @Test
    fun `a component that is removed disappears`() {
        val a = record(ComponentType.MqttLogger, "a")
        val b = record(ComponentType.MqttLogger, "b")
        sample(a, b)
        sample(a)
        assertEquals(emptyList<Any>(), sampler.getSamples(b, 60, now()))
        assertEquals(2, sampler.getSamples(a, 60, now()).size)
        b.metrics.valuesIn.set(100)
        sample(a, b)
        assertNull(last(b).inRate)
    }

    @Test
    fun `only one hour is kept`() {
        val a = record(ComponentType.MqttLogger, "a")
        repeat(1000) { sample(a) }
        listOf(1 to 13, 15 to 181, 60 to 720, 0 to 13, 999 to 720).forEach { (minutes, expected) ->
            assertEquals(expected, sampler.getSamples(a, minutes, now()).size)
            assertEquals(expected, sampler.getGatewaySamples(minutes, now()).size)
        }
        assertEquals(now(), last(a).time)
        seconds += 7200
        assertEquals(0, sampler.getSamples(a, 60, now()).size)
    }

    @Test
    fun `the sampler has one thread until it is stopped`() {
        fun threads() = Thread.getAllStackTraces().keys.count { it.name == "dashboard-sampler" }
        fun waitForThreads(expected: Int) {
            val end = System.nanoTime() + 5_000_000_000
            while (threads() != expected) assertTrue(System.nanoTime() < end) { "${threads()} threads" }.also { Thread.sleep(10) }
        }
        val before = threads()
        sampler.start()
        sampler.start()
        waitForThreads(before + 1)
        sampler.stop()
        waitForThreads(before)
        sampler.start() // too late, the server is already stopped
        waitForThreads(before)
    }
}
