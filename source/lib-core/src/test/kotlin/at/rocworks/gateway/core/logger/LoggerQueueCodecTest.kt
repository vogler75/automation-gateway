package at.rocworks.gateway.core.logger

import at.rocworks.gateway.core.data.BrowsePath
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText
import org.eclipse.milo.opcua.stack.core.types.builtin.Matrix
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ulong
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.util.Date
import java.util.UUID

class LoggerQueueCodecTest {
    private val topic = Topic.parseTopic("opc/demo/node/ns=2;s=Tag")

    private fun copyOf(value: Any?): Any? = LoggerQueueCodec.decode(LoggerQueueCodec.encode(DataPoint(topic, TopicValue(value)))).value.value

    private fun check(value: Any?) {
        val copy = copyOf(value)
        assertEquals(value?.javaClass, copy?.javaClass)
        assertArrayEquals(arrayOf(value), arrayOf(copy)) // compares arrays by content
    }

    @Test
    fun keepsSimpleValues() {
        listOf(
            null, true, false, Byte.MIN_VALUE, Byte.MAX_VALUE, Short.MIN_VALUE, Short.MAX_VALUE,
            0, 1, -1, Int.MIN_VALUE, Int.MAX_VALUE, 0L, -1L, 1L shl 40, Long.MIN_VALUE, Long.MAX_VALUE,
            1.5f, Float.NaN, Float.MIN_VALUE, 1.5, -0.0, Double.NaN, Double.NEGATIVE_INFINITY, 'x', '\uFFFF',
            "", "text", "Grüße 漢字 \uD83D\uDE00 \u0000", "unpaired \uD83D surrogate", "x".repeat(100_000),
            Instant.now(), Instant.MIN, Instant.MAX, Instant.ofEpochSecond(-1, 999_999_999),
            UUID(-1, 1), BigDecimal("1.500"), BigDecimal("-12345678901234567890.123"), BigDecimal(BigInteger.ONE, Int.MIN_VALUE),
            BigInteger.ONE.shiftLeft(100).negate(), Date(1_700_000_000_123), Date(-1),
            LocalDate.of(2024, 2, 29), LocalDate.MIN, LocalTime.of(23, 59, 59, 999_999_999), LocalDateTime.of(1969, 1, 2, 3, 4, 5, 6),
            Duration.ofSeconds(-5, 7), Buffer.buffer(byteArrayOf(0, -1, 5)), Buffer.buffer()
        ).forEach(::check)
    }

    @Test
    fun keepsOtherSerializableValues() {
        check(Timestamp(1_700_000_000_123).also { it.nanos = 123_456_789 })
        check(OffsetDateTime.parse("2024-01-02T03:04:05.123456789+02:00"))
        check(hashSetOf("a", "b"))
    }

    @Test
    fun keepsJsonAndCollections() {
        val json = JsonObject()
            .put("text", "a").put("int", 1).put("long", 1L).put("double", 1.0).put("null", null)
            .put("list", JsonArray().add(1).add(JsonObject().put("x", Instant.EPOCH)).addNull())
            .put("object", JsonObject()).put("bytes", Buffer.buffer("abc"))
        check(json)
        assertEquals(json.encode(), (copyOf(json) as JsonObject).encode())
        assertEquals(1L, (copyOf(json) as JsonObject).getValue("long"))
        check(JsonArray().add("x").add(1.5))
        check(JsonObject("""{"a":{"b":[1,2.5,{"c":"d"}]}}"""))
        assertEquals(mapOf("a" to 1, 2 to listOf("x", null), null to 'c'), copyOf(mapOf("a" to 1, 2 to listOf("x", null), null to 'c')))
        assertEquals(listOf(1, 2L, "3", emptyList<Any>()), copyOf(listOf(1, 2L, "3", emptyList<Any>())))
    }

    @Test
    fun keepsArrays() {
        listOf(
            byteArrayOf(1, -1), booleanArrayOf(true, false), shortArrayOf(1, -1), intArrayOf(1, -1), longArrayOf(1, -1),
            floatArrayOf(1.5f), doubleArrayOf(1.5, Double.NaN), charArrayOf('a'), ByteArray(0),
            arrayOf(1, null, 3), arrayOf("a", null), arrayOf(1.5, 2.5), arrayOf(true), arrayOf<Any?>(1, "b", null, intArrayOf(1)),
            arrayOf(arrayOf(1, 2), arrayOf(3)), arrayOf(intArrayOf(1), null), arrayOf(UUID(1, 2)), arrayOf(Date(1)),
            arrayOf(JsonObject().put("a", 1)), arrayOf(OffsetDateTime.parse("2024-01-02T03:04:05Z"))
        ).forEach(::check)
    }

    @Test
    fun keepsOpcUaValues() {
        listOf(
            ubyte(200), ushort(60000), uint(4_000_000_000), ulong(5),
            arrayOf(ubyte(200)), arrayOf(ushort(60000)), arrayOf(uint(4_000_000_000), uint(1)), arrayOf(ulong(5)),
            Array(100_000) { uint(it) },
            arrayOf(DateTime(Date(1_700_000_000_000))), arrayOf(LocalizedText("en", "text")), arrayOf(NodeId(2, "Tag")),
            arrayOf(ByteString.of(byteArrayOf(1, 2))), arrayOf(StatusCode(0x80000000L)),
            Matrix(arrayOf(arrayOf(1, 2), arrayOf(3, 4))),
            arrayOf(ExtensionObject.of(ByteString.of(byteArrayOf(1, 2)), NodeId(2, 5)))
        ).forEach(::check)
    }

    @Test
    fun keepsAllFields() {
        val dp = DataPoint(
            Topic("name", Topic.SystemType.Plc, "system", Topic.TopicType.Node, "path/#", "node", Topic.Format.Value, BrowsePath(listOf("a", "b/c", ""))),
            TopicValue(1, "Bad", Instant.ofEpochSecond(1, 123_456_789), Instant.ofEpochSecond(-2, 1))
        )
        assertEquals(dp, LoggerQueueCodec.decode(LoggerQueueCodec.encode(dp)))
    }

    @Test
    fun isCompact() {
        val topic = Topic.parseTopic("opc/demo/path/Objects/Line/#").copy(topicNode = "ns=2;s=Line/Temperature", browsePath = BrowsePath("Objects/Line/Temperature"))
        val size = LoggerQueueCodec.encode(DataPoint(topic, TopicValue(1.5, "Good"))).size
        assertTrue(size < 200, "size $size")
    }

    @Test
    fun acceptsDeepButNotEndlessNesting() {
        var json = JsonObject()
        repeat(990) { json = JsonObject().put("x", json) }
        var copy = copyOf(json) as JsonObject
        repeat(990) { copy = copy.getJsonObject("x") }
        assertTrue(copy.isEmpty)

        val cyclic = JsonObject()
        cyclic.put("self", cyclic)
        assertThrows(IOException::class.java) { copyOf(cyclic) }
        assertThrows(IOException::class.java) { copyOf(Any()) }
    }
}
