package at.rocworks.gateway.core.service

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.eventbus.MessageConsumer
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

class TopicSubscriberTest {
    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val log = CopyOnWriteArrayList<LogRecord>()
    private val logger = Logger.getAnonymousLogger().also {
        it.addHandler(object : Handler() {
            override fun publish(record: LogRecord) { log.add(record) }
            override fun flush() {}
            override fun close() {}
        })
    }
    private val good = Topic.parseTopic("opc/demo/node/i=1")
    private val bad = Topic.parseTopic("opc/demo/node/i=2")
    private val values = CopyOnWriteArrayList<Any?>()

    private val broken: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val requests = CopyOnWriteArrayList<String>()
    private val unsubscribed = CopyOnWriteArrayList<String>()
    private var handlers = listOf<MessageConsumer<JsonObject>>()

    @AfterEach
    fun close() {
        vertx.close().get()
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: $what" }
            Thread.sleep(2)
        }
    }

    private fun startDriver() {
        handlers = listOf(
            vertx.eventBus().consumer("Opc/demo/Subscribe") {
                val name = it.body().getJsonObject("Topic").getString("topicName")
                requests.add(name)
                it.reply(JsonObject().put("Ok", name !in broken).put("Error", "unknown node"))
            },
            vertx.eventBus().consumer("Opc/demo/Unsubscribe") {
                it.body().getJsonArray("Topics").forEach { topic -> unsubscribed.add((topic as JsonObject).getString("topicName")) }
                it.reply(JsonObject().put("Ok", true))
            }
        )
        ServiceHandler(vertx, logger).registerService("Opc", "demo", "Opc/demo").get()
    }

    private fun stopDriver() = handlers.forEach { it.unregister().get() }

    private fun subscriber() = TopicSubscriber(vertx, logger, "test", listOf(good, bad, good), SubscribeRetry(20, 40)) { values.add(it.value.value) }

    private fun publish(topic: Topic, value: Int) = vertx.eventBus().publish(topic.topicName, DataPoint(topic, TopicValue(value)))

    private fun messages(level: Level, text: String) = log.filter { it.level == level && it.message.contains(text) }

    @Test
    fun `only the failed topics are tried again until they work`() {
        broken.add(bad.topicName)
        startDriver()
        subscriber().start()
        waitFor("retries") { requests.count { it == bad.topicName } >= 4 }
        broken.clear()
        waitFor("message") { messages(Level.INFO, "works again").isNotEmpty() }
        val count = requests.size
        Thread.sleep(150)
        assertEquals(count, requests.size)
        assertTrue(requests.count { it == good.topicName } <= 2) // at the start the status can come twice
        assertEquals(1, messages(Level.WARNING, "Can't subscribe").size)
        assertEquals(1, messages(Level.INFO, "works again").size)
        publish(good, 1)
        publish(bad, 2)
        waitFor("values") { values.size >= 2 }
        Thread.sleep(50)
        assertEquals(listOf(1, 2), values.sortedBy { it as Int })
    }

    @Test
    fun `a driver that comes up again gets the topics, but values arrive only once`() {
        startDriver()
        subscriber().start()
        repeat(3) { round ->
            waitFor("requests") { requests.containsAll(listOf(good.topicName, bad.topicName)) }
            values.clear()
            publish(good, round)
            waitFor("value") { values.isNotEmpty() }
            Thread.sleep(50)
            assertEquals(listOf<Any?>(round), values)
            stopDriver()
            requests.clear()
            startDriver()
        }
    }

    @Test
    fun `the retries end with the driver and start again with the next one`() {
        broken.add(bad.topicName)
        startDriver()
        subscriber().start()
        waitFor("retries") { requests.size >= 5 }
        stopDriver()
        Thread.sleep(150)
        requests.clear()
        startDriver()
        waitFor("requests") { requests.count { it == bad.topicName } >= 3 }
        broken.clear()
        waitFor("message") { messages(Level.INFO, "works again").isNotEmpty() }
    }

    @Test
    fun `stopping ends the retries and unsubscribes`() {
        broken.add(bad.topicName)
        startDriver()
        val subscriber = subscriber()
        subscriber.start()
        waitFor("retries") { requests.size >= 5 }
        subscriber.stop()
        waitFor("unsubscribe") { good.topicName in unsubscribed }
        val count = requests.size
        Thread.sleep(150)
        assertEquals(count, requests.size)
        publish(good, 1)
        Thread.sleep(50)
        assertEquals(0, values.size)
    }
}
