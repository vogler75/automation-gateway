package at.rocworks.gateway.core.graphql

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.mqtt.MqttDriver
import at.rocworks.gateway.core.opcua.OpcUaDriver
import at.rocworks.gateway.core.opcua.TestOpcUaServer
import at.rocworks.gateway.core.opcua.loadTestKeyStore
import at.rocworks.gateway.core.service.ComponentLogger
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.mqtt.MqttServer
import org.eclipse.milo.opcua.stack.core.NodeIds
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.ConnectException
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

/** Every query gets an answer with the reason, also when the driver can't do what it asks for. */
class GraphQLFailureTest {
    companion object {
        @TempDir
        @JvmStatic
        lateinit var directory: Path

        @BeforeAll
        @JvmStatic
        fun loadKeyStore() = loadTestKeyStore(directory)
    }

    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val http = HttpClient.newHttpClient()
    private val httpPort = freePort()
    private val id = "line" + System.nanoTime()
    private var server: TestOpcUaServer? = null

    @AfterEach
    fun close() {
        vertx.close().get()
        http.close()
        server?.close()
    }

    private fun freePort() = ServerSocket(0).use { it.localPort }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS)

    private fun startGraphQL(config: JsonObject = JsonObject()) =
        vertx.deployVerticle(GraphQLServer(JsonObject().put("Id", id).put("Host", "127.0.0.1").put("Port", httpPort).put("AuthEnabled", false).mergeIn(config))).get()

    private fun startOpcUa(port: Int = freePort()): TestOpcUaServer {
        val server = startOpcUaServer(port)
        deployOpcUa(port).get()
        startGraphQL()
        return server
    }

    private fun deployOpcUa(port: Int) =
        vertx.deployVerticle(OpcUaDriver(JsonObject().put("Id", id).put("EndpointUrl", "opc.tcp://127.0.0.1:$port").put("RequestTimeout", 500)))

    private fun startOpcUaServer(port: Int): TestOpcUaServer {
        val server = TestOpcUaServer(port).also { server = it }
        server.addTyped("number", NodeIds.Int32, 5)
        server.addTyped("time", NodeIds.DateTime, DateTime(Instant.parse("2026-01-31T12:00:00Z")))
        server.addTyped("list", NodeIds.UInt32, arrayOf(uint(1), uint(2)), valueRank = 1)
        return server.start()
    }

    private fun startMqtt(): MqttServer {
        val broker = MqttServer.create(vertx).endpointHandler { it.accept(false) }.exceptionHandler { }.listen(0, "127.0.0.1").get()
        val config = JsonObject().put("Id", id).put("Host", "127.0.0.1").put("Port", broker.actualPort()).put("Format", "Raw").put("ReconnectInterval", 50)
        vertx.deployVerticle(MqttDriver(config)).get()
        startGraphQL()
        return broker
    }

    private fun query(text: String): JsonObject {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$httpPort/graphql")).header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(20))
            .POST(HttpRequest.BodyPublishers.ofString(JsonObject().put("query", text).encode()))
        return JsonObject(http.send(request.build(), HttpResponse.BodyHandlers.ofString()).body())
    }

    private fun errors(response: JsonObject) = response.getJsonArray("errors", JsonArray()).map { it as JsonObject }
        .map { Pair(it.getJsonArray("path").list, it.getString("message")) }

    private fun assertFails(field: String, text: String) {
        val response = query(text)
        assertEquals(JsonObject().putNull(field), response.getJsonObject("data")) { "$response" }
        assertEquals(listOf(listOf(field)), errors(response).map { it.first })
        assertTrue(errors(response).single().second.isNotBlank())
    }

    @Test
    fun `OPC UA values of all types are returned and an invalid node is an error`() {
        startOpcUa()
        val response = query("""{ NodeValues(System: "$id", NodeIds: ["ns=2;s=number", "x", "ns=2;s=time", "ns=2;s=list", "ns=2;s=missing"]) { Value StatusCode } }""")
        val values = response.getJsonObject("data").getJsonArray("NodeValues").map { it as JsonObject? }
        assertEquals(listOf("5", null, "2026-01-31T12:00:00Z", "[1,2]", ""), values.map { it?.getString("Value") })
        assertEquals("Bad_NodeIdUnknown", values.last()!!.getString("StatusCode"))
        assertEquals(listOf(Pair(listOf("NodeValues", 1), "Read of [x] failed: Invalid node id")), errors(response))
        assertFails("NodeValue", """{ NodeValue(System: "$id", NodeId: "x") { Value } }""")
        assertFails("BrowseNode", """{ BrowseNode(System: "$id", NodeId: "x") { NodeId } }""")
        assertFails("FindNodes", """{ FindNodes(System: "$id", NodeId: "x") { NodeId } }""")
    }

    @Test
    fun `a node that can't be browsed is an error`() {
        val server = startOpcUa()
        listOf("BrowseNode", "FindNodes").forEach {
            val missing = query("""{ $it(System: "$id", NodeId: "ns=2;s=missing") { NodeId } }""")
            assertEquals(JsonObject().putNull(it), missing.getJsonObject("data"))
            assertEquals(listOf(Pair(listOf(it), "Browse of [ns=2;s=missing] failed: Bad_NodeIdUnknown")), errors(missing))
            val empty = query("""{ $it(System: "$id", NodeId: "ns=2;s=number") { NodeId } }""")
            assertEquals(JsonObject().put("data", JsonObject().put(it, JsonArray())), empty)
        }

        val search = """{ FindNodes(System: "$id", Filter: "Test|number") { BrowseName } }"""
        val names = JsonObject("""{"FindNodes":[{"BrowseName":"Test"},{"BrowseName":"number"}]}""")
        assertEquals(JsonObject().put("data", names), query(search))
        server.addFolder("secret")
        server.hidden = "secret"
        val incomplete = query(search)
        assertEquals(names, incomplete.getJsonObject("data"))
        assertTrue(errors(incomplete).single().second.startsWith("Browse of [ns=2;s=secret] failed: Bad_"))
    }

    @Test
    fun `the full path of a node`() {
        startOpcUa()
        val response = query("""{ BrowseNode(System: "$id", NodeId: "ns=2;s=Test", Filter: "number") { BrowsePath(Full: true) } }""")
        assertEquals(JsonObject("""{"data":{"BrowseNode":[{"BrowsePath":"Root/Objects/Test/number"}]}}"""), response)
    }

    @Test
    fun `queries are answered while the OPC UA server is gone`() {
        startOpcUa().close()
        server = null
        assertFails("NodeValue", """{ NodeValue(System: "$id", NodeId: "ns=2;s=number") { Value } }""")
        assertFails("NodeValues", """{ NodeValues(System: "$id", NodeIds: ["ns=2;s=number"]) { Value } }""")
        assertFails("ServerInfo", """{ ServerInfo(System: "$id") { BuildInfo } }""")
        assertFails("BrowseNode", """{ BrowseNode(System: "$id") { NodeId } }""")
        assertFails("FindNodes", """{ FindNodes(System: "$id") { NodeId } }""")
    }

    @Test
    fun `a browse doesn't hold up a read while the OPC UA server is gone`() {
        startOpcUa().close()
        server = null
        val start = System.nanoTime()
        val browse = vertx.eventBus().request<JsonObject>("Opc/$id/Browse", JsonObject().put("NodeId", "i=85"))
        assertFails("NodeValue", """{ NodeValue(System: "$id", NodeId: "ns=2;s=number") { Value } }""")
        assertFalse(browse.get().body().getBoolean("Ok"))
        assertTrue(System.nanoTime() - start < 3_000_000_000) { "The answers took too long" }
    }

    @Test
    fun `MQTT drivers answer what they don't support`() {
        startMqtt()
        assertFails("NodeValue", """{ NodeValue(Type: Mqtt, System: "$id", NodeId: "a") { Value } }""")
        assertFails("NodeValues", """{ NodeValues(Type: Mqtt, System: "$id", NodeIds: ["a"]) { Value } }""")
        assertFails("BrowseNode", """{ BrowseNode(Type: Mqtt, System: "$id", NodeId: "a") { NodeId } }""")
        listOf("ServerInfo", "Schema").forEach {
            val reply = vertx.eventBus().request<JsonObject>("Mqtt/$id/$it", JsonObject()).get().body()
            assertFalse(reply.getBoolean("Ok"))
            assertTrue(reply.getString("Error").isNotBlank())
        }
    }

    @Test
    fun `MQTT writes report the real result`() {
        val broker = startMqtt()
        fun write(path: String) = query("""mutation { NodeValue(Type: Mqtt, System: "$id", NodeId: "$path", Value: "1") }""")
        assertEquals(JsonObject("""{"data":{"NodeValue":true}}"""), write("a"))
        assertEquals(JsonObject("""{"NodeValue":false}"""), write("a#").getJsonObject("data"))
        val batch = query("""mutation { NodeValues(Type: Mqtt, System: "$id", NodeIds: ["a", "a#", "b"], Values: ["1", "2", "3"]) }""")
        assertEquals(JsonObject("""{"NodeValues":[true,false,true]}"""), batch.getJsonObject("data"))
        assertEquals(listOf(listOf("NodeValues", 1)), errors(batch).map { it.first })

        broker.close().get()
        val end = System.nanoTime() + 10_000_000_000
        while (write("a").getJsonObject("data").getBoolean("NodeValue")) assertTrue(System.nanoTime() < end)
        assertEquals("Write to [a] failed: not connected", errors(write("a")).single().second)
    }

    private fun get(path: String): HttpResponse<String> =
        http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$httpPort$path")).build(), HttpResponse.BodyHandlers.ofString())

    private fun schemas(rootNode: String) =
        JsonObject().put("Schemas", JsonArray().add(JsonObject().put("System", id).put("RootNodes", JsonArray().add(rootNode))))

    @Test
    fun `the HTTP service doesn't wait for the drivers of its schemas`() {
        startGraphQL(schemas("ns=2;s=Test"))
        listOf("/healthz", "/ready", "/metrics").forEach { assertEquals(200, get(it).statusCode()) { it } }
        assertEquals("The GraphQL schema is not ready yet", query("{ __typename }").getString("error"))

        val port = freePort()
        startOpcUaServer(port)
        deployOpcUa(port).get()
        val end = System.nanoTime() + 20_000_000_000
        while (query("{ __typename }").containsKey("error")) assertTrue(System.nanoTime() < end).also { Thread.sleep(20) }
        assertEquals(JsonObject("""{"data":{"Systems":{"$id":{"number":{"Value":{"Value":"5"}}}}}}"""), query("{ Systems { $id { number { Value { Value } } } } }"))
        assertEquals(200, get("/healthz").statusCode())
    }

    @Test
    fun `the HTTP service works without a valid schema`() {
        val deployment = startGraphQL(schemas("ns=2;s=missing"))
        val port = freePort()
        startOpcUaServer(port)
        deployOpcUa(port).get()
        val end = System.nanoTime() + 20_000_000_000
        while (ComponentLogger.getMessages("GraphQLServer", id, 0).none { it.message.startsWith("The GraphQL schema can't be built") }) {
            assertTrue(System.nanoTime() < end)
            Thread.sleep(20)
        }
        assertEquals(503, get("/graphql").statusCode())
        assertEquals(200, get("/healthz").statusCode())
        vertx.undeploy(deployment).get()
        assertThrows(ConnectException::class.java) { get("/healthz") }
    }

    @Test
    fun `an unknown system is an error`() {
        startGraphQL()
        val response = query("""{ NodeValue(Type: Plc, System: "unknown", NodeId: "a") { Value } }""")
        assertEquals("The driver [Plc/unknown] does not exist or was not connected yet", errors(response).single().second)
        assertFails("NodeValues", """{ NodeValues(Type: Plc, System: "unknown", NodeIds: ["a"]) { Value } }""")
        assertFails("ServerInfo", """{ ServerInfo(System: "unknown") { BuildInfo } }""")
    }

    @Test
    fun `a value can always be sent as JSON`() {
        val time = Instant.parse("2026-01-31T12:00:00Z")
        val values = listOf(
            null, true, 1.toShort(), 2.5, "a", uint(7), DateTime(time).javaDate, Duration.ofSeconds(5), intArrayOf(1, 2), arrayOf("a", null),
            listOf(Duration.ofSeconds(1)), emptyList<Any>(), byteArrayOf(1)
        )
        val json = values.map { TopicValue(it).withJsonValue().encodeToJson().copy() }.map { JsonObject(it.encode()).getValue("value") }
        assertEquals(listOf(null, true, 1, 2.5, "a", 7, "$time", "PT5S", JsonArray("[1,2]"), JsonArray("""["a",null]"""), JsonArray("""["PT1S"]"""), JsonArray(), "AQ"), json)
    }
}
