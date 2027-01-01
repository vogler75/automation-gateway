package at.rocworks.gateway.core.logger

import at.rocworks.gateway.core.data.DataPoint
import io.vertx.core.json.JsonObject
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * For destinations that keep only one value for each node and time. Events of the same node can have the same time,
 * all except the first one get the next free time then. An event that the server repeats keeps its time.
 * The [unit] is the resolution of the destination.
 */
internal class UniqueEventTimes(private val unit: ChronoUnit, private val maxTimes: Int = 10_000) {
    private data class Key(val system: String, val node: String, val time: Instant)
    private data class Node(val system: String, val node: String)
    private class Range(val start: Instant, var end: Instant)
    private data class Event(val original: Key, val id: String)

    private class Limited<K, V>(private val max: Int) : LinkedHashMap<K, V>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>) = size > max
    }

    private val used = Limited<Key, Unit>(maxTimes)
    private val next = Limited<Key, Instant>(maxTimes) // where to look for a free time
    private val moved = Limited<Node, Range>(maxTimes) // the latest range of a node without a free time, it can be longer than the memory of the used ones
    private val events = Limited<Event, Instant>(maxTimes)

    @Synchronized
    fun apply(point: DataPoint): DataPoint {
        val time = point.value.sourceTime.truncatedTo(unit)
        val key = Key(point.topic.systemName, point.topic.topicNode, time)
        val event = (point.value.value as? JsonObject)?.getString("EventId")?.let { Event(key, it) }
        val free = event?.let(events::get) ?: findFree(key)
        if (event != null) events[event] = free
        return if (free == point.value.sourceTime) point else point.copy(value = point.value.copy(sourceTime = free))
    }

    private fun findFree(key: Key): Instant {
        val node = Node(key.system, key.node)
        val range = moved[node]
        var time = next[key] ?: key.time
        while (true) {
            time = when {
                range != null && time >= range.start && time <= range.end -> range.end
                key.copy(time = time) in used -> time
                else -> break
            }.plus(1, unit)
        }
        when {
            time == key.time -> {}
            range == null || key.time > range.end -> moved[node] = Range(key.time, time)
            time > range.end -> range.end = time
        }
        used[key.copy(time = time)] = Unit
        next[key] = time.plus(1, unit)
        return time
    }
}
