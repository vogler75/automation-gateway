package at.rocworks.gateway.core.logger

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.temporal.ChronoUnit

class UniqueEventTimesTest {
    private val start = Instant.parse("2026-01-31T12:00:00Z")
    private val times = UniqueEventTimes(ChronoUnit.MILLIS, 1000)

    /** The difference to the start in microseconds */
    private fun apply(micros: Long, id: String?, node: String = "i=2253"): Long {
        val value = TopicValue(JsonObject().put("EventId", id), sourceTime = start.plusNanos(micros * 1000))
        val result = times.apply(DataPoint(Topic.parseTopic("opc/line1/event/$node"), value)).value
        assertEquals(value.value, result.value)
        return ChronoUnit.MICROS.between(start, result.sourceTime)
    }

    @Test
    fun `events of a node with the same time get different ones in their order`() {
        assertEquals(listOf(0L, 1000L, 2000L), listOf(apply(0, "a"), apply(300, "b"), apply(900, "c")))
        assertEquals(3000L, apply(1000, "d")) // the time is used already
        assertEquals(-5000L, apply(-5000, "e")) // an older one keeps its time
        assertEquals(0L, apply(0, "a", node = "i=1"))
    }

    @Test
    fun `a repeated event keeps its time`() {
        apply(0, "a")
        assertEquals(1000L, apply(0, "b"))
        assertEquals(1000L, apply(0, "b"))
        assertEquals(2000L, apply(0, null))
        assertEquals(3000L, apply(0, null))
    }

    @Test
    fun `more events than it remembers never get the same time`() {
        fun assertUnique(name: String, events: List<Long>) {
            val times = events.mapIndexed { index, micros -> apply(micros, "$index", node = name) }
            assertEquals(times.distinct().sorted(), times, name)
        }
        assertUnique("steady", (0L until 10_000L).map { it / 2 * 1000 })
        assertUnique("bursts", (0L until 10_000L).map { it / 300 * 100_000 })
        assertUnique("two bursts", List(3000) { 0L } + List(3000) { 1000L })
        // After the moved ones the events keep their times again
        assertEquals(60_000_000L, apply(60_000_000, "later", node = "two bursts"))
        assertEquals(60_001_000L, apply(60_000_000, "later 2", node = "two bursts"))
    }

    @Test
    fun `a large burst`() {
        assertEquals((0L until 100_000L).map { it * 1000 }, (0 until 100_000).map { apply(0, "$it") })
    }
}
