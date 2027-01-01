package at.rocworks.gateway.core.opcua

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.graphql.GraphQLServer
import at.rocworks.gateway.core.service.ComponentLogger
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.http.HttpMethod
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.eclipse.milo.opcua.sdk.client.OpcUaClient
import org.eclipse.milo.opcua.sdk.core.AccessLevel
import org.eclipse.milo.opcua.stack.core.AttributeId
import org.eclipse.milo.opcua.stack.core.NodeIds
import org.eclipse.milo.opcua.stack.core.StatusCodes
import org.eclipse.milo.opcua.stack.core.types.builtin.*
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.*
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.ServerSocket
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.logging.Level

/** Writes through the driver to a real OPC UA server. */
class OpcUaDriverWriteTest {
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
    private val port = freePort()
    private val id = "opc" + System.nanoTime()
    private var server = TestOpcUaServer(port).start()

    @AfterEach
    fun close() {
        vertx.close().get()
        server.close()
    }

    private fun freePort() = ServerSocket(0).use { it.localPort }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS)

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: $what" }
            Thread.sleep(10)
        }
    }

    private lateinit var driver: OpcUaDriver

    private fun start(withTime: Boolean = false) {
        val config = JsonObject().put("Id", id).put("EndpointUrl", "opc.tcp://127.0.0.1:$port").put("RequestTimeout", 2000)
            .put("WriteParameters", JsonObject().put("WithTime", withTime))
        driver = OpcUaDriver(config)
        vertx.deployVerticle(driver).get()
    }

    private fun request(operation: String, request: JsonObject) = vertx.eventBus().request<JsonObject>("Opc/$id/$operation", request).get().body()

    private fun topic(name: String) = JsonObject().put("Topic", Topic.parseTopic("Opc/$id/node/ns=2;s=$name").encodeToJson())
    private fun publishText(name: String, text: String) = request("Publish", topic(name).put("Buffer", Buffer.buffer(text)))
    private fun publishJson(name: String, json: String) =
        request("Publish", topic(name).put("Value", TopicValue.decodeFromJson(JsonObject(json)).encodeToJson()))
    private fun write(name: String, value: Any) = request("Write", JsonObject().put("NodeId", "ns=2;s=$name").put("Value", value))
    private fun write(names: List<String>, values: List<Any>) =
        request("Write", JsonObject().put("NodeId", JsonArray(names.map { "ns=2;s=$it" })).put("Value", JsonArray(values)))

    private fun warnings() = ComponentLogger.getMessages("OpcUaDriver", id, 0).filter { it.level == Level.WARNING }.map { it.message }

    private class Case(val name: String, val dataType: NodeId, val before: Any?, val text: String, val json: Any, val expected: Any)

    @Test
    fun `values of all types`() {
        val guid = UUID.randomUUID()
        val time = "2026-01-31T12:00:00Z"
        val dateTime = DateTime(Instant.parse(time))
        val cases = listOf(
            Case("Boolean", NodeIds.Boolean, false, "true", true, true),
            Case("SByte", NodeIds.SByte, 0.toByte(), "-5", -5, (-5).toByte()),
            Case("Byte", NodeIds.Byte, ubyte(0), "5", 5, ubyte(5)),
            Case("Int16", NodeIds.Int16, 0.toShort(), "-300", -300, (-300).toShort()),
            Case("UInt16", NodeIds.UInt16, ushort(0), "40000", 40000, ushort(40000)),
            Case("Int32", NodeIds.Int32, 0, "-70000", -70000, -70000),
            Case("UInt32", NodeIds.UInt32, uint(0), "3000000000", 3000000000, uint(3000000000)),
            Case("Int64", NodeIds.Int64, 0L, "-5000000000", -5000000000, -5000000000),
            Case("UInt64", NodeIds.UInt64, ulong(0), "18446744073709551615", "18446744073709551615".toBigInteger(), ulong("18446744073709551615".toBigInteger())),
            Case("Float", NodeIds.Float, 0f, "42.5", 42.5, 42.5f),
            Case("Double", NodeIds.Double, 0.0, "42.5", 42.5, 42.5),
            Case("String", NodeIds.String, "", "42", 42, "42"),
            Case("DateTime", NodeIds.DateTime, DateTime.now(), time, dateTime.javaTime, dateTime),
            Case("Guid", NodeIds.Guid, UUID.randomUUID(), "$guid", "$guid", guid),
            Case("ByteString", NodeIds.ByteString, ByteString.of(byteArrayOf()), "AQI=", "AQI=", ByteString.of(byteArrayOf(1, 2))),
            Case("XmlElement", NodeIds.XmlElement, XmlElement("<b/>"), "<a/>", "<a/>", XmlElement("<a/>")),
            Case("NodeId", NodeIds.NodeId, NodeId(0, 1), "ns=2;s=a", "ns=2;s=a", NodeId(2, "a")),
            Case("ExpandedNodeId", NodeIds.ExpandedNodeId, ExpandedNodeId.of(1), "ns=2;s=a", "ns=2;s=a", ExpandedNodeId.parse("ns=2;s=a")),
            Case("StatusCode", NodeIds.StatusCode, StatusCode.GOOD, "Bad_Timeout", "Bad_Timeout", StatusCode(StatusCodes.Bad_Timeout)),
            Case("QualifiedName", NodeIds.QualifiedName, QualifiedName(0, "b"), "2:a", "2:a", QualifiedName(2, "a")),
            Case("LocalizedText", NodeIds.LocalizedText, LocalizedText("b"), "a", "a", LocalizedText("a")),
            // Abstract types
            Case("Number", NodeIds.Number, 1.5f, "42", 42, 42f),
            Case("Integer", NodeIds.Integer, 1.toShort(), "42", 42, 42.toShort()),
            Case("UInteger", NodeIds.UInteger, ushort(1), "42", 42, ushort(42)),
            Case("BaseDataType", NodeIds.BaseDataType, ushort(1), "42", 42, ushort(42)),
            Case("NumberEmpty", NodeIds.Number, null, "42", 42, 42),
            Case("AnyEmpty", NodeIds.BaseDataType, null, "text", "text", "text"),
            // Subtypes
            Case("ServerState", NodeIds.ServerState, 0, "3", 3, 3),
            Case("Duration", NodeIds.Duration, 0.0, "1.5", 1.5, 1.5),
            Case("UtcTime", NodeIds.UtcTime, DateTime.now(), time, time, dateTime),
            Case("LocaleId", NodeIds.LocaleId, "", "en", "en", "en"),
            Case("Image", NodeIds.ImagePNG, ByteString.of(byteArrayOf()), "AQI=", "AQI=", ByteString.of(byteArrayOf(1, 2))),
        )
        cases.forEach { server.addTyped(it.name, it.dataType, it.before) }
        start()
        cases.forEach { case ->
            fun check(how: String, write: () -> JsonObject) {
                server.set(case.name, case.before)
                assertEquals(JsonObject().put("Ok", true), write()) { "$how ${case.name}" }
                assertEquals(case.expected, server.get(case.name).value.value) { "$how ${case.name}" }
                assertEquals(StatusCode.GOOD, server.get(case.name).statusCode)
            }
            check("text") { publishText(case.name, case.text) }
            check("json") { publishJson(case.name, JsonObject().put("value", case.json).encode()) }
            check("write") { write(case.name, case.text) }
        }
        assertEquals(cases.size, server.typesRead.size) // only once for each node
        assertEquals(emptyList<String>(), warnings())
    }

    @Test
    fun `a value that can't be converted is not written`() {
        server.add("i", 1)
        server.addTyped("s", NodeIds.String, "a")
        server.addTyped("array", NodeIds.Int32, arrayOf(1, 2), valueRank = 1)
        server.addTyped("structure", NodeIds.Range)
        start()
        fun assertRefused(reply: JsonObject, vararg texts: String) {
            assertFalse(reply.getBoolean("Ok"))
            texts.forEach { assertTrue(reply.getString("Error").contains(it)) { "${reply.getString("Error")} / $it" } }
            assertTrue(warnings().contains(reply.getString("Error")))
        }
        assertRefused(publishText("i", "3.7"), "ns=2;s=i", "3.7", "Int32", "not an integer")
        assertRefused(publishJson("i", """{"value":3.7}"""), "ns=2;s=i", "3.7", "Int32", "not an integer")
        assertRefused(write("i", "x"), "ns=2;s=i", "x", "Int32", "not a number")
        assertRefused(publishText("i", ""), "not a number")
        assertRefused(publishJson("s", """{"Value":"b"}"""), "there is no value")
        assertRefused(publishText("array", "1"), "not a JSON array")
        assertRefused(publishJson("array", """{"value":[1,2.5]}"""), "element [1] is [2.5]", "not an integer")
        assertRefused(publishJson("i", """{"value":[1,2]}"""), "it is an array")
        assertRefused(publishText("structure", "1"), "not supported")
        repeat(2) { assertRefused(write("missing", "1"), "Bad_NodeIdUnknown") }
        assertRefused(write("Test", "1"), "not a variable")
        assertFalse(request("Write", JsonObject().put("NodeId", "x").put("Value", "1")).getBoolean("Ok"))
        assertEquals(0, server.written.size)

        server.add("missing", 1)
        assertTrue(write("missing", "2").getBoolean("Ok"))
        assertTrue(publishText("s", "").getBoolean("Ok"))
        assertEquals("", server.get("s").value.value)
    }

    @Test
    fun `status and time of the written value`() {
        server.addTyped("d", NodeIds.Double, 0.0)
        start()
        fun written(json: String): DataValue {
            publishJson("d", json)
            return server.written.last().second
        }
        assertEquals(StatusCode.GOOD, written("""{"value":42.5}""").statusCode)
        assertEquals(StatusCode.GOOD, written("""{"value":42.5,"statusCode":"Good_Clamped"}""").statusCode)
        assertEquals(StatusCode.BAD, written("""{"value":42.5,"statusCode":"Bad"}""").statusCode)
        val value = written("""{"value":42.5,"statusCode":"Bad_NotConnected","sourceTime":"2020-01-01T00:00:00Z"}""")
        assertEquals(StatusCode(StatusCodes.Bad_NotConnected), value.statusCode)
        assertTrue(value.sourceTime?.isNull ?: true)
        assertTrue(value.serverTime?.isNull ?: true)
    }

    @Test
    fun `option for the write time`() {
        server.add("i", 1)
        start(withTime = true)
        assertTrue(publishText("i", "2").getBoolean("Ok"))
        assertTrue(server.written.last().second.sourceTime!!.javaInstant.isAfter(Instant.now().minusSeconds(60)))
    }

    @Test
    fun `results of a batch are in the order of the nodes`() {
        listOf("a", "b", "c").forEach { server.add(it, 0) }
        start()
        val reply = write(listOf("a", "missing", "b", "c", "a"), listOf("1", "2", "x", 4))
        assertEquals(JsonArray("[true,false,false,true,false]"), reply.getJsonArray("Ok"))
        val errors = reply.getJsonArray("Error")
        assertEquals(listOf(true, false, false, true, false), errors.map { it == null })
        assertTrue(errors.getString(4).contains("no value"))
        assertEquals(listOf(1, 0, 4), listOf("a", "b", "c").map { server.get(it).value.value })
        assertEquals(JsonObject().put("Ok", JsonArray()), write(emptyList(), emptyList()))
        val names = List(250) { "ab"[it % 2].toString() }
        assertEquals(JsonArray(names.map { true }), write(names, names.indices.toList()).getJsonArray("Ok"))
        assertEquals(listOf(248, 249), listOf("a", "b").map { server.get(it).value.value }) // the last ones win
    }

    @Test
    fun `a batch can be larger than the write queue`() {
        val names = List(3000) { "v$it" }.onEach { server.add(it, 0) }
        start()
        repeat(2) { assertEquals(JsonArray(names.map { true }), write(names, names.indices.toList()).getJsonArray("Ok")) }
        assertEquals(names.indices.toList(), names.map { server.get(it).value.value })
    }

    @Test
    fun `invalid node ids in a batch`() {
        server.add("i", 0)
        start()
        val reply = request("Write", JsonObject().put("NodeId", JsonArray().addNull().add("ns=2;s=i").add(5)).put("Value", JsonArray().add("1").addNull().add("3")))
        assertEquals(JsonArray("[false,false,false]"), reply.getJsonArray("Ok"))
        assertEquals("Write to [null] failed: Invalid node id", reply.getJsonArray("Error").getString(0))
        assertTrue(reply.getJsonArray("Error").getString(1).contains("there is no value"))
        assertEquals(JsonArray("[false]"), request("Write", JsonObject().put("NodeId", JsonArray().add("ns=2;s=i"))).getJsonArray("Ok"))
    }

    @Test
    fun `a repeated write doesn't replace a newer value`() {
        listOf("a", "b").forEach { server.addTyped(it, NodeIds.BaseDataType, 1) }
        start()
        assertEquals(JsonArray("[true,true]"), write(listOf("a", "b"), listOf(1, 1)).getJsonArray("Ok")) // the types are known now
        assertEquals(JsonArray("[false,true]"), write(listOf("a", "a"), listOf("3.7", 2.5)).getJsonArray("Ok"))
        assertEquals(2.5, server.get("a").value.value)

        server.set("b", null)
        server.setDataType("b", NodeIds.Boolean)
        assertEquals(JsonArray("[false,true]"), write(listOf("b", "b"), listOf(0, true)).getJsonArray("Ok"))
        assertEquals(true, server.get("b").value.value)
    }

    @Test
    fun `a text is not written if the type of the current value is unknown`() {
        server.addTyped("any", NodeIds.BaseDataType, 1, access = AccessLevel.WRITE_ONLY)
        start()
        listOf("5", "5x").forEach { assertTrue(publishText("any", it).getString("Error").contains("Bad_NotReadable")) }
        assertEquals(1, server.get("any").value.value)
        assertTrue(publishJson("any", """{"value":5}""").getBoolean("Ok"))
    }

    @Test
    fun `a data type that can't be browsed is not kept`() {
        server.addDataType("Level", NodeIds.Int16)
        listOf("a", "b").forEach { server.addTyped(it, NodeId(2, "Level")) }
        server.hidden = "Level"
        start()
        assertFalse(publishJson("a", """{"value":5}""").getBoolean("Ok"))
        server.hidden = ""
        listOf("a", "b").forEach {
            assertEquals(JsonObject().put("Ok", true), publishJson(it, """{"value":5}"""))
            assertEquals(5.toShort(), server.get(it).value.value)
        }
    }

    @Test
    fun `values are written in the order of the requests`() {
        val names = List(20) { "v$it" }.onEach { server.add(it, 0) }
        start()
        assertTrue(write("v5", "1").getBoolean("Ok")) // its type is known already
        server.written.clear()
        Future.all(names.map { vertx.eventBus().request<JsonObject>("Opc/$id/Publish", topic(it).put("Buffer", Buffer.buffer("1"))) }).get()
        assertEquals(names, server.written.map { it.first })
    }

    @Test
    fun `the type of a node can change`() {
        server.add("i", 1)
        start()
        assertTrue(write("i", "2").getBoolean("Ok"))
        server.setDataType("i", NodeIds.String)
        assertTrue(write("i", "text").getBoolean("Ok"))
        server.setDataType("i", NodeIds.Int32)
        assertTrue(write("i", "3").getBoolean("Ok"))
        assertEquals(3, server.get("i").value.value)
        assertEquals("Write to [ns=2;s=i] failed: Can't convert [x] to Int32: not a number", write("i", "x").getString("Error"))

        server.close()
        server = TestOpcUaServer(port)
        server.addTyped("i", NodeIds.Double, 1.0)
        server.start()
        waitFor("reconnect") {
            val result = write("i", "2.5")
            assertFalse(result.encode().contains("Bad_TypeMismatch")) { result.encode() }
            result.getBoolean("Ok")
        }
        assertEquals(2.5, server.get("i").value.value)
    }

    @Test
    fun `GraphQL shows the reason`() {
        listOf("a", "b").forEach { server.add(it, 0) }
        start()
        val httpPort = freePort()
        vertx.deployVerticle(GraphQLServer(JsonObject().put("Id", "test").put("Host", "127.0.0.1").put("Port", httpPort).put("AuthEnabled", false))).get()
        val client = vertx.createHttpClient()
        fun mutation(text: String) = client.request(HttpMethod.POST, httpPort, "127.0.0.1", "/graphql")
            .compose { it.putHeader("Content-Type", "application/json").send(JsonObject().put("query", "mutation { $text }").encode()) }
            .compose { it.body() }.get().toJsonObject()

        assertEquals(JsonObject("""{"data":{"NodeValue":true}}"""), mutation("""NodeValue(System: "$id", NodeId: "ns=2;s=a", Value: "1")"""))

        val single = mutation("""NodeValue(System: "$id", NodeId: "ns=2;s=a", Value: "50%d")""")
        assertEquals(JsonObject("""{"NodeValue":false}"""), single.getJsonObject("data"))
        val message = single.getJsonArray("errors").getJsonObject(0).getString("message")
        assertEquals("Write to [ns=2;s=a] failed: Can't convert [50%d] to Int32: not a number", message)

        val batch = mutation("""NodeValues(System: "$id", NodeIds: ["ns=2;s=a", "x", "ns=2;s=b"], Values: ["3", "4", "5"])""")
        assertEquals(JsonObject("""{"NodeValues":[true,false,true]}"""), batch.getJsonObject("data"))
        assertEquals(JsonArray("""["NodeValues",1]"""), batch.getJsonArray("errors").getJsonObject(0).getJsonArray("path"))

        val unknown = mutation("""NodeValues(System: "unknown", NodeIds: ["i=1", "i=2"], Values: ["3", "4"])""")
        assertEquals(JsonObject("""{"NodeValues":[false,false]}"""), unknown.getJsonObject("data"))
        assertEquals(1, unknown.getJsonArray("errors").size())
    }

    @Test
    fun `writes of clients of the OPC UA server`() {
        server.addTyped("u", NodeIds.UInt32, uint(1))
        server.addTyped("t", NodeIds.DateTime, DateTime.now())
        server.addTyped("s", NodeIds.String, "a")
        start()
        val serverPort = freePort()
        val topics = listOf("u", "t", "s").map { "Opc/$id/node/ns=2;s=$it" }
        val config = JsonObject().put("Id", "test").put("Port", serverPort)
            .put("BindAddresses", JsonArray().add("127.0.0.1")).put("EndpointAddresses", JsonArray().add("127.0.0.1"))
            .put("Topics", JsonArray(topics.map { JsonObject().put("Topic", it) }))
        vertx.deployVerticle(OpcUaServer(config)).get()
        val client = OpcUaClient.create("opc.tcp://127.0.0.1:$serverPort/server", { it.stream().filter { e -> e.securityPolicyUri!!.endsWith("None") }.findFirst() }, {}, {})
        client.connect()
        try {
            fun nodeId(name: String) = NodeId(2, Topic.parseTopic("Opc/$id/node/ns=2;s=$name").getFQN())
            fun write(name: String, value: Any) {
                waitFor("node of $name") { client.read(0.0, TimestampsToReturn.Neither, listOf(ReadValueId(nodeId(name), AttributeId.NodeClass.uid(), null, QualifiedName.NULL_VALUE))).results!![0].statusCode.isGood }
                assertEquals(listOf(StatusCode.GOOD), client.writeValues(listOf(nodeId(name)), listOf(DataValue(Variant(value)))))
            }
            val time = DateTime(Instant.parse("2026-01-31T12:00:00Z"))
            write("t", time)
            waitFor("value of t") { server.get("t").value.value == time }
            write("u", 3000000000)
            waitFor("value of u") { server.get("u").value.value == uint(3000000000) }
            write("s", "b")
            waitFor("value of s") { server.get("s").value.value == "b" }
        } finally {
            client.disconnect()
        }
    }

    @Test
    fun `writes are counted`() {
        server.addTyped("a", NodeIds.Int32, 0)
        start()
        write(listOf("a", "missing"), listOf(1, 2))
        publishText("a", "3")
        publishText("missing", "4")
        waitFor("results") { driver.metrics.valuesOut.get() == 2L && driver.metrics.writeFailures.get() == 2L }
    }

}
