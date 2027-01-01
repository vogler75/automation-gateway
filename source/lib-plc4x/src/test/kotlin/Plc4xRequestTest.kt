import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.graphql.GraphQLServer
import at.rocworks.gateway.core.service.ComponentLogger

import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.logging.Level

/** Single requests of clients, sent to the GraphQL server or on the event bus. */
class Plc4xRequestTest {
    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val http = HttpClient.newHttpClient()
    private val httpPort = ServerSocket(0).use { it.localPort }
    private val modbus = FakeModbus()
    private val s7 = FakeS7()
    private val id = "plc" + System.nanoTime()
    private lateinit var driver: Plc4xDriver

    @AfterEach
    fun close() {
        vertx.close().get()
        http.close()
        modbus.close()
        s7.close()
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS)

    private fun start(url: String, config: JsonObject = JsonObject()) {
        driver = Plc4xDriver(JsonObject().put("Id", id).put("Url", url).put("RetryWaitTime", 300).mergeIn(config))
        vertx.deployVerticle(driver).get()
        vertx.deployVerticle(GraphQLServer(JsonObject().put("Id", id).put("Host", "127.0.0.1").put("Port", httpPort).put("AuthEnabled", false))).get()
    }

    private fun startModbus(requestTimeout: Int = 5000, config: JsonObject = JsonObject()) =
        start("modbus-tcp://127.0.0.1:${modbus.port}?request-timeout-ms=$requestTimeout", config)

