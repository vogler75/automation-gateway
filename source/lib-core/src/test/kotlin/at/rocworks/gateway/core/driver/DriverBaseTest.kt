package at.rocworks.gateway.core.driver

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.service.ComponentLogger
import at.rocworks.gateway.core.service.SubscribeRetry
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.eventbus.Message
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.logging.Level

class DriverBaseTest {
    private class Item(override val item: String) : MonitoredItem()

    /** The device refuses the topics in [broken], and answers the ones in [held] only when the test wants it. */
    private class FakeDriver(id: String, startup: List<String>) : DriverBase(
        JsonObject().put("Id", id).put("SubscribeOnStartup", JsonArray(startup))
    ) {
        val broken: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val held = ConcurrentHashMap<String, Promise<List<MonitoredItem>>>()
        val requests = CopyOnWriteArrayList<String>()
        val active = CopyOnWriteArrayList<MonitoredItem>() // on the device

        init { subscribeRetry = SubscribeRetry(20, 40) }

        override fun getType() = Topic.SystemType.Opc
        override fun getComponentGroup() = ComponentGroup.Driver
        override fun connect(): Future<Boolean> = Future.succeededFuture(true)
        override fun disconnect(): Future<Boolean> = Future.succeededFuture(true)

        private fun name(topic: Topic) = topic.topicName.substringAfterLast('/')

        override fun subscribeTopics(topics: List<Topic>) = topics.associateWith { topic ->
            requests.add(name(topic))
            // Two items, like a path with a wildcard
            val items = listOf(Item(name(topic)), Item(name(topic))).onEach(active::add)
            val result = held[name(topic)]?.future() ?: Future.succeededFuture(items)
            result.map { items }.compose {
                if (name(topic) in broken) {
                    active.removeAll(items)
                    Future.failedFuture("unknown node")
                } else Future.succeededFuture<List<MonitoredItem>>(items)
            }
        }

        override fun unsubscribeTopics(topics: List<Topic>, items: List<MonitoredItem>): Future<Boolean> {
            active.removeAll(items)
            return Future.succeededFuture(true)
        }

        fun reconnect() = context.runOnContext {
            active.clear()
            resubscribe()
        }

        fun numberOf(name: String) = active.count { it.item == name } / 2

        override fun publishTopic(topic: Topic, value: Buffer): Future<Boolean> = Future.succeededFuture(true)
        override fun publishTopic(topic: Topic, value: TopicValue): Future<Boolean> = Future.succeededFuture(true)
        override fun readServerInfo() = JsonObject()
        override fun readHandler(message: Message<JsonObject>) {}
        override fun writeHandler(message: Message<JsonObject>) {}
        override fun browseHandler(message: Message<JsonObject>) {}
        override fun schemaHandler(message: Message<JsonObject>) {}
    }

    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val id = "driver" + System.nanoTime()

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

    private fun start(startup: List<String> = listOf(), prepare: (FakeDriver) -> Unit = {}): FakeDriver {
        val driver = FakeDriver(id, startup)
        prepare(driver)
        vertx.deployVerticle(driver).get()
        return driver
    }

    private fun send(operation: String, client: String, vararg names: String): Future<JsonObject> {
        val topics = names.map { Topic.parseTopic("opc/$id/path/Objects/$it").encodeToJson() }
        val request = JsonObject().put("ClientId", client)
        if (operation == "Subscribe") request.put("Topic", topics.single()) else request.put("Topics", JsonArray(topics))
        return vertx.eventBus().request<JsonObject>("Opc/$id/$operation", request).map { it.body() }
    }

    private fun subscribe(client: String, name: String) = send("Subscribe", client, name).get().getBoolean("Ok")
    private fun unsubscribe(client: String, vararg names: String) = send("Unsubscribe", client, *names).get().getBoolean("Ok")

    private fun messages(level: Level, text: String) = ComponentLogger.getMessages("FakeDriver", id, 0)
        .filter { it.level == level }.map { it.message }.filter { it.contains(text) }

