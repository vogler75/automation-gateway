package at.rocworks.gateway.core.opcua

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.LastValues
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.graphql.GraphQLServer
import at.rocworks.gateway.core.mqtt.MqttServer
import at.rocworks.gateway.core.opcua.driver.OpcUaStructures
import at.rocworks.gateway.logger.JdbcLogger
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.http.HttpMethod
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.mqtt.MqttClient
import org.eclipse.milo.opcua.sdk.client.OpcUaClient
import org.eclipse.milo.opcua.stack.core.NodeIds
import org.eclipse.milo.opcua.stack.core.StatusCodes
import org.eclipse.milo.opcua.stack.core.types.UaEnumeratedType
import org.eclipse.milo.opcua.stack.core.types.UaStructuredType
import org.eclipse.milo.opcua.stack.core.types.builtin.*
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.*
import org.eclipse.milo.opcua.stack.core.types.enumerated.StructureType
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn
import org.eclipse.milo.opcua.stack.core.types.structured.Argument
import org.eclipse.milo.opcua.stack.core.types.structured.EUInformation
import org.eclipse.milo.opcua.stack.core.types.structured.Range
import org.eclipse.milo.opcua.stack.core.types.structured.StructureField
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.ServerSocket
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

/** Structures of a real OPC UA server, on their way to the clients of the gateway. */
class OpcUaStructureTest {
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

    private val warnings = CopyOnWriteArrayList<String>()
    private val handler = object : Handler() {
        override fun publish(record: LogRecord) { if (record.message.contains("Can't decode")) warnings.add(record.message) }
        override fun flush() {}
        override fun close() {}
    }

    @BeforeEach
    fun recordWarnings() = Logger.getLogger("").addHandler(handler)