    private fun startS7() = start("s7://127.0.0.1:${s7.port}?controller-type=S7_1200&read-timeout-ms=1000")

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: $what" }
            Thread.sleep(10)
        }
    }

    private fun register(number: Int, unit: Int? = null) = "holding-register:$number:INT" + if (unit == null) "" else "{unit-id: $unit}"

    private fun graphQL(text: String): JsonObject {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$httpPort/graphql")).header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(20))
            .POST(HttpRequest.BodyPublishers.ofString(JsonObject().put("query", text).encode()))
        return JsonObject(http.send(request.build(), HttpResponse.BodyHandlers.ofString()).body())
    }

    private fun errors(response: JsonObject) = response.getJsonArray("errors", JsonArray()).map { it as JsonObject }
        .map { Pair(it.getJsonArray("path").list, it.getString("message")) }

    private fun read(address: String) = graphQL("""{ NodeValue(Type: Plc, System: "$id", NodeId: "$address") { NodeId Value } }""")

    private fun read(addresses: List<String>) =
        graphQL("""{ NodeValues(Type: Plc, System: "$id", NodeIds: ${JsonArray(addresses).encode()}) { NodeId Value } }""")

    private fun values(response: JsonObject) = response.getJsonObject("data").getJsonArray("NodeValues").map { (it as JsonObject?)?.getString("Value") }

    private fun write(addresses: List<String>, values: List<String>) =
        graphQL("""mutation { NodeValues(Type: Plc, System: "$id", NodeIds: ${JsonArray(addresses).encode()}, Values: ${JsonArray(values).encode()}) }""")

    private fun request(operation: String, body: JsonObject = JsonObject()) =
        vertx.eventBus().request<JsonObject>("Plc/$id/$operation", body).get().body()

    private fun warnings(className: String) = ComponentLogger.getMessages(className, id, 0)
        .filter { it.level.intValue() >= Level.WARNING.intValue() && !it.message.contains("authentication") && !it.message.contains("JWT") }.map { it.message }

    private fun assertReadFails(address: String, reason: String) {
        val start = System.nanoTime()
        val response = read(address)
        assertTrue(System.nanoTime() - start < 2_000_000_000) { "The answer took too long" }
        assertEquals(JsonObject().putNull("NodeValue"), response.getJsonObject("data"))
        assertEquals(listOf(Pair(listOf("NodeValue"), "Read of [$address] failed: $reason")), errors(response))
    }

    @Test
    fun `a value is read`() {
        modbus.registers[1] = 7
        startModbus()
        assertEquals(JsonObject("""{"data":{"NodeValue":{"NodeId":"${register(1)}","Value":"7"}}}"""), read(register(1)))
    }

    @Test
    fun `a device that doesn't answer is an error with one warning`() {
        modbus.registers[1] = 7
        startModbus()
        modbus.mute = true
        assertReadFails(register(1), "no answer within [250] ms")
        assertEquals(listOf("Read of [${register(1)}] failed: no answer within [250] ms"), warnings("Plc4xDriver"))
        assertEquals(emptyList<String>(), warnings("GraphQLServer"))
    }

    @Test
    fun `refused and invalid addresses are errors`() {
        modbus.registers[1] = 7
        startModbus()
        assertReadFails(register(2), "INVALID_ADDRESS")
        assertReadFails("nonsense", "invalid address")
        assertReadFails("", "invalid address")
        assertReadFails("holding-register:1:STRING(4)", "PLC4X can't read Modbus strings with a length")
        modbus.busyAnswers.set(1)
        assertReadFails(register(1), "REMOTE_BUSY")
    }

    @Test
    fun `a lost connection is an error at once`() {
        modbus.registers[1] = 7
        startModbus()
        modbus.switchOff()
        waitFor("connection loss") { errors(read(register(1))).any { it.second == "Read failed: not connected" } }
        val response = read(listOf(register(1), register(2)))
        assertEquals(JsonObject().putNull("NodeValues"), response.getJsonObject("data"))
        assertEquals(listOf(Pair(listOf("NodeValues"), "Read failed: not connected")), errors(response))
        val written = write(listOf(register(1), register(2)), listOf("1", "2"))
        assertEquals(JsonObject("""{"NodeValues":[false,false]}"""), written.getJsonObject("data"))
        assertEquals("Write failed: not connected", errors(written).single().second)
    }

    @Test
    fun `a batch has the order of the nodes and contains all readable values`() {
        (1..40).filter { it != 5 }.forEach { modbus.registers[it] = it * 10 }
        startModbus()
        val addresses = (40 downTo 1).map(::register) + "nonsense" + register(1)
        val response = read(addresses)
        assertEquals((40 downTo 1).map { if (it == 5) null else "${it * 10}" } + null + "10", values(response))
        assertEquals(
            listOf(
                Pair(listOf("NodeValues", 35), "Read of [${register(5)}] failed: INVALID_ADDRESS"),
                Pair(listOf("NodeValues", 40), "Read of [nonsense] failed: invalid address")
            ),
            errors(response)
        )
        assertEquals(listOf("Read of [${register(5)}] failed: INVALID_ADDRESS, and [1] more of [42]"), warnings("Plc4xDriver"))
    }

    @Test
    fun `an empty batch`() {
        startModbus()
        assertEquals(JsonObject("""{"data":{"NodeValues":[]}}"""), read(emptyList()))
    }

    @Test
    fun `a dead unit doesn't spoil the values of the others`() {
        modbus.registers[1] = 7
        modbus.muteUnits.add(5)
        startModbus(requestTimeout = 1000)
        val addresses = listOf(register(1, 5), register(1, 1), "input-register:1:INT", register(1, 2))
        repeat(2) {
            val response = read(addresses)
            assertEquals(listOf(null, "7", "7", "7"), values(response))
            assertEquals(listOf(Pair(listOf("NodeValues", 0), "Read of [${addresses[0]}] failed: no answer within [250] ms")), errors(response))
        }
    }

    @Test
    fun `distant registers of a slow device are read in a batch`() {
        val numbers = (1..20).map { it * 200 }
        numbers.filter { it != 1000 }.forEach { modbus.registers[it] = it }
        modbus.answerDelay = 60
        startModbus()
        assertEquals(numbers.map { if (it == 1000) null else "$it" }, values(read(numbers.map(::register))))
    }

    @Test
    fun `neighbours share a request`() {
        (1..1000).forEach { modbus.registers[it] = 0 }
        startModbus()
        fun requests(vararg addresses: String): Int {
            val before = modbus.reads.get()
            assertEquals(addresses.map { "0" }, values(read(addresses.toList())).map { it?.substringBefore('.') })
            return modbus.reads.get() - before
        }
        assertEquals(1, requests(*(1..10).map { register(it * 12) }.toTypedArray()))
        assertEquals(1, requests("holding-register:1:INT", "holding-register:121:LREAL"))
        assertEquals(2, requests("holding-register:1:INT", "holding-register:122:LREAL"))
        assertEquals(1, requests("4x00001:INT", "4x00100:INT"))
        assertEquals(1, requests("400001:INT", "400100:INT"))
        assertEquals(2, requests("400001:INT", "400200:INT"))
    }

    @Test
    fun `a dead unit with several tags is asked once`() {
        modbus.registers[1] = 7
        modbus.muteUnits.add(5)
        startModbus(requestTimeout = 1000)
        val response = read((1..20).map { register(it * 200, 5) } + register(1, 1))
        assertEquals(List(20) { null } + "7", values(response))
        assertEquals(20, errors(response).size)
        assertEquals(1, modbus.requestsByUnit[5]!!.get())
    }

    @Test
    fun `a batch ends soon if the device is dead`() {
        startModbus(requestTimeout = 500)
        modbus.mute = true
        val start = System.nanoTime()
        val response = read((1..20).map { register(1, it) })
        assertTrue(System.nanoTime() - start < 3_000_000_000) { "The answer took too long" }
        assertTrue(values(response).all { it == null })
        assertEquals(20, errors(response).size)
        assertEquals(2, modbus.reads.get())
    }

    @Test
    fun `S7 tags are read in a batch`() {
        s7.blocks[1] = IntArray(200) { it }
        startS7()
        val numbers = (0 until 200).toList()
        val response = read(numbers.map { "%DB1.DBW${it * 2}:INT" } + "%DB9.DBW0:INT" + "%DB1.DBW10[0..199]:INT")
        assertEquals(numbers.map { "$it" } + null + null, values(response))
        assertEquals(listOf(200, 201), errors(response).map { it.first.last() })
    }

    @Test
    fun `arrays are returned with all elements`() {
        s7.blocks[1] = intArrayOf(1, -2, 300)
        startS7()
        val response = read(listOf("%DB1.DBW0[0..2]:INT", "%DB1.DBW0[0..0]:INT", "%DB1.DBB0[0..3]:USINT", "%DB1.DBB0[0..3]:BYTE"))
        assertEquals(listOf("[1,-2,300]", "1", "[0,1,255,254]", "AAH__g"), values(response)) { "$response" }
    }

    @Test
    fun `values without a JSON form are returned as text`() {
        s7.blocks[1] = intArrayOf(10000, 0, 0, 1500)
        startS7()
        val response = read(listOf("%DB1.DBX0.0:DATE", "%DB1.DBX4.0:TIME"))
        assertEquals(listOf("2017-05-19", "PT1.5S"), values(response)) { "$response" }
    }

    @Test
    fun `writes report the real result`() {
        listOf(1, 3).forEach { modbus.registers[it] = 0 }
        startModbus()
        fun write(number: Int, value: String) = graphQL("""mutation { NodeValue(Type: Plc, System: "$id", NodeId: "${register(number)}", Value: "$value") }""")
        assertEquals(JsonObject("""{"data":{"NodeValue":true}}"""), write(1, "5"))
        assertEquals(5, modbus.registers[1])
        listOf(Triple(2, "5", "INVALID_ADDRESS"), Triple(1, "x", "invalid value [x]"), Triple(1, "99999", "invalid value [99999]")).forEach { (number, value, reason) ->
            val response = write(number, value)
            assertEquals(JsonObject("""{"NodeValue":false}"""), response.getJsonObject("data"))
            assertEquals(listOf(Pair(listOf("NodeValue"), "Write to [${register(number)}] failed: $reason")), errors(response))
        }

        val batch = write((1..3).map(::register) + "nonsense" + "input-register:1:INT", listOf("11", "12", "13", "14", "15"))
        assertEquals(JsonObject("""{"NodeValues":[true,false,true,false,false]}"""), batch.getJsonObject("data"))
        assertEquals(listOf(1, 3, 4), errors(batch).map { it.first.last() })
        assertEquals(listOf(11, 13), listOf(1, 3).map { modbus.registers[it] })
        assertEquals(3, driver.metrics.valuesOut.get())
        assertEquals(6, driver.metrics.writeFailures.get())

        val reply = request("Publish", JsonObject().put("Topic", Topic.parseTopic("Plc/$id/node/${register(2)}").encodeToJson()).put("Value", TopicValue(1).encodeToJson()))
        assertFalse(reply.getBoolean("Ok"))
        assertEquals("Write to [${register(2)}] failed: INVALID_ADDRESS", reply.getString("Error"))
    }

    @Test
    fun `a write that was reported as failed is not executed later`() {
        modbus.registers[1] = 0
        modbus.muteUnits.add(5)
        startModbus(requestTimeout = 1000)
        val response = write(listOf(register(1, 5), register(1, 5), register(1, 1)), listOf("1", "2", "3"))
        assertEquals(JsonObject("""{"NodeValues":[false,false,true]}"""), response.getJsonObject("data"))
        assertEquals(
            listOf("no answer within [250] ms, the value can still be written later", "no answer to the request before"),
            errors(response).map { it.second.substringAfter("failed: ") }
        )

        request("Write", JsonObject().put("NodeId", register(1, 5)).put("Value", "4"))
        val second = request("Write", JsonObject().put("NodeId", register(1, 1)).put("Value", "5"))
        assertEquals("Write to [${register(1, 1)}] failed: still waiting for the answer to an earlier request", second.getString("Error"))
        waitFor("value after the request timeout") { read(register(1, 1)).getJsonObject("data").getJsonObject("NodeValue")?.getString("Value") == "3" }
        assertEquals(listOf(1), modbus.written)
    }

    @Test
    fun `requests that PLC4X doesn't support are answered`() {
        startModbus()
        listOf("ServerInfo", "Browse", "Schema").forEach {
            val reply = request(it)
            assertFalse(reply.getBoolean("Ok"))
            assertTrue(reply.getString("Error").isNotBlank())
        }
        listOf("Read", "Write").forEach { operation ->
            listOf(JsonObject(), JsonObject().put("NodeId", 1)).forEach {
                assertEquals("$operation failed: invalid format of the request", request(operation, it).getString("Error"))
            }
            assertNull(request(operation, JsonObject().put("NodeId", JsonArray().add(1))).getValue("Result")?.let { (it as JsonArray).getValue(0) })
        }
        listOf("BrowseNode", "FindNodes").forEach {
            val response = graphQL("""{ $it(Type: Plc, System: "$id", NodeId: "x") { NodeId } }""")
            assertEquals(JsonObject().putNull(it), response.getJsonObject("data"))
            assertEquals("PLC4X drivers can't browse", errors(response).single().second)
        }
    }

    @Test
    fun `a very large batch`() {
        startModbus()
        val addresses = (1..1500).map(::register)
        modbus.registers[1500] = 1
        assertEquals(List(1499) { null } + "1", values(read(addresses)))
        assertEquals(1, write(addresses, List(1500) { "2" }).getJsonObject("data").getJsonArray("NodeValues").count { it == true })
    }
}