    @Test
    fun `a client after a failed one gets its own result`() {
        val driver = start { it.broken.add("a") }
        val reply = send("Subscribe", "first", "a").get()
        assertFalse(reply.getBoolean("Ok"))
        assertEquals("unknown node", reply.getString("Error"))
        assertFalse(subscribe("second", "a"))
        driver.broken.clear()
        assertTrue(subscribe("third", "a"))
        assertTrue(subscribe("fourth", "a"))
        assertEquals(listOf("a", "a", "a"), driver.requests)
        assertEquals(1, driver.numberOf("a"))

        // The first two are not registered
        assertTrue(unsubscribe("third", "a"))
        assertEquals(1, driver.numberOf("a"))
        assertTrue(unsubscribe("fourth", "a"))
        assertEquals(0, driver.numberOf("a"))
    }

    @Test
    fun `the driver does not try again for clients that got an error`() {
        val driver = start { it.broken.add("a") }
        assertFalse(subscribe("first", "a"))
        Thread.sleep(150)
        driver.reconnect()
        Thread.sleep(50)
        assertEquals(1, driver.requests.size)
    }

    @Test
    fun `clients wait for a pending request and get the same answer`() {
        val pending = Promise.promise<List<MonitoredItem>>()
        val driver = start { it.held["a"] = pending }
        val answers = listOf("first", "second", "first").map { send("Subscribe", it, "a") }
        waitFor("request") { driver.requests.size == 1 }
        Thread.sleep(50)
        assertTrue(answers.none { it.isComplete })
        pending.complete(listOf())
        assertTrue(answers.all { it.get().getBoolean("Ok") })
        assertEquals(1, driver.requests.size)

        val failing = Promise.promise<List<MonitoredItem>>()
        driver.held["b"] = failing
        val errors = listOf("first", "second").map { send("Subscribe", it, "b") }
        waitFor("request") { driver.requests.size == 2 }
        Thread.sleep(50)
        failing.fail("no answer")
        assertTrue(errors.all { it.get().getString("Error") == "no answer" })
        assertEquals(2, driver.requests.size)
    }

    @Test
    fun `unsubscribing while the request is pending leaves nothing behind`() {
        val pending = Promise.promise<List<MonitoredItem>>()
        val driver = start { it.held["a"] = pending }
        val answer = send("Subscribe", "first", "a")
        waitFor("request") { driver.requests.size == 1 }
        assertTrue(unsubscribe("first", "a"))
        assertFalse(answer.get().getBoolean("Ok"))
        pending.complete(listOf())
        waitFor("cleanup") { driver.numberOf("a") == 0 }
        driver.reconnect()
        Thread.sleep(50)
        assertEquals(1, driver.requests.size)
    }

    @Test
    fun `unsubscribing while the request is pending does not break others`() {
        val pending = Promise.promise<List<MonitoredItem>>()
        val driver = start { it.held["a"] = pending }
        send("Subscribe", "first", "a")
        val second = send("Subscribe", "second", "a")
        waitFor("request") { driver.requests.size == 1 }
        assertTrue(unsubscribe("first", "a"))
        val again = send("Subscribe", "first", "a")
        assertTrue(unsubscribe("first", "a"))
        pending.complete(listOf())
        assertTrue(second.get().getBoolean("Ok"))
        assertFalse(again.get().getBoolean("Ok"))
        assertEquals(1, driver.numberOf("a"))
        assertTrue(unsubscribe("second", "a"))
        assertEquals(0, driver.numberOf("a"))
    }

    @Test
    fun `topics of a failed resubscribe are tried again, also over several reconnects`() {
        val driver = start()
        listOf("a", "b").forEach { assertTrue(subscribe("client", it)) }
        driver.broken.add("a")
        repeat(3) {
            driver.requests.clear()
            driver.reconnect()
            waitFor("retries") { driver.requests.count { it == "a" } >= 4 }
            assertEquals(1, driver.requests.count { it == "b" })
            assertEquals(1, driver.numberOf("b"))
        }
        driver.broken.clear()
        waitFor("topic") { driver.numberOf("a") == 1 }
        val requests = driver.requests.size
        Thread.sleep(150)
        assertEquals(requests, driver.requests.size)
        assertEquals(1, messages(Level.WARNING, "Can't subscribe").size)
        assertTrue(messages(Level.WARNING, "Can't subscribe").single().contains("/a] (unknown node)"))
        assertEquals(1, messages(Level.INFO, "works again").size)
    }