    @AfterEach
    fun close() {
        server.typeGate.countDown()
        vertx.close().get()
        server.close()
        Logger.getLogger("").removeHandler(handler)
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

    private fun start() = OpcUaDriver(JsonObject().put("Id", id).put("EndpointUrl", "opc.tcp://127.0.0.1:$port").put("RequestTimeout", 5000))
        .also { vertx.deployVerticle(it).get() }

    private fun request(operation: String, request: JsonObject) = vertx.eventBus().request<JsonObject>("Opc/$id/$operation", request).get().body()
    private fun topicName(nodeId: String, format: String = "node") = "Opc/$id/$format/$nodeId"
    private fun topic(nodeId: String) = JsonObject().put("Topic", Topic.parseTopic(topicName(nodeId)).encodeToJson())
    private fun readNode(nodeId: String): JsonObject = request("Read", JsonObject().put("NodeId", nodeId)).getJsonObject("Result")
    private fun read(name: String): Any? = readNode("ns=2;s=$name").getValue("value")

    private fun subscribe(name: String): LinkedBlockingQueue<Any> {
        val values = LinkedBlockingQueue<Any>()
        vertx.eventBus().consumer<DataPoint>(topicName("ns=2;s=$name")) { values.add(it.body().value.value!!) }
        request("Subscribe", topic("ns=2;s=$name").put("ClientId", "test"))
        return values
    }

    private fun field(name: String, type: NodeId, valueRank: Int = -1, optional: Boolean = false) =
        StructureField(name, LocalizedText.NULL_VALUE, type, valueRank, null, uint(0), optional)

    private fun type(name: String) = NodeId(2, name)

    private fun number(value: Int) = object : UaEnumeratedType {
        override fun getValue() = value
        override fun getTypeId() = ExpandedNodeId.NULL_VALUE
    }

    private fun addPoint(inDictionary: Boolean = false) =
        server.addStructure("Point", field("Y", NodeIds.Double), field("X", NodeIds.Double), inDictionary = inDictionary)
    private fun point(x: Double, y: Double) = server.structure("Point", "X" to x, "Y" to y)
    private fun addValue(name: String, value: UaStructuredType) = server.addTyped(name, NodeIds.Structure, server.encode(value))

    @Test
    fun `structures of all kinds are read and subscribed`() {
        addPoint()
        server.addDataType("Mode", NodeIds.Enumeration)
        server.addDataType("Length", NodeIds.Double)
        server.addStructure("Shape", abstract = true)
        server.addStructure("Circle", field("Radius", type("Length")), parent = type("Shape"))
        server.addStructure("Machine",
            field("Name", NodeIds.String), field("Started", NodeIds.DateTime), field("Id", NodeIds.Guid), field("Data", NodeIds.ByteString),
            field("Mode", type("Mode")), field("Modes", type("Mode"), 1), field("Count", NodeIds.UInt32), field("Width", type("Length")),
            field("Position", type("Point")), field("Path", type("Point"), 1), field("Samples", NodeIds.Int16, 1), field("Grid", NodeIds.Int32, 2),
            field("Text", NodeIds.LocalizedText), field("Empty", NodeIds.String), field("None", NodeIds.Int32, 1),
            field("Any", NodeIds.BaseDataType), field("Anything", NodeIds.BaseDataType), field("Number", NodeIds.Number),
            field("Extension", NodeIds.Structure), field("Nothing", NodeIds.Structure))
        val guid = UUID.randomUUID()
        addValue("machine", server.structure("Machine",
            "Name" to "a\"ü", "Started" to DateTime(Instant.parse("2026-01-31T12:00:00.123Z")), "Id" to guid, "Data" to ByteString.of(byteArrayOf(-5, -1, 1)),
            "Mode" to number(7), "Modes" to arrayOf(number(0), number(1)), "Count" to uint(4294967295), "Width" to 2.5,
            "Position" to point(1.0, Double.NaN), "Path" to arrayOf(point(1.0, 2.0), point(3.0, 4.0)), "Samples" to arrayOf<Short>(1, 2),
            "Grid" to Matrix(arrayOf(1, 2, 3, 4), intArrayOf(2, 2)), "Text" to LocalizedText("t"), "Empty" to null, "None" to null,
            "Any" to Variant(server.encode(point(5.0, 6.0))), "Anything" to Variant(arrayOf(1, 2)), "Number" to Variant(ushort(3)),
            "Extension" to server.encode(point(7.0, 8.0)), "Nothing" to ExtensionObject.of(ByteString.NULL_VALUE, NodeId.NULL_VALUE)))
        val machine = JsonObject("""{"Name":"a\"ü","Started":"2026-01-31T12:00:00.123Z","Id":"$guid","Data":"+/8B",
            "Mode":7,"Modes":[0,1],"Count":4294967295,"Width":2.5,
            "Position":{"Y":"NaN","X":1.0},"Path":[{"Y":2.0,"X":1.0},{"Y":4.0,"X":3.0}],"Samples":[1,2],"Grid":[[1,2],[3,4]],
            "Text":"t","Empty":null,"None":null,"Any":{"Y":6.0,"X":5.0},"Anything":[1,2],"Number":3,
            "Extension":{"Y":8.0,"X":7.0},"Nothing":null}""").encode()

        server.addStructure("Optional", field("A", NodeIds.Int32), field("B", NodeIds.Int32, optional = true), field("C", type("Point"), optional = true),
            kind = StructureType.StructureWithOptionalFields)
        addValue("with", server.structure("Optional", "A" to 1, "B" to 2, "C" to point(1.0, 2.0)))
        addValue("without", server.structure("Optional", "A" to 1, "C" to point(1.0, 2.0)))

        server.addStructure("Union", field("Number", NodeIds.Int32), field("Point", type("Point")), kind = StructureType.Union, parent = NodeIds.Union)
        addValue("union", server.structure("Union", "Point" to point(1.0, 2.0)))
        addValue("emptyUnion", server.structure("Union"))

        server.addStructure("Subtyped", field("Shape", type("Shape"), optional = true), field("Shapes", type("Shape"), 1, optional = true),
            kind = StructureType.StructureWithSubtypedValues)
        val circle = server.structure("Circle", "Radius" to 1.0)
        addValue("subtyped", server.structure("Subtyped", "Shape" to circle, "Shapes" to arrayOf<UaStructuredType>(circle, circle)))

        // The server encodes a field with an abstract type like one of any type, the test server can't do this by itself
        server.addStructure("Any", field("Shape", NodeIds.Structure))
        server.addStructure("Abstract", field("Shape", type("Shape")))
        val any = server.encode(server.structure("Any", "Shape" to server.encode(circle)))
        server.addTyped("abstract", NodeIds.Structure, ExtensionObject.of(any.body as ByteString, type("Abstract.Binary")))

        val points = arrayOf(server.encode(point(1.0, 2.0)), server.encode(point(3.0, 4.0)))
        server.addTyped("array", type("Point"), points, valueRank = 1)
        server.addTyped("matrix", type("Point"), Matrix(points, intArrayOf(1, 2)), valueRank = 2)
        server.addTyped("variants", NodeIds.BaseDataType, arrayOf(Variant(1), Variant(points[0])), valueRank = 1)
        start()
        mapOf(
            "machine" to machine,
            "with" to """{"A":1,"B":2,"C":{"Y":2.0,"X":1.0}}""",
            "without" to """{"A":1,"C":{"Y":2.0,"X":1.0}}""",
            "union" to """{"Point":{"Y":2.0,"X":1.0}}""",
            "emptyUnion" to "{}",
            "subtyped" to """{"Shape":{"Radius":1.0},"Shapes":[{"Radius":1.0},{"Radius":1.0}]}""",
            "abstract" to """{"Shape":{"Radius":1.0}}""",
            "array" to """[{"Y":2.0,"X":1.0},{"Y":4.0,"X":3.0}]""",
            "matrix" to """[[{"Y":2.0,"X":1.0},{"Y":4.0,"X":3.0}]]""",
            "variants" to """[1,{"Y":2.0,"X":1.0}]""",
        ).forEach { (name, json) ->
            assertEquals(json, read(name).toString(), name)
            assertEquals(json, subscribe(name).next().toString(), name)
        }
        assertEquals(emptyList<String>(), warnings)
        assertEquals(1, server.definitionsRead.count { it == "Point" }, "each type is read only once")
    }

    @Test
    fun `standard types have the fields of the specification`() {
        addValue("range", Range(0.5, 10.0))
        addValue("unit", EUInformation("http://unit", 4408652, LocalizedText("°C"), LocalizedText("degree Celsius")))
        server.addTyped("arguments", NodeIds.Argument, arrayOf(server.encode(Argument("a", NodeIds.Int32, 1, arrayOf(uint(2)), LocalizedText("b")))), valueRank = 1)
        start()
        val status = readNode("i=2256").getJsonObject("value")
        assertEquals(listOf("StartTime", "CurrentTime", "State", "BuildInfo", "SecondsTillShutdown", "ShutdownReason"), status.fieldNames().toList())
        assertTrue(Instant.parse(status.getString("CurrentTime")).isAfter(Instant.now().minusSeconds(60)))
        assertEquals(0, status.getInteger("State"))
        assertEquals(listOf("ProductUri", "ManufacturerName", "ProductName", "SoftwareVersion", "BuildNumber", "BuildDate"),
            status.getJsonObject("BuildInfo").fieldNames().toList())
        assertEquals("""{"Low":0.5,"High":10.0}""", read("range").toString())
        assertEquals("""{"NamespaceUri":"http://unit","UnitId":4408652,"DisplayName":"°C","Description":"degree Celsius"}""", read("unit").toString())
        assertEquals("""[{"Name":"a","DataType":"i=6","ValueRank":1,"ArrayDimensions":[2],"Description":"b"}]""", read("arguments").toString())
    }

    @Test
    fun `a structure that can't be decoded is delivered with its body`() {
        addPoint()
        server.addStructure("Box", field("Id", NodeIds.Int32), field("Content", NodeIds.Structure))
        fun unknown(type: String, vararg bytes: Byte) = ExtensionObject.of(ByteString.of(bytes), type(type))
        val body = """{"EncodingId":"ns=2;s=unknown","Body":"AQID"}"""
        server.addTyped("unknown", NodeIds.Structure, unknown("unknown", 1, 2, 3))
        addValue("nested", server.structure("Box", "Id" to 1, "Content" to unknown("unknown", 1, 2, 3)))
        server.addTyped("xml", NodeIds.Structure, ExtensionObject.of(XmlElement("<a/>"), type("xml")))
        server.addTyped("short", type("Point"), unknown("Point.Binary", 1, 2, 3))
        server.addTyped("null", NodeIds.Structure, ExtensionObject.of(ByteString.NULL_VALUE, NodeId.NULL_VALUE))
        start()
        val values = subscribe("unknown")
        assertEquals(body, values.next().toString())
        server.set("unknown", unknown("unknown", 4))
        assertEquals("""{"EncodingId":"ns=2;s=unknown","Body":"BA=="}""", values.next().toString())
        assertEquals("""{"Id":1,"Content":$body}""", read("nested").toString())
        assertEquals("""{"EncodingId":"ns=2;s=xml","Body":"<a/>"}""", read("xml").toString())
        assertEquals("""{"EncodingId":"ns=2;s=Point.Binary","Body":"AQID"}""", read("short").toString())
        server.set("short", server.encode(point(1.0, 2.0)))
        assertEquals("""{"Y":2.0,"X":1.0}""", read("short").toString())
        assertEquals(null, read("null"))
        assertEquals(listOf("unknown", "xml", "Point.Binary"), warnings.map { it.substringAfter("ns=2;s=").substringBefore("]") })
    }

    @Test
    fun `a deeply nested structure is not decoded`() {
        server.addStructure("Tree", field("Children", type("Tree"), 1))
        server.addStructure("Chain", field("Next", NodeIds.Structure))
        fun tree(depth: Int) = ExtensionObject.of(ByteString.of(ByteArray(depth * 4) { if (it % 4 == 0) 1 else 0 } + ByteArray(4)), type("Tree.Binary"))
        fun chain(depth: Int) = (1..depth).fold(ExtensionObject.of(ByteString.NULL_VALUE, NodeId.NULL_VALUE)) { next, _ -> server.encode(server.structure("Chain", "Next" to next)) }
        server.addTyped("flat", type("Tree"), tree(20))
        server.addTyped("deep", type("Tree"), tree(200))
        server.addTyped("chain", type("Chain"), chain(250))
        start()
        assertEquals("""{"Children":[""".repeat(20) + """{"Children":[]}""" + "]}".repeat(20), read("flat").toString())
        assertTrue(read("deep").toString().startsWith("""{"EncodingId":"ns=2;s=Tree.Binary","Body":""""))
        assertTrue(read("chain").toString().contains("""{"EncodingId":"ns=2;s=Chain.Binary","Body":""""))
    }

    @Test
    fun `values keep their order while the types are read`() {
        addPoint()
        addValue("point", point(0.0, 0.0))
        server.add("number", 1)
        server.typeGate = CountDownLatch(1)
        start()
        val points = subscribe("point")
        val numbers = subscribe("number")
        waitFor("type") { server.definitionsRead.contains("Point") }
        assertEquals(1, numbers.next())
        listOf(server.encode(point(1.0, 0.0)), "text", server.encode(point(2.0, 0.0))).forEach { // the text doesn't need the type
            server.set("point", it)
            server.awaitSampled("point")
        }
        server.set("number", 2)
        assertEquals(2, numbers.next(), "other values don't wait")
        assertEquals(null, points.poll(100, TimeUnit.MILLISECONDS))
        server.typeGate.countDown()
        assertEquals(listOf("""{"Y":0.0,"X":0.0}""", """{"Y":0.0,"X":1.0}""", "text", """{"Y":0.0,"X":2.0}"""), List(4) { points.next().toString() })
        server.set("point", 3)
        assertEquals(3, points.next())
    }

    @Test
    fun `structures of known types and other components don't wait while a type is read`() {
        addPoint()
        addValue("point", point(1.0, 2.0))
        addValue("range", Range(1.0, 2.0))
        server.typeGate = CountDownLatch(1)
        start()
        val ranges = subscribe("range")
        assertEquals("""{"Low":1.0,"High":2.0}""", ranges.next().toString())
        val points = subscribe("point")
        waitFor("type") { server.definitionsRead.contains("Point") }
        server.set("range", server.encode(Range(3.0, 4.0)))
        assertEquals("""{"Low":3.0,"High":4.0}""", ranges.next().toString())
        assertEquals("""{"Low":3.0,"High":4.0}""", read("range").toString())
        val reads = List(25) { vertx.eventBus().request<JsonObject>("Opc/$id/Read", JsonObject().put("NodeId", "ns=2;s=point")) }
        read("range") // the requests before have got their values
        assertEquals(1, vertx.executeBlocking(Callable { 1 }, false).get())
        assertTrue(points.isEmpty() && reads.none { it.isComplete })
        server.typeGate.countDown()
        reads.forEach { assertEquals("""{"Y":2.0,"X":1.0}""", it.get().body().getJsonObject("Result").getValue("value").toString()) }
        assertEquals("""{"Y":2.0,"X":1.0}""", points.next().toString())
    }

    @Test
    fun `a value that is longer than its type is not decoded`() {
        addPoint()
        server.addStructure("Box", field("Id", NodeIds.Int32), field("Content", NodeIds.Structure))
        fun long(type: String) = ExtensionObject.of(ByteString.of(ByteArray(24)), type(type))
        addValue("point", point(1.0, 2.0))
        addValue("box", server.structure("Box", "Id" to 1, "Content" to long("Point.Binary")))
        start()
        val body = """{"EncodingId":"ns=2;s=Point.Binary","Body":"${"A".repeat(32)}"}"""
        val points = subscribe("point")
        assertEquals("""{"Y":2.0,"X":1.0}""", points.next().toString())
        server.set("point", long("Point.Binary"))
        assertEquals(body, points.next().toString())
        assertEquals("""{"Id":1,"Content":$body}""", read("box").toString())
        server.set("point", server.encode(point(3.0, 4.0)))
        assertEquals("""{"Y":4.0,"X":3.0}""", points.next().toString())
        assertEquals(1, warnings.size)
    }

    @Test
    fun `another type after a restart of the server`() {
        addPoint()
        addValue("point", point(1.0, 2.0))
        start()
        val points = subscribe("point")
        assertEquals("""{"Y":2.0,"X":1.0}""", points.next().toString())
        server.close()
        server = TestOpcUaServer(port)
        server.addStructure("Point", field("Z", NodeIds.Int32), field("X", NodeIds.Double))
        addValue("point", server.structure("Point", "X" to 1.0, "Z" to 3))
        server.start()
        assertEquals("""{"Z":3,"X":1.0}""", points.next().toString())
        assertEquals(emptyList<String>(), warnings)
    }

    @Test
    fun `a connection loss while the types are read`() {
        addPoint()
        addValue("point", point(1.0, 2.0))
        server.typeGate = CountDownLatch(1)
        val driver = start()
        val points = subscribe("point")
        waitFor("type") { server.definitionsRead.contains("Point") }
        val old = server
        server = TestOpcUaServer(port)
        server.addStructure("Point", field("X", NodeIds.Double), field("Y", NodeIds.Double)) // the other order
        addValue("point", point(3.0, 4.0))
        old.close()
        waitFor("connection loss") { !driver.connectionStatus.isConnected }
        old.typeGate.countDown()
        server.start()
        assertEquals("""{"EncodingId":"ns=2;s=Point.Binary","Body":"AAAAAAAAAEAAAAAAAADwPw=="}""", points.next().toString())
        assertEquals("""{"X":3.0,"Y":4.0}""", points.next().toString())
        assertEquals(emptyList<String>(), warnings)
    }

    private fun withStructures(retryAfterMs: Long, test: (decode: (ExtensionObject) -> String) -> Unit) {
        val structures = OpcUaStructures(Logger.getLogger("test"), retryAfterMs)
        val client = OpcUaClient.create("opc.tcp://127.0.0.1:$port")
        structures.prepare(client)
        client.connect()
        try {
            test { structures.toJson(it, structures.session, mayRead = true).toString() }
        } finally {
            client.disconnect()
        }
    }

    @Test
    fun `a type that could not be read is tried again`() {
        addPoint()
        server.definitionsFail = true
        val value = server.encode(point(1.0, 2.0))
        withStructures(retryAfterMs = 300) { decode ->
            repeat(3) { assertTrue(decode(value).contains("EncodingId")) }
            assertEquals(1, warnings.size)
            server.definitionsFail = false
            waitFor("type") { decode(value) == """{"Y":2.0,"X":1.0}""" }
        }
    }

    @Test
    fun `a dictionary is read again`() {
        addPoint(inDictionary = true)
        server.dictionariesFail = true
        val point = server.encode(point(1.0, 2.0))
        withStructures(retryAfterMs = 100) { decode ->
            assertTrue(decode(point).contains("EncodingId"))
            server.dictionariesFail = false
            waitFor("dictionary") { decode(point) == """{"Y":2.0,"X":1.0}""" }
            server.addStructure("Later", field("A", NodeIds.Int32), inDictionary = true)
            val later = server.encode(server.structure("Later", "A" to 1))
            waitFor("new type") { decode(later) == """{"A":1}""" }
            assertEquals("""{"Y":2.0,"X":1.0}""", decode(point))
        }
    }

    @Test
    fun `a wrong array length with a type of a dictionary`() {
        server.addStructure("List", field("Values", NodeIds.Int32, 1), inDictionary = true)
        addValue("list", server.structure("List", "Values" to arrayOf(1, 2)))
        start()
        val lists = subscribe("list")
        assertEquals("""{"Values":[1,2]}""", lists.next().toString())
        server.set("list", ExtensionObject.of(ByteString.of(byteArrayOf(-1, -1, -1, 127, 0)), type("List.Binary")))
        val body = """{"EncodingId":"ns=2;s=List.Binary","Body":"////fwA="}"""
        assertEquals(body, lists.next().toString())
        assertEquals(body, read("list").toString())
    }

    @Test
    fun `types of a dictionary`() {
        server.addDataType("Mode", NodeIds.Enumeration)
        server.addEnumToDictionary("Mode")
        addPoint(inDictionary = true)
        server.addStructure("Optional", field("A", NodeIds.Int32), field("B", NodeIds.Int32, optional = true), field("C", NodeIds.Int32, optional = true),
            kind = StructureType.StructureWithOptionalFields, inDictionary = true)
        server.addStructure("Union", field("Number", NodeIds.Int32), field("Text", NodeIds.String), kind = StructureType.Union, inDictionary = true)
        server.addStructure("Machine", field("Name", NodeIds.String), field("Mode", type("Mode")), field("Position", type("Point")),
            field("Path", type("Point"), 1), field("Samples", NodeIds.Int16, 1), field("Time", NodeIds.DateTime), inDictionary = true)
        addValue("machine", server.structure("Machine", "Name" to "a", "Mode" to number(2), "Position" to point(1.0, 2.0),
            "Path" to arrayOf(point(3.0, 4.0)), "Samples" to arrayOf<Short>(1, 2), "Time" to DateTime(Instant.parse("2026-01-31T12:00:00Z"))))
        addValue("optional", server.structure("Optional", "A" to 1, "C" to 3))
        addValue("union", server.structure("Union", "Text" to "b"))
        start()
        assertEquals("""{"Name":"a","Mode":2,"Position":{"Y":2.0,"X":1.0},"Path":[{"Y":4.0,"X":3.0}],"Samples":[1,2],"Time":"2026-01-31T12:00:00Z"}""", read("machine").toString())
        assertEquals("""{"A":1,"C":3}""", read("optional").toString())
        assertEquals("""{"Text":"b"}""", read("union").toString())
        assertEquals(emptyList<String>(), warnings)
    }

    @Test
    fun `all outputs of the gateway`() {
        addPoint()
        addValue("point", point(1.0, 2.0))
        server.addTyped("typed", type("Point"), server.encode(point(1.0, 2.0)))
        start()
        val json = """{"Y":2.0,"X":1.0}"""

        val mqttPort = freePort()
        vertx.deployVerticle(MqttServer(JsonObject().put("Id", "test").put("Host", "127.0.0.1").put("Port", mqttPort))).get()
        fun receive(format: String): String {
            val messages = LinkedBlockingQueue<String>()
            val client = MqttClient.create(vertx)
            client.publishHandler { messages.add(it.payload().toString()) }
            client.connect(mqttPort, "127.0.0.1").get()
            client.subscribe(topicName("ns=2;s=point", format), 0).get()
            return messages.next().also { client.disconnect().get() }
        }
        assertEquals(json, receive("node:value"))
        assertEquals(JsonObject(json), JsonObject(receive("node:json")).getJsonObject("value").getJsonObject("value"))

        val httpPort = freePort()
        vertx.deployVerticle(GraphQLServer(JsonObject().put("Id", "test").put("Host", "127.0.0.1").put("Port", httpPort).put("AuthEnabled", false))).get()
        fun graphQL(query: String) = vertx.createHttpClient().request(HttpMethod.POST, httpPort, "127.0.0.1", "/graphql")
            .compose { it.putHeader("Content-Type", "application/json").send(JsonObject().put("query", query).encode()) }
            .compose { it.body() }.get().toJsonObject()
        assertEquals(json, graphQL("""{ NodeValue(System: "$id", NodeId: "ns=2;s=point") { Value } }""").getJsonObject("data").getJsonObject("NodeValue").getString("Value"))

        val url = "jdbc:hsqldb:mem:$id"
        DriverManager.getConnection(url).use { database ->
            database.createStatement().use { it.execute("CREATE TABLE history (sys varchar(99), nodeid varchar(99), address longvarchar, " +
                "sourcetime timestamp with time zone, servertime timestamp with time zone, numericvalue double, stringvalue longvarchar, status varchar(99))") }
            vertx.deployVerticle(JdbcLogger(JsonObject().put("Id", id).put("Url", url).put("SqlTableName", "history")
                .put("Logging", JsonArray().add(JsonObject().put("Topic", topicName("ns=2;s=typed")))))).get()
            var row: Pair<String, Any?>? = null
            waitFor("row") {
                database.createStatement().use { statement ->
                    statement.executeQuery("SELECT stringvalue, numericvalue FROM history").let { if (it.next()) row = Pair(it.getString(1), it.getObject(2)) }
                }
                row != null
            }
            assertEquals(Pair(json, null), row)
        }

        val serverPort = freePort()
        vertx.deployVerticle(OpcUaServer(JsonObject().put("Id", "test").put("Port", serverPort)
            .put("BindAddresses", JsonArray().add("127.0.0.1")).put("EndpointAddresses", JsonArray().add("127.0.0.1"))
            .put("Topics", JsonArray().add(JsonObject().put("Topic", topicName("ns=2;s=point")))))).get()
        val client = OpcUaClient.create("opc.tcp://127.0.0.1:$serverPort/server", { it.stream().filter { e -> e.securityPolicyUri!!.endsWith("None") }.findFirst() }, {}, {})
        client.connect()
        try {
            val node = NodeId(2, Topic.parseTopic(topicName("ns=2;s=point")).getFQN())
            waitFor("node") { client.readValues(0.0, TimestampsToReturn.Neither, listOf(node)).single().value.value == json }
        } finally {
            client.disconnect()
        }

        listOf("Buffer" to Buffer.buffer(json), "Value" to JsonObject().put("value", JsonObject(json))).forEach { (key, value) ->
            val reply = request("Publish", topic("ns=2;s=typed").put(key, value))
            assertFalse(reply.getBoolean("Ok"))
            assertTrue(reply.getString("Error").endsWith("writing structures is not supported yet")) { reply.encode() }
        }
        assertEquals(emptyList<Any>(), server.written)
    }

    @Test
    fun `a bad status doesn't overtake a structure`() {
        addPoint()
        addValue("point", point(1.0, 2.0))
        server.typeGate = CountDownLatch(1)
        start()
        val points = subscribe("point")
        waitFor("type") { server.definitionsRead.contains("Point") }
        server.setBad("point", StatusCodes.Bad_NoCommunication)
        server.awaitSampled("point")
        server.add("number", 1)
        subscribe("number").next() // the bad status is in the queue now
        server.typeGate.countDown()
        points.next()
        waitFor("status") {
            val request = topic("ns=2;s=point").put("ClientId", "other").put("LastValues", true)
            val reply = vertx.eventBus().request<JsonObject>("Opc/$id/Subscribe", request).get().body()
            (reply.getValue("LastValues") as LastValues).values.single().value.statusCode == "Bad_NoCommunication"
        }
    }
}
