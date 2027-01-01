package at.rocworks.gateway.core.opcua

import at.rocworks.gateway.core.service.ConnectionStatus.State
import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.service.ComponentLogger
import at.rocworks.gateway.core.service.SubscribeRetry
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.eclipse.milo.opcua.stack.core.NodeIds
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

    private lateinit var driver: OpcUaDriver

    private fun start(vararg startup: String, browseProperties: Boolean? = null): String = deploy(*startup, browseProperties = browseProperties).get()

    private fun deploy(vararg startup: String, browseProperties: Boolean? = null): Future<String> {
        driver = OpcUaDriver(
            JsonObject().put("Id", id).put("EndpointUrl", "opc.tcp://127.0.0.1:$port")
                .put("RequestTimeout", 2000).put("SubscriptionSamplingInterval", 50.0)
                .put("SubscribeOnStartup", JsonArray(startup.toList()))
                .also { config -> browseProperties?.let { config.put("BrowseProperties", it) } }
        )
        driver.subscribeRetry = SubscribeRetry(100, 200)
        return vertx.deployVerticle(driver)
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

    /** Subscribes the path below Objects/Test, waits for its values and returns their names below Objects/Test */
    private fun namesOf(path: String): List<String> {
        val names = CopyOnWriteArrayList<String>()
        val address = "Opc/$id/path/Objects/Test/$path"
        val consumer = vertx.eventBus().consumer<DataPoint>(address) { names.add(it.body().topic.getBrowsePathOrNode().toString()) }
        val before = server.monitoredItems()
        val reply = send("Subscribe", "path/Objects/Test/$path", "client")
        if (reply.getBoolean("Ok")) {
            val expected = server.monitoredItems() - before
            waitFor("values of $path") { names.size >= expected }
            assertTrue(unsubscribe("path/Objects/Test/$path"))
            assertEquals(expected, names.size) { "$names" }
        } else {
            assertEquals("No nodes found", reply.getString("Error"))
        }
        consumer.unregister().get()
        return names.map { it.removePrefix("Objects/Test/") }.sorted()
    }

    /** L1 with the variable L2, which has the variable L3, and an object with variables */
    private fun addTree() {
        server.add("L1", 1)
        server.add("L2", 2, parent = "L1")
        server.add("L3", 3, parent = "L2")
        server.add("EURange", 4, id = "L1.EURange", parent = "L1", reference = NodeIds.HasProperty)
        server.add("Plain", 5)
        server.addFolder("Folder")
        server.add("Speed", 6, parent = "Folder")
        server.addFolder("Folder", id = "Folder.Folder", parent = "Folder")
        server.add("Folder", 7, id = "Folder.Folder.Folder", parent = "Folder.Folder")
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

    @Test
    fun `wildcards deliver variables with children`() {
        addTree()
        start()
        assertEquals(listOf("L1", "Plain"), namesOf("+"))
        assertEquals(listOf("Folder/Folder/Folder", "Folder/Speed", "L1", "L1/L2", "L1/L2/L3", "Plain"), namesOf("#"))
        assertEquals(listOf("Folder/Speed", "L1/L2"), namesOf("+/+"))
        assertEquals(listOf("Folder/Folder/Folder", "L1/L2/L3"), namesOf("+/+/#"))
        assertEquals(listOf("L1/L2"), namesOf("L1/+"))
        assertEquals(listOf("L1/L2/L3"), namesOf("+/L2/L3"))
    }

    @Test
    fun `a name matches exactly one level`() {
        addTree()
        start()
        assertEquals(listOf("L1"), namesOf("L1"))
        assertEquals(listOf("L1/L2"), namesOf("+/L2"))
        assertEquals(listOf("Folder/Folder/Folder"), namesOf("Folder/Folder/Folder"))
        listOf("Folder", "Folder/Folder", "Plain/Missing", "+/Missing", "Plain/+", "Plain/#").forEach {
            assertEquals(emptyList<String>(), namesOf(it)) { it }
        }
    }

    @Test
    fun `properties are only delivered by name`() {
        addTree()
        server.add("Unit", 8, parent = "L1.EURange")
        start()
        assertEquals(listOf("L1/EURange"), namesOf("L1/EURange"))
        assertEquals(listOf("L1/EURange"), namesOf("+/EURange"))
        assertEquals(listOf("L1/EURange/Unit"), namesOf("L1/EURange/#"))
        assertEquals(listOf("L1/L2", "L1/L2/L3"), namesOf("L1/#"))
    }

    @Test
    fun `wildcards deliver properties with BrowseProperties`() {
        addTree()
        start(browseProperties = true)
        assertEquals(listOf("L1/EURange", "L1/L2"), namesOf("L1/+"))
        assertEquals(listOf("L1/EURange", "L1/L2", "L1/L2/L3"), namesOf("L1/#"))
    }

    @Test
    fun `a wildcard browses every node once and the last level of + not at all`() {
        addTree()
        server.addReference("L1", "Plain")
        start()
        server.browsed.clear()
        namesOf("+")
        assertEquals(listOf("Test"), server.browsed)
        server.browsed.clear()
        assertEquals(listOf("Folder/Folder/Folder", "Folder/Speed", "L1", "L1/L2", "L1/L2/L3", "L1/Plain", "Plain"), namesOf("#"))
        assertEquals(listOf("Folder", "Folder.Folder", "Folder.Folder.Folder", "L1", "L2", "L3", "Plain", "Speed", "Test"), server.browsed.sorted())
    }

    @Test
    fun `a node is delivered once for each of its names and loops end`() {
        server.addFolder("A")
        server.addFolder("B")
        server.add("x", 1, parent = "A")
        server.addReference("A", "x") // a second reference with another type
        server.addReference("B", "x")
        server.addReference("x", "x")
        server.addReference("A", "B")
        server.addReference("B", "A")
        server.addReference("x", "Test")
        start()
        assertEquals(listOf("A/B/x", "A/x", "B/A/x", "B/x"), namesOf("#"))
        assertEquals(listOf("A/x", "B/x"), namesOf("+/+"))
        assertEquals(listOf("A/B/A/x"), namesOf("A/B/A/x"))
        assertEquals(setOf("Test", "A", "B", "x"), server.browsed.toSet())
    }

    @Test
    fun `many cross references do not block`() {
        val levels = 40
        for (level in 1..levels) for (side in listOf("a", "b")) {
            server.addFolder("$side$level", parent = if (level == 1) "Test" else "a${level - 1}")
            if (level > 1) server.addReference("b${level - 1}", "$side$level")
        }
        server.add("x", 1, parent = "b$levels")
        start()
        server.browsed.clear()
        assertTrue(subscribe("path/Objects/Test/#"))
        assertTrue(server.monitoredItems() > 0)
        assertEquals(server.browsed.toSet().size, server.browsed.size)
        assertEquals(1, messages(Level.WARNING, "on too many different paths").size)
        assertFalse(subscribe("path/Objects/Test/" + "+/".repeat(levels) + "Missing"))
        val schema = vertx.eventBus().request<JsonArray>("Opc/$id/Schema", JsonObject().put("NodeId", "ns=2;s=Test")).get().body()
        assertEquals(2, schema.getJsonObject(0).getJsonArray("Nodes").size())
    }

    private fun schemaSize(): Int {
        fun count(nodes: JsonArray): Int = nodes.sumOf { node -> 1 + ((node as JsonObject).getJsonArray("Nodes")?.let { count(it) } ?: 0) }
        return count(vertx.eventBus().request<JsonArray>("Opc/$id/Schema", JsonObject().put("NodeId", "ns=2;s=Test")).get().body())
    }

    @Test
    fun `the schema stays small when all nodes reference each other`() {
        val names = (1..20).map { "f$it" }
        names.forEach { server.addFolder(it) }
        names.forEach { parent -> names.filter { it != parent }.forEach { server.addReference(parent, it) } }
        start()
        val size = schemaSize()
        assertTrue(size in 100_000..101_000) { "$size" }
        assertEquals(1, messages(Level.WARNING, "on too many different paths").size)
    }

    @Test
    fun `all names are used when many nodes have several names`() {
        val views = 10
        val nodes = 12_000
        server.addFolder("Line", parent = "Test")
        (1..nodes).forEach { server.addFolder("n$it", parent = "Line") }
        (1..views).forEach {
            server.addFolder("v$it")
            server.addReference("v$it", "Line")
        }
        start()
        val names = (views + 1) * (1 + nodes) + views
        assertEquals(names, schemaSize() - 1) // without the entry of the start node
        subscribe("path/Objects/Test/#")
        assertEquals(0, messages(Level.WARNING, "on too many different paths").size)
    }

    @Test
    fun `unusual paths are no exception`() {
        addTree()
        server.add("a/b", 9)
        start()
        assertEquals(listOf("a/b"), namesOf("a\\/b"))
        listOf("", "/L1", "L1/", "L1//L2").forEach { assertEquals(emptyList<String>(), namesOf(it)) { it } }
        assertEquals("No nodes found", send("Subscribe", "path/Objects\\/Test", "client").getString("Error"))
        assertEquals("No nodes found", send("Subscribe", "path/Missing/#", "client").getString("Error"))
        assertEquals(listOf("L1/L2", "L1/L2/L3"), namesOf("L1/#/L3"))
        assertEquals(1, messages(Level.WARNING, "Everything after # is ignored").size)
    }

    @Test
    fun `browsing for GraphQL ends when there are loops`() {
        server.addFolder("A")
        server.add("x", 1, parent = "A")
        server.addReference("x", "A")
        start()
        fun names(nodes: JsonArray): List<Any> = nodes.filterIsInstance<JsonObject>()
            .map { node -> listOf(node.getString("BrowsePath"), node.getJsonArray("Nodes")?.let { names(it) }) }

        val schema = vertx.eventBus().request<JsonArray>("Opc/$id/Schema", JsonObject().put("NodeId", "ns=2;s=Test")).get().body()
        val loop = listOf("A/x/A", emptyList<Any>())
        assertEquals(listOf(listOf("A", listOf(listOf("A/x", listOf(loop))))), names(schema.getJsonObject(0).getJsonArray("Nodes")))

        fun browse(reverse: Boolean) = vertx.eventBus()
            .request<JsonObject>("Opc/$id/Browse", JsonObject().put("NodeId", "ns=2;s=A").put("Reverse", reverse)).get().body().getJsonArray("Result")
        assertEquals(listOf(listOf("x", null)), names(browse(false)))
        assertTrue(browse(true).encode().contains("Objects"))
    }

    @Test
    fun `the connection state follows the server`() {
        server.add("a", 1)
        server.close()
        val deployment = deploy()
        waitFor("error") { driver.connectionStatus.current.lastError != null }
        assertEquals(State.Disconnected, driver.connectionStatus.current.state)
        server = TestOpcUaServer(port)
        server.add("a", 1)
        server.start()
        deployment.get()
        assertTrue(driver.connectionStatus.isConnected)
        assertTrue(subscribe("node/ns=2;s=a"))
        assertEquals(1, driver.metrics.subscribedTopics!!())
        waitFor("value") { driver.metrics.valuesIn.get() == 1L }
        repeat(2) {
            val before = driver.connectionStatus.current.since
            val received = driver.metrics.valuesIn.get()
            server.close()
            waitFor("connection loss") { driver.connectionStatus.current.state == State.Disconnected }
            assertTrue(driver.connectionStatus.current.lastErrorTime!! > before)
            restartServer { server.add("a", 1) }
            waitFor("connection") { driver.connectionStatus.isConnected }
            waitFor("subscription") { driver.metrics.valuesIn.get() > received }
        }
        val failures = driver.metrics.subscriptionFailures.get() // attempts during a restart can fail too
        assertFalse(subscribe("node/ns=2;s=missing"))
        assertEquals(failures + 1, driver.metrics.subscriptionFailures.get())
        assertTrue(unsubscribe("node/ns=2;s=a"))
        assertEquals(0, driver.metrics.subscribedTopics!!())
        vertx.undeploy(driver.deploymentID()).get()
        assertEquals(State.Stopped, driver.connectionStatus.current.state)
    }

}
