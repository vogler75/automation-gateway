package at.rocworks.gateway.core.opcua

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.service.ComponentLogger
import at.rocworks.gateway.core.service.SubscribeRetry
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.ServerSocket
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.logging.Level

/** Runs the driver against a real OPC UA server. */
class OpcUaDriverTest {
    companion object {
        @TempDir
        @JvmStatic
        lateinit var directory: Path

        @BeforeAll
        @JvmStatic
        fun loadKeyStore() {
            KeyStoreLoader.keyStoreLoader = KeyStoreLoader().load(directory)
        }
    }

    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val port = ServerSocket(0).use { it.localPort }
    private val id = "opc" + System.nanoTime()
    private var server = TestOpcUaServer(port).start()

    @AfterEach
    fun close() {
        vertx.close().get()
        server.close()
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS)

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: $what" }
            Thread.sleep(10)
        }
    }

    private fun start(vararg startup: String): String {
        val driver = OpcUaDriver(
            JsonObject().put("Id", id).put("EndpointUrl", "opc.tcp://127.0.0.1:$port")
                .put("RequestTimeout", 2000).put("SubscriptionSamplingInterval", 50.0)
                .put("SubscribeOnStartup", JsonArray(startup.toList()))
        )
        driver.subscribeRetry = SubscribeRetry(100, 200)
        return vertx.deployVerticle(driver).get()
    }

    private fun send(operation: String, address: String, client: String): JsonObject {
        val topic = Topic.parseTopic("Opc/$id/$address")
        val request = JsonObject().put("ClientId", client).put("Topic", topic.encodeToJson())
        return vertx.eventBus().request<JsonObject>("Opc/$id/$operation", request).get().body()
    }

    private fun subscribe(address: String, client: String = "client") = send("Subscribe", address, client).getBoolean("Ok")
    private fun unsubscribe(address: String, client: String = "client") = send("Unsubscribe", address, client).getBoolean("Ok")

    private fun collect(address: String): List<Any?> {
        val values = CopyOnWriteArrayList<Any?>()
        vertx.eventBus().consumer<DataPoint>("Opc/$id/$address") { values.add(it.body().value.value) }
        return values
    }

    private fun restartServer(prepare: () -> Unit) {
        server.close()
        server = TestOpcUaServer(port)
        prepare()
        server.start()
    }

    private fun messages(level: Level, text: String) = ComponentLogger.getMessages("OpcUaDriver", id, 0)
        .filter { it.level == level }.map { it.message }.filter { it.contains(text) }

    @Test
    fun `a node that appears later can be subscribed`() {
        start()
        val values = collect("node/ns=2;s=a")
        val reply = send("Subscribe", "node/ns=2;s=a", "first")
        assertFalse(reply.getBoolean("Ok"))
        assertEquals("Bad_NodeIdUnknown", reply.getString("Error"))
        assertFalse(subscribe("node/ns=2;s=a", "second"))
        server.add("a", 1)
        assertTrue(subscribe("node/ns=2;s=a", "second"))
        waitFor("value") { values == listOf(1) }
        assertEquals(1, server.monitoredItems())
        assertTrue(unsubscribe("node/ns=2;s=a", "second"))
        assertEquals(0, server.monitoredItems())
    }

    @Test
    fun `a path is browsed again after a failure`() {
        start()
        val values = collect("path/Objects/Test/+")
        assertEquals("No nodes found", send("Subscribe", "path/Objects/Test/+", "client").getString("Error"))
        server.add("a", 1)
        assertTrue(subscribe("path/Objects/Test/+"))
        waitFor("value") { values == listOf(1) }
    }

    @Test
    fun `an invalid node id does not fail the others`() {
        server.add("a", 1)
        val values = collect("node/ns=2;s=a")
        start("node/nonsense", "node/ns=2;s=a", "node/ns=2;s=missing", "path/Objects/Missing/#")
        waitFor("value") { values == listOf(1) }
        waitFor("message") { messages(Level.WARNING, "Can't subscribe").isNotEmpty() }
        val message = messages(Level.WARNING, "Can't subscribe").single()
        listOf("node/nonsense] (Invalid node id)", "s=missing] (Bad_NodeIdUnknown)", "Missing/#] (No nodes found)").forEach {
            assertTrue(message.contains(it)) { message }
        }
        server.add("missing", 2)
        waitFor("retry") { server.monitoredItems() == 2 }
        waitFor("message") { messages(Level.INFO, "works again").size == 1 }
        assertEquals(1, messages(Level.WARNING, "Can't subscribe").size)
    }

    @Test
    fun `missing topics come back after several reconnects`() {
        server.add("a", 1)
        server.add("b", 1)
        start()
        val values = listOf("node/ns=2;s=a", "node/ns=2;s=b", "path/Objects/Test/a").associateWith { collect(it) }
        values.keys.forEach { assertTrue(subscribe(it)) }
        waitFor("values") { values.values.all { it.lastOrNull() == 1 } }

        repeat(2) { round -> // the first node is missing for a while
            restartServer { server.add("b", 10 + round) }
            waitFor("value of the other node") { values.getValue("node/ns=2;s=b").last() == 10 + round }
            waitFor("message") { messages(Level.WARNING, "Can't subscribe").isNotEmpty() }
        }
        server.add("a", 20)
        waitFor("values") { listOf("node/ns=2;s=a", "path/Objects/Test/a").all { values.getValue(it).last() == 20 } }
        assertEquals(3, server.monitoredItems())
        server.set("a", 21)
        waitFor("values") { listOf("node/ns=2;s=a", "path/Objects/Test/a").all { values.getValue(it).last() == 21 } }
        Thread.sleep(200)
        assertTrue(values.values.all { list -> list.count { it == 21 } <= 1 }) { "$values" }
    }

    @Test
    fun `an unsubscribed path does not come back after a reconnect`() {
        server.add("a", 1)
        server.add("b", 1)
        start()
        val values = collect("node/ns=2;s=b")
        assertTrue(subscribe("path/Objects/Test/+"))
        assertTrue(subscribe("node/ns=2;s=b"))
        assertEquals(3, server.monitoredItems())
        assertTrue(unsubscribe("path/Objects/Test/+"))
        assertEquals(1, server.monitoredItems())
        restartServer {
            server.add("a", 2)
            server.add("b", 2)
        }
        waitFor("value") { values.lastOrNull() == 2 }
        Thread.sleep(300)
        assertEquals(1, server.monitoredItems())
    }

    @Test
    fun `a path is browsed again after a reconnect`() {
        server.add("a", 1)
        start()
        val values = collect("path/Objects/Test/a")
        assertTrue(subscribe("path/Objects/Test/a"))
        waitFor("value") { values == listOf(1) }
        restartServer { // the old node id belongs to another node now
            server.add("a", 2, id = "new")
            server.add("b", 3, id = "a")
        }
        waitFor("value") { values.size > 1 }
        assertEquals(listOf<Any?>(1, 2), values)
    }

    @Test
    fun `a lost subscription is restored when the first attempts fail`() {
        server.add("a", 1)
        start()
        val values = collect("node/ns=2;s=a")
        assertTrue(subscribe("node/ns=2;s=a"))
        waitFor("value") { values == listOf(1) }
        restartServer {
            server.add("a", 2)
            server.subscriptionLimit = 0
        }
        waitFor("failed attempts") { messages(Level.SEVERE, "Cannot restore subscription").size > 1 }
        server.subscriptionLimit = 10
        waitFor("value") { values == listOf(1, 2) }
        assertEquals(1, server.monitoredItems())
    }

    @Test
    fun `a path works if at least one of its nodes works`() {
        server.add("a", 1)
        server.add("b", 2)
        server.refused = "b"
        start()
        val values = collect("path/Objects/Test/+")
        assertTrue(subscribe("path/Objects/Test/+"))
        waitFor("value") { values == listOf(1) }
        assertEquals(1, server.monitoredItems())
        val message = messages(Level.WARNING, "Failed to monitor nodes").single()
        assertTrue(message.contains("[1] [ns=2;s=b]")) { message }
        val error = send("Subscribe", "path/Objects/Test/b", "client").getString("Error")
        assertTrue(error.startsWith("No node works: [1] [ns=2;s=b]")) { error }
    }
}