    @Test
    fun `the retries end when the last client is gone`() {
        val driver = start()
        assertTrue(subscribe("client", "a"))
        driver.broken.add("a")
        driver.reconnect()
        waitFor("retries") { driver.requests.size >= 4 }
        assertTrue(unsubscribe("client", "a"))
        val requests = driver.requests.size
        Thread.sleep(150)
        assertEquals(requests, driver.requests.size)
        assertEquals(0, driver.active.size)
    }

    @Test
    fun `a new client during the retries gets the real result and never causes a second subscription`() {
        val driver = start()
        assertTrue(subscribe("client", "a"))
        driver.broken.add("a")
        driver.reconnect()
        waitFor("retries") { driver.requests.size >= 3 }
        assertFalse(subscribe("new", "a"))
        driver.broken.clear()
        assertTrue(subscribe("new", "a"))
        Thread.sleep(150)
        assertEquals(1, driver.numberOf("a"))
        assertTrue(unsubscribe("new", "a"))
        assertEquals(1, driver.numberOf("a"))
        assertTrue(unsubscribe("client", "a"))
        assertEquals(0, driver.numberOf("a"))
    }

    @Test
    fun `a result of the old connection is ignored`() {
        val old = Promise.promise<List<MonitoredItem>>()
        val driver = start { it.held["a"] = old }
        val answer = send("Subscribe", "client", "a")
        waitFor("request") { driver.requests.size == 1 }
        driver.held.clear()
        driver.reconnect()
        assertTrue(answer.get().getBoolean("Ok"))
        old.fail("connection closed")
        Thread.sleep(100)
        assertEquals(2, driver.requests.size)
        assertEquals(1, driver.numberOf("a"))
        assertTrue(subscribe("second", "a"))
        assertEquals(2, driver.requests.size)
    }

    @Test
    fun `unsubscribed topics do not come back after a reconnect`() {
        val driver = start()
        listOf("a", "b").forEach { assertTrue(subscribe("client", it)) }
        assertTrue(subscribe("other", "b"))
        assertTrue(unsubscribe("client", "a", "b"))
        assertEquals(1, driver.active.size / 2)
        driver.requests.clear()
        driver.reconnect()
        waitFor("resubscribe") { driver.requests.isNotEmpty() }
        assertEquals(listOf("b"), driver.requests)
    }

    @Test
    fun `topics of the configuration are tried again until they work`() {
        val driver = start(listOf("path/Objects/a", "path/Objects/b")) { it.broken.add("a") }
        waitFor("retries") { driver.requests.size >= 4 }
        assertEquals(1, driver.requests.count { it == "b" })
        assertFalse(subscribe("client", "a"))
        driver.broken.clear()
        waitFor("topic") { driver.numberOf("a") == 1 }
        waitFor("message") { messages(Level.INFO, "works again").isNotEmpty() } // comes a bit later
        assertEquals(1, messages(Level.WARNING, "Can't subscribe").size)
        assertEquals(1, messages(Level.INFO, "works again").size)
    }

    @Test
    fun `a stopped driver does not try again`() {
        val driver = FakeDriver(id, listOf("path/Objects/a")).also { it.broken.add("a") }
        val deployment = vertx.deployVerticle(driver).get()
        waitFor("retries") { driver.requests.size >= 3 }
        vertx.undeploy(deployment).get()
        val requests = driver.requests.size
        Thread.sleep(150)
        assertEquals(requests, driver.requests.size)
    }

    @Test
    fun `thousands of failed topics need one message`() {
        val driver = start()
        val names = (1..2000).map { "n$it" }
        assertTrue(names.map { send("Subscribe", "client", it) }.all { it.get().getBoolean("Ok") })
        driver.broken.addAll(names)
        driver.reconnect()
        waitFor("retries") { driver.requests.size >= 8000 }
        driver.broken.clear()
        waitFor("topics") { names.size * 2 == driver.active.size }
        waitFor("message") { messages(Level.INFO, "works again").isNotEmpty() }
        assertEquals(1, messages(Level.WARNING, "Can't subscribe").size)
        assertTrue(messages(Level.WARNING, "Can't subscribe").single().endsWith("and [1990] more"))
        assertEquals(1, messages(Level.INFO, "works again").size)
    }
}
