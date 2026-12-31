package at.rocworks.gateway.core.logger

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.service.ServiceHandler
import at.rocworks.gateway.core.service.SubscribeRetry
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

/** Starts and stops a logger with a disk queue. */
class LoggerBaseTest {
    @TempDir
    lateinit var directory: File

    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val topic = Topic.parseTopic("opc/demo/node/i=1")
    @Volatile private var subscriptions = 0
    @Volatile private var refused = false

    /** Stands for a database */
    private class Target {
        val values = CopyOnWriteArrayList<Any?>()
        @Volatile var reachable = true
        @Volatile var accepts = true
        @Volatile var blocked = false
        @Volatile var attempts = 0
    }

    private class TestLogger(config: JsonObject, private val target: Target) : LoggerBase(config) {
        @Volatile private var connected = false

        override fun open(): Future<Unit> =
            if (target.reachable) { connected = true; Future.succeededFuture() } else Future.failedFuture("not reachable")

        override fun close(): Future<Unit> {
            connected = false
            return Future.succeededFuture()
        }

        override fun isEnabled() = connected

        override fun writeExecutor() {
            val block = mutableListOf<Any?>()
            pollDatapointBlock { block.add(it.value.value) }
            if (block.isEmpty()) return
            target.attempts++
            while (target.blocked && connected) Thread.sleep(5)
            if (target.accepts && connected) {
                target.values.addAll(block)
                commitDatapointBlock()
            }
        }
    }

    @BeforeEach
    fun driver() {
        vertx.eventBus().consumer<JsonObject>("Opc/demo/Subscribe") { subscriptions++; it.reply(JsonObject().put("Ok", !refused)) }
        vertx.eventBus().consumer<JsonObject>("Opc/demo/Unsubscribe") { it.reply(JsonObject().put("Ok", true)) }
        ServiceHandler(vertx, Logger.getAnonymousLogger()).registerService("Opc", "demo", "Opc/demo").get()
    }

    @AfterEach
    fun close() {
        vertx.close().get()
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end, what)
            Thread.sleep(5)
        }
    }

    private fun logger(target: Target) = TestLogger(
        JsonObject()
            .put("Id", "test")
            .put("WriteParameters", JsonObject().put("QueueType", "DISK").put("DiskPath", directory.path).put("QueueSize", 65536))
            .put("Logging", JsonArray().add(JsonObject().put("Topic", topic.topicName))),
        target
    )

    private fun start(logger: TestLogger): String {
        val before = subscriptions
        val id = vertx.deployVerticle(logger).get()
        waitFor("subscription") { subscriptions > before }
        return id
    }

    private fun publish(values: IntRange) = values.forEach { vertx.eventBus().publish(topic.topicName, DataPoint(topic, TopicValue(it))) }

    /** The values in the file, which must not be in use */
    private fun storedValues(path: File = directory): List<Any?> {
        val queue = LoggerQueueDisk("test", Logger.getAnonymousLogger(), 65536, 1000, 0, path.path)
        queue.open()
        val values = mutableListOf<Any?>()
        queue.pollBlock { values.add(it.value.value) }
        queue.close()
        return values
    }

    private fun waitForStoredValues(count: Int) = waitFor("values in the file") {
        val copy = File(directory, "copy").also { it.mkdir() }
        File(directory, "test.buf").copyTo(File(copy, "test.buf"), overwrite = true)
        storedValues(copy).size == count
    }

    @Test
    fun startsAgainWithTheSameQueue() {
        val target = Target()
        val logger = logger(target)
        repeat(3) { round ->
            val id = start(logger)
            publish(round * 10 until round * 10 + 10)
            waitFor("values") { target.values.size == round * 10 + 10 }
            vertx.undeploy(id).get()
            assertEquals(emptyList<Any?>(), storedValues())
        }
        assertEquals((0 until 30).toList(), target.values)
    }

    @Test
    fun aNewLoggerContinuesWithTheValuesOfTheOldOne() {
        val target = Target().also { it.blocked = true }
        val first = start(logger(target))
        publish(1..10)
        waitFor("writer") { target.attempts > 0 }

        // Like a change of the configuration: the new logger starts while the old one is still writing
        val undeployed = vertx.undeploy(first)
        val second = vertx.deployVerticle(logger(target)).get()
        assertFalse(undeployed.isComplete)
        target.blocked = false
        undeployed.get()
        waitFor("values") { target.values.size >= 10 }
        waitFor("subscription") { subscriptions == 2 }
        publish(11..20)
        waitFor("values") { target.values.size >= 20 }
        vertx.undeploy(second).get()
        assertEquals((1..20).toList(), target.values)
        assertEquals(emptyList<Any?>(), storedValues())
    }

    @Test
    fun canBeStoppedWithoutAConnection() {
        val target = Target().also { it.reachable = false }
        val id = start(logger(target))
        publish(1..10)
        waitForStoredValues(10)
        vertx.undeploy(id).get()
        assertEquals((1..10).toList(), storedValues())

        target.reachable = true
        start(logger(target))
        waitFor("values") { target.values.size == 10 }
        assertEquals((1..10).toList(), target.values)
    }

    @Test
    fun aSecondLoggerWithTheSameIdDoesNotTouchTheFile() {
        val target = Target()
        val other = Target()
        val first = start(logger(target))
        val second = vertx.deployVerticle(logger(other)).get()
        publish(1..10)
        waitFor("values") { target.values.size == 10 }
        assertEquals(emptyList<Any?>(), other.values)
        assertEquals(1, subscriptions)
        vertx.undeploy(second).get()
        publish(11..20)
        waitFor("values") { target.values.size == 20 }
        vertx.undeploy(first).get()
        assertEquals(emptyList<Any?>(), storedValues())
    }

    @Test
    fun keepsValuesThatTheTargetDidNotAccept() {
        val target = Target().also { it.accepts = false }
        val id = start(logger(target))
        publish(1..10)
        waitFor("writer") { target.attempts > 0 }
        waitForStoredValues(10)
        vertx.undeploy(id).get()
        assertEquals((1..10).toList(), storedValues())
    }

    @Test
    fun subscribesAgainUntilTheDriverAcceptsTheTopic() {
        refused = true
        val target = Target()
        val logger = logger(target).also { it.subscribeRetry = SubscribeRetry(20, 40) }
        start(logger)
        waitFor("retries") { subscriptions >= 4 }
        refused = false
        val count = subscriptions
        waitFor("subscription") { subscriptions > count }
        Thread.sleep(150)
        publish(1..10)
        waitFor("values") { target.values.size >= 10 }
        assertEquals((1..10).toList(), target.values)
    }
}
