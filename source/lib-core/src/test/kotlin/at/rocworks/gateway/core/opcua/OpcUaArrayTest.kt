package at.rocworks.gateway.core.opcua

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.graphql.GraphQLServer
import at.rocworks.gateway.core.mqtt.MqttServer
import at.rocworks.gateway.logger.JdbcLogger
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.http.HttpMethod
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.netty.handler.codec.mqtt.MqttQoS
import io.vertx.mqtt.MqttClient
import io.vertx.mqtt.MqttClientOptions
import org.eclipse.milo.opcua.sdk.client.OpcUaClient
import org.eclipse.milo.opcua.stack.core.AttributeId
import org.eclipse.milo.opcua.stack.core.NodeIds
import org.eclipse.milo.opcua.stack.core.StatusCodes
import org.eclipse.milo.opcua.stack.core.types.builtin.*
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort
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
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Arrays of a real OPC UA server, on their way to and from the clients of the gateway. */
class OpcUaArrayTest {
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
    private val httpPort = freePort()
    private val mqttPort = freePort()
    private val id = "opc" + System.nanoTime()
    private val server = TestOpcUaServer(port).start()

    @AfterEach
    fun close() {
        vertx.close().get()
        server.close()
    }

    private fun freePort() = ServerSocket(0).use { it.localPort }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS)
    private fun <T> LinkedBlockingQueue<T>.next(): T = poll(20, TimeUnit.SECONDS) ?: error("Timeout")

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: $what" }
            Thread.sleep(10)
        }
    }

    private fun start() {
        vertx.deployVerticle(OpcUaDriver(JsonObject().put("Id", id).put("EndpointUrl", "opc.tcp://127.0.0.1:$port").put("RequestTimeout", 5000))).get()
    }

    private fun request(operation: String, request: JsonObject) = vertx.eventBus().request<JsonObject>("Opc/$id/$operation", request).get().body()
    private fun topicName(name: String, format: String = "node") = "Opc/$id/$format/ns=2;s=$name"
    private fun topic(name: String) = JsonObject().put("Topic", Topic.parseTopic(topicName(name)).encodeToJson())
    private fun publishText(name: String, text: String) = request("Publish", topic(name).put("Buffer", Buffer.buffer(text)))
    private fun publishJson(name: String, json: String) = request("Publish", topic(name).put("Value", TopicValue.decodeFromJson(JsonObject(json)).encodeToJson()))
    private fun read(name: String): JsonObject = request("Read", JsonObject().put("NodeId", "ns=2;s=$name")).getJsonObject("Result")

    private fun startGraphQL() {
        vertx.deployVerticle(GraphQLServer(JsonObject().put("Id", "test").put("Host", "127.0.0.1").put("Port", httpPort).put("AuthEnabled", false))).get()
    }

    private val http by lazy { vertx.createHttpClient() }
    private fun graphQL(query: String, variables: JsonObject = JsonObject()): JsonObject = http.request(HttpMethod.POST, httpPort, "127.0.0.1", "/graphql")
        .compose { it.putHeader("Content-Type", "application/json").send(JsonObject().put("query", query).put("variables", variables).encode()) }
        .compose { it.body() }.get().toJsonObject()

    private fun matrix(rows: Int, columns: Int, elements: Array<*>) = Matrix(elements, intArrayOf(rows, columns))

    private fun assertSame(expected: Any?, actual: Any?, message: String) {
        if (expected is Array<*>) assertTrue(expected.contentDeepEquals(actual as? Array<*>)) { "$message: ${(actual as? Array<*>)?.contentDeepToString() ?: actual}" }
        else assertEquals(expected, actual, message)
    }

    /** The [elements] are delivered as [json]. The same JSON can be written, except for types whose text has another form. */
    private class Case(val name: String, val dataType: NodeId, val elements: Array<*>, val json: String, val written: String = json)

    private val time = DateTime(Instant.parse("2026-01-31T12:00:00.123Z"))
    private val guid = UUID.randomUUID()
    private val cases = listOf(
        Case("Boolean", NodeIds.Boolean, arrayOf(true, false), "[true,false]"),
        Case("SByte", NodeIds.SByte, arrayOf<Byte>(-128, 127), "[-128,127]"),
        Case("Byte", NodeIds.Byte, arrayOf(ubyte(0), ubyte(255)), "[0,255]"),
        Case("Int16", NodeIds.Int16, arrayOf<Short>(-32768, 32767), "[-32768,32767]"),
        Case("UInt16", NodeIds.UInt16, arrayOf(ushort(0), ushort(65535)), "[0,65535]"),
        Case("Int32", NodeIds.Int32, arrayOf(Int.MIN_VALUE, Int.MAX_VALUE), "[-2147483648,2147483647]"),
        Case("UInt32", NodeIds.UInt32, arrayOf(uint(0), uint(4294967295)), "[0,4294967295]"),
        Case("Int64", NodeIds.Int64, arrayOf(Long.MIN_VALUE, Long.MAX_VALUE), "[-9223372036854775808,9223372036854775807]"),
        Case("UInt64", NodeIds.UInt64, arrayOf(ulong(0), ulong(Long.MAX_VALUE)), "[0,9223372036854775807]"),
        Case("Float", NodeIds.Float, arrayOf(1.5f, Float.NaN), """[1.5,"NaN"]"""),
        Case("Double", NodeIds.Double, arrayOf(0.1, Double.NEGATIVE_INFINITY), """[0.1,"-Infinity"]"""),
        Case("String", NodeIds.String, arrayOf("a\"ü", null), """["a\"ü",null]"""),
        Case("DateTime", NodeIds.DateTime, arrayOf(time, time), """["2026-01-31T12:00:00.123Z","2026-01-31T12:00:00.123Z"]"""),
        Case("Guid", NodeIds.Guid, arrayOf(guid, guid), """["$guid","$guid"]"""),
        Case("ByteString", NodeIds.ByteString, arrayOf(ByteString.of(byteArrayOf(-5, -1, 1)), ByteString.NULL_VALUE), """["+/8B",null]"""),
        Case("XmlElement", NodeIds.XmlElement, arrayOf(XmlElement("<a/>"), XmlElement(null)), """["${XmlElement("<a/>")}",null]""", """["<a/>",null]"""),
        Case("NodeId", NodeIds.NodeId, arrayOf(NodeId(2, "a"), NodeId(0, 1)), """["ns=2;s=a","i=1"]"""),
        Case("ExpandedNodeId", NodeIds.ExpandedNodeId, arrayOf(ExpandedNodeId.of("urn:a", "b"), ExpandedNodeId.parse("ns=2;s=a")), """["nsu=urn:a;s=b","ns=2;s=a"]"""),
        Case("StatusCode", NodeIds.StatusCode, arrayOf(StatusCode.GOOD, StatusCode(StatusCodes.Bad_Timeout)),
            """["${StatusCode.GOOD}","${StatusCode(StatusCodes.Bad_Timeout)}"]""", """["Good","Bad_Timeout"]"""),
        Case("QualifiedName", NodeIds.QualifiedName, arrayOf(QualifiedName(2, "a"), QualifiedName(0, "b")),
            """["${QualifiedName(2, "a")}","${QualifiedName(0, "b")}"]""", """["2:a","b"]"""),
        Case("LocalizedText", NodeIds.LocalizedText, arrayOf(LocalizedText("a"), LocalizedText.NULL_VALUE), """["a",null]"""),
        Case("Variant", NodeIds.BaseDataType, arrayOf(Variant(1), Variant("a")), """[1,"a"]"""),
        Case("Number", NodeIds.Number, arrayOf(1.5f, 2f), "[1.5,2.0]"),
        Case("Enumeration", NodeIds.ServerState, arrayOf(0, 3), "[0,3]"),
    )

    @Test
    fun `arrays of all types are read, subscribed and written`() {
        cases.forEach {
            server.addTyped(it.name, it.dataType, it.elements, valueRank = 1)
            server.addTyped(it.name + "Matrix", it.dataType, matrix(1, 2, it.elements), valueRank = 2)
            server.addTyped(it.name + "Empty", it.dataType, it.elements.copyOf(0), valueRank = 1)
        }
        start()
        cases.forEach { case ->
            fun check(name: String, json: String, elements: Any, empty: Any, written: String) {
                val result = read(name)
                assertEquals(json, result.getJsonArray("value").encode(), name)
                assertEquals("Good", result.getString("statusCode"))

                val values = CopyOnWriteArrayList<Any?>()
                val consumer = vertx.eventBus().consumer<DataPoint>(topicName(name)) { values.add(it.body().value.value) }
                request("Subscribe", topic(name).put("ClientId", "test"))
                waitFor("value of $name") { values.isNotEmpty() }
                assertEquals(json, (values.first() as JsonArray).encode(), name)
                consumer.unregister().get()

                listOf<(String) -> JsonObject>({ publishText(name, it) }, { publishJson(name, """{"value":$it}""") }).forEach { write ->
                    server.set(name, empty)
                    assertEquals(JsonObject().put("Ok", true), write(written), name)
                    assertSame(elements, server.get(name).value.value, name)
                }
            }
            val empty = case.elements.copyOf(0)
            check(case.name, case.json, case.elements, empty, case.written)
            // The server decodes an empty matrix as an empty array
            check(case.name + "Matrix", "[${case.json}]", matrix(1, 2, case.elements), empty, "[${case.written}]")
            assertEquals(JsonArray(), read(case.name + "Empty").getValue("value"), case.name)
            assertTrue(publishText(case.name, " [ ] ").getBoolean("Ok"), case.name)
            assertEquals(0, (server.get(case.name).value.value as Array<*>).size)
            assertTrue(publishText(case.name + "Matrix", "[]").getBoolean("Ok"), case.name)
        }
    }

    @Test
    fun `a null array is no value`() {
        server.addTyped("null", NodeIds.Int32, null, valueRank = 1)
        start()
        assertEquals(null, read("null").getValue("value"))
        assertTrue(publishText("null", "[1]").getBoolean("Ok"))
        assertEquals(JsonArray("[1]"), read("null").getValue("value"))
        assertTrue(publishJson("null", """{"value":null}""").getString("Error").contains("not a JSON array"))
    }

    @Test
    fun `single values that could not be read before`() {
        server.addTyped("guid", NodeIds.Guid, guid)
        server.addTyped("bytes", NodeIds.ByteString, ByteString.of(byteArrayOf(-5, -1, 1)))
        start()
        startGraphQL()
        fun value(nodeId: String) = graphQL("""{ NodeValue(System: "$id", NodeId: "$nodeId") { Value StatusCode SourceTime } }""").getJsonObject("data").getJsonObject("NodeValue")
        val serverTime = value("i=2258")
        assertTrue(Instant.parse(serverTime.getString("Value")).isAfter(Instant.now().minusSeconds(60)))
        assertEquals("Good", serverTime.getString("StatusCode"))
        assertEquals("$guid", value("ns=2;s=guid").getString("Value"))
        assertEquals("+/8B", value("ns=2;s=bytes").getString("Value"))
        assertTrue(publishText("bytes", "+/8B").getBoolean("Ok"))
    }

    @Test
    fun `GraphQL has the JSON text of an array`() {
        server.addTyped("array", NodeIds.Int16, arrayOf<Short>(1, 2), valueRank = 1)
        server.addTyped("matrix", NodeIds.String, matrix(1, 2, arrayOf("a", "b")), valueRank = 2)
        server.add("scalar", 1)
        start()
        startGraphQL()
        val nodes = """System: "$id", NodeIds: ["ns=2;s=array", "ns=2;s=matrix", "ns=2;s=scalar"]"""
        fun values() = graphQL("{ NodeValues($nodes) { Value } }").getJsonObject("data").getJsonArray("NodeValues").map { (it as JsonObject).getString("Value") }
        assertEquals(listOf("[1,2]", """[["a","b"]]""", "1"), values())

        val mutation = "mutation(\$values: [String!]!) { NodeValues($nodes, Values: \$values) }"
        fun write(vararg values: String) = graphQL(mutation, JsonObject().put("values", JsonArray(values.toList())))
        assertEquals(JsonObject("""{"data":{"NodeValues":[true,true,true]}}"""), write("[3,4,5]", """[["c"],["d"]]""", "2"))
        assertEquals(listOf("[3,4,5]", """[["c"],["d"]]""", "2"), values())

        val refused = write("[3,40000]", """["c"]""", "[1]")
        assertEquals(JsonObject("""{"NodeValues":[false,false,false]}"""), refused.getJsonObject("data"))
        val errors = refused.getJsonArray("errors").map { (it as JsonObject).getString("message") }
        assertEquals(listOf(
            "Write to [ns=2;s=array] failed: Can't convert [[3,40000]] to Int16 array: element [1] is [40000], not in the range from -32768 to 32767",
            "Write to [ns=2;s=matrix] failed: Can't convert [[\"c\"]] to String array: the node has an array with [2] dimensions, this one has [1]",
            "Write to [ns=2;s=scalar] failed: Can't convert [[1]] to Int32: it is an array, but the node has a single value",
        ), errors)
        assertEquals(listOf("[3,4,5]", """[["c"],["d"]]""", "2"), values())
    }

    @Test
    fun `MQTT clients get and write arrays`() {
        server.addTyped("array", NodeIds.Double, arrayOf(1.5, Double.NaN), valueRank = 1)
        start()
        vertx.deployVerticle(MqttServer(JsonObject().put("Id", "test").put("Host", "127.0.0.1").put("Port", mqttPort))).get()
        fun client(topic: String? = null): Pair<MqttClient, LinkedBlockingQueue<String>> {
            val messages = LinkedBlockingQueue<String>()
            val client = MqttClient.create(vertx, MqttClientOptions())
            client.publishHandler { messages.add(it.payload().toString()) }
            client.connect(mqttPort, "127.0.0.1").get()
            topic?.let { client.subscribe(it, 0).get() }
            return Pair(client, messages)
        }
        val (_, texts) = client(topicName("array", "node:value"))
        val (publisher, objects) = client(topicName("array", "node:json"))
        assertEquals("""[1.5,"NaN"]""", texts.next())
        assertEquals(JsonArray("""[1.5,"NaN"]"""), JsonObject(objects.next()).getJsonObject("value").getJsonArray("value"))

        publisher.publish(topicName("array", "node:value"), Buffer.buffer("[2,3]"), MqttQoS.AT_MOST_ONCE, false, false).get()
        assertEquals("[2.0,3.0]", texts.next())
        publisher.publish(topicName("array", "node:json"), Buffer.buffer("""{"value":[]}"""), MqttQoS.AT_MOST_ONCE, false, false).get()
        assertEquals("[]", texts.next())
        val (_, last) = client(topicName("array", "node:value"))
        assertEquals("[]", last.next())
    }

    @Test
    fun `a database gets the JSON text of an array`() {
        server.addTyped("array", NodeIds.Double, arrayOf(1.5, Double.NaN), valueRank = 1)
        server.addTyped("matrix", NodeIds.UInt16, matrix(1, 2, arrayOf(ushort(1), ushort(2))), valueRank = 2)
        start()
        val url = "jdbc:hsqldb:mem:$id"
        DriverManager.getConnection(url).use { database ->
            database.createStatement().use { it.execute("CREATE TABLE history (sys varchar(99), nodeid varchar(99), address longvarchar, " +
                "sourcetime timestamp with time zone, servertime timestamp with time zone, numericvalue double, stringvalue longvarchar, status varchar(99))") }
            vertx.deployVerticle(JdbcLogger(JsonObject().put("Id", id).put("Url", url).put("SqlTableName", "history")
                .put("Logging", JsonArray(listOf("array", "matrix").map { JsonObject().put("Topic", topicName(it)) })))).get()
            fun rows() = database.createStatement().use { statement ->
                val result = statement.executeQuery("SELECT stringvalue, numericvalue FROM history")
                generateSequence { if (result.next()) Pair(result.getString(1), result.getObject(2)) else null }.toSet()
            }
            val expected = setOf(Pair("""[1.5,"NaN"]""", null), Pair("[[1,2]]", null))
            waitFor("rows") { rows().size == expected.size }
            assertEquals(expected, rows())
        }
    }

    @Test
    fun `nodes that take arrays and single values`() {
        server.addTyped("any", NodeIds.Int32, 1, valueRank = -2)
        server.addTyped("one", NodeIds.Int32, 1, valueRank = -3)
        server.addTyped("more", NodeIds.Int32, arrayOf(1), valueRank = 0)
        start()
        fun assertWritten(name: String, text: String) {
            assertEquals(JsonObject().put("Ok", true), publishText(name, text))
            assertEquals(text, read(name).getValue("value").toString())
        }
        listOf("2", "[3,4]", "[[5],[6]]", "7").forEach { assertWritten("any", it) }
        listOf("2", "[3,4]", "7").forEach { assertWritten("one", it) }
        assertFalse(publishText("one", "[[5],[6]]").getBoolean("Ok"))
        listOf("[3,4]", "[[5],[6]]").forEach { assertWritten("more", it) }
        assertTrue(publishText("more", "2").getString("Error").contains("not a JSON array"))

        server.addTyped("mixed", NodeIds.BaseDataType, 1, valueRank = -2)
        listOf("""[1,true]""", "5").forEach { assertWritten("mixed", it) }
    }

    @Test
    fun `the OPC UA server of the gateway has real arrays`() {
        server.addTyped("numbers", NodeIds.UInt16, arrayOf(ushort(1), ushort(2)), valueRank = 1)
        server.addTyped("matrix", NodeIds.Double, matrix(2, 1, arrayOf(1.5, 2.5)), valueRank = 2)
        server.addTyped("texts", NodeIds.String, arrayOf("a", null), valueRank = 1)
        server.addTyped("times", NodeIds.DateTime, arrayOf(time), valueRank = 1)
        server.addTyped("mixed", NodeIds.BaseDataType, arrayOf(Variant(1), Variant("a")), valueRank = 1)
        server.addTyped("infinite", NodeIds.Double, arrayOf(1.5, Double.POSITIVE_INFINITY), valueRank = 1)
        server.addTyped("small", NodeIds.Int16, arrayOf<Short>(1, 2), valueRank = 1)
        val names = listOf("numbers", "matrix", "texts", "times", "mixed", "infinite", "small")
        start()
        val serverPort = freePort()
        vertx.deployVerticle(OpcUaServer(JsonObject().put("Id", "test").put("Port", serverPort)
            .put("BindAddresses", JsonArray().add("127.0.0.1")).put("EndpointAddresses", JsonArray().add("127.0.0.1"))
            .put("Topics", JsonArray(names.map { JsonObject().put("Topic", topicName(it)) })))).get()
        val client = OpcUaClient.create("opc.tcp://127.0.0.1:$serverPort/server", { it.stream().filter { e -> e.securityPolicyUri!!.endsWith("None") }.findFirst() }, {}, {})
        client.connect()
        try {
            fun nodeId(name: String) = NodeId(2, Topic.parseTopic(topicName(name)).getFQN())
            fun read(name: String, attribute: AttributeId = AttributeId.Value) =
                client.read(0.0, TimestampsToReturn.Neither, listOf(ReadValueId(nodeId(name), attribute.uid(), null, QualifiedName.NULL_VALUE))).results!![0]
            fun write(name: String, value: Any) =
                assertEquals(listOf(StatusCode.GOOD), client.writeValues(listOf(nodeId(name)), listOf(DataValue(Variant(value)))))
            fun assertNode(name: String, value: Any, dataType: NodeId, valueRank: Int) {
                waitFor("node of $name") { read(name).statusCode.isGood }
                assertSame(value, read(name).value.value, name)
                assertEquals(dataType, read(name, AttributeId.DataType).value.value, name)
                assertEquals(valueRank, read(name, AttributeId.ValueRank).value.value, name)
            }
            assertNode("numbers", arrayOf(1, 2), NodeIds.Int32, 1)
            assertNode("matrix", matrix(2, 1, arrayOf(1.5, 2.5)), NodeIds.Double, 2)
            assertNode("texts", arrayOf("a", null), NodeIds.String, 1)
            assertNode("times", arrayOf("2026-01-31T12:00:00.123Z"), NodeIds.String, 1)
            assertNode("mixed", arrayOf(Variant(1), Variant("a")), NodeIds.BaseDataType, 1)
            assertNode("infinite", arrayOf(1.5, Double.POSITIVE_INFINITY), NodeIds.Double, 1)
            assertNode("small", arrayOf<Short>(1, 2), NodeIds.Int16, 1)

            write("infinite", arrayOf(Double.NEGATIVE_INFINITY, Double.NaN))
            waitFor("infinite") { (server.get("infinite").value.value as Array<*>).contentEquals(arrayOf(Double.NEGATIVE_INFINITY, Double.NaN)) }
            write("numbers", arrayOf(3, 65535))
            waitFor("numbers") { (server.get("numbers").value.value as Array<*>).contentEquals(arrayOf(ushort(3), ushort(65535))) }
            write("matrix", matrix(1, 2, arrayOf(3.5, 4.5)))
            waitFor("matrix") { server.get("matrix").value.value == matrix(1, 2, arrayOf(3.5, 4.5)) }
            write("times", arrayOf("2026-01-31T12:00:00Z"))
            waitFor("times") { (server.get("times").value.value as Array<*>).contentEquals(arrayOf(DateTime(Instant.parse("2026-01-31T12:00:00Z")))) }

            server.set("numbers", arrayOf(ushort(7)))
            waitFor("another size") { (read("numbers").value.value as Array<*>).contentEquals(arrayOf(7)) }
            server.set("numbers", emptyArray<UShort>())
            waitFor("empty array") { (read("numbers").value.value as Array<*>).isEmpty() }
            assertEquals(NodeIds.Int32, read("numbers", AttributeId.DataType).value.value)
        } finally {
            client.disconnect()
        }
    }
}
