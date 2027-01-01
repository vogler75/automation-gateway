package at.rocworks.gateway.core.opcua.driver

import at.rocworks.gateway.core.data.TopicValue
import at.rocworks.gateway.core.opcua.driver.OpcUaValueConverter.ConversionException
import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.eclipse.milo.opcua.sdk.core.ValueRanks
import org.eclipse.milo.opcua.stack.core.OpcUaDataType
import org.eclipse.milo.opcua.stack.core.StatusCodes
import org.eclipse.milo.opcua.stack.core.types.builtin.*
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTimeout
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.time.Duration
import java.time.Instant
import java.util.UUID

class OpcUaValueConverterTest {
    private fun convert(value: Any?, type: OpcUaDataType) = OpcUaValueConverter.toVariant(value, OpcUaValueType.of(type)).value
    private fun convert(value: Any?, type: OpcUaValueType, current: Any? = null) =
        OpcUaValueConverter.toVariant(value, type, current = DataValue(Variant(current))).value

    private fun assertFails(value: Any?, type: OpcUaDataType) {
        val error = assertThrows(ConversionException::class.java, { convert(value, type) }) { "$value to $type" }
        assertTrue(error.message!!.contains("[$value] to $type: ")) { error.message }
    }

    @Test
    fun `integers have their full range`() {
        val limits = mapOf(
            OpcUaDataType.SByte to Pair(Byte.MIN_VALUE, Byte.MAX_VALUE),
            OpcUaDataType.Byte to Pair(ubyte(0), ubyte(255)),
            OpcUaDataType.Int16 to Pair(Short.MIN_VALUE, Short.MAX_VALUE),
            OpcUaDataType.UInt16 to Pair(ushort(0), ushort(65535)),
            OpcUaDataType.Int32 to Pair(Int.MIN_VALUE, Int.MAX_VALUE),
            OpcUaDataType.UInt32 to Pair(uint(0), uint(4294967295L)),
            OpcUaDataType.Int64 to Pair(Long.MIN_VALUE, Long.MAX_VALUE),
            OpcUaDataType.UInt64 to Pair(ulong(0), ulong(BigInteger("18446744073709551615"))),
        )
        limits.forEach { (type, limit) ->
            limit.toList().forEach {
                assertEquals(it, convert(it.toString(), type))
                assertEquals(it, convert(BigInteger(it.toString()), type))
            }
            assertFails(BigInteger(limit.first.toString()) - BigInteger.ONE, type)
            assertFails((BigInteger(limit.second.toString()) + BigInteger.ONE).toString(), type)
            assertEquals("5", convert("5", type).toString())
            assertEquals("3", convert(3.0, type).toString())
            assertEquals("3", convert("3.0", type).toString())
            listOf(3.7, "3.7", "", " ", "x", "NaN", Double.NaN, true, "1e1000000000", "1e-1000000000").forEach { assertFails(it, type) }
        }
    }

    @Test
    fun `very long numbers are refused at once`() {
        val number = "1".padEnd(1_000_000, '0')
        assertTimeout(Duration.ofSeconds(5)) {
            val types = listOf(OpcUaDataType.Int32, OpcUaDataType.UInt64, OpcUaDataType.Boolean, OpcUaDataType.DateTime, OpcUaDataType.StatusCode).map(OpcUaValueType::of)
            (types + OpcUaValueType.Number + OpcUaValueType.Integer).forEach { assertThrows(ConversionException::class.java) { convert(number, it) } }
        }
        assertEquals(5, convert("5".padStart(1000, '0'), OpcUaDataType.Int32))
    }

    @Test
    fun `floating point numbers`() {
        assertEquals(42.5f, convert(42.5, OpcUaDataType.Float))
        assertEquals(42.5, convert("42.5", OpcUaDataType.Double))
        assertEquals(3.3, convert(3.3f, OpcUaDataType.Double))
        assertEquals(7.0, convert(7, OpcUaDataType.Double))
        assertEquals(Double.NaN, convert("NaN", OpcUaDataType.Double))
        assertEquals(Float.NEGATIVE_INFINITY, convert(Double.NEGATIVE_INFINITY, OpcUaDataType.Float))
        listOf(1e300, "1e39", "", "1,5", true).forEach { assertFails(it, OpcUaDataType.Float) }
        listOf("1e400", "", "x", false).forEach { assertFails(it, OpcUaDataType.Double) }
    }

    @Test
    fun `boolean values`() {
        listOf(true, "true", "TRUE", "1", 1, 1.0, "5").forEach { assertEquals(true, convert(it, OpcUaDataType.Boolean)) { "$it" } }
        listOf(false, "false", "False", "0", 0, "0.0").forEach { assertEquals(false, convert(it, OpcUaDataType.Boolean)) { "$it" } }
        listOf("", "off", "abc").forEach { assertFails(it, OpcUaDataType.Boolean) }
    }

    @Test
    fun texts() {
        assertEquals("", convert(Buffer.buffer(), OpcUaDataType.String))
        assertEquals(" a ", convert(" a ", OpcUaDataType.String))
        assertEquals("42", convert(42, OpcUaDataType.String))
        assertEquals("true", convert(true, OpcUaDataType.String))
        assertEquals(LocalizedText("Hello"), convert("Hello", OpcUaDataType.LocalizedText))
        assertEquals(QualifiedName(2, "a:b"), convert("2:a:b", OpcUaDataType.QualifiedName))
        assertEquals(QualifiedName(0, "a:b"), convert("a:b", OpcUaDataType.QualifiedName))
        assertEquals(XmlElement("<a/>"), convert("<a/>", OpcUaDataType.XmlElement))
        listOf("70000:a", "").forEach { assertFails(it, OpcUaDataType.QualifiedName) }
        assertFails("", OpcUaDataType.XmlElement)
    }

    @Test
    fun `date and time`() {
        val time = Instant.parse("2026-01-31T12:00:00.123Z")
        listOf("2026-01-31T12:00:00.123Z", "2026-01-31T14:00:00.123+02:00", time.toEpochMilli(), time.toEpochMilli().toString(), time).forEach {
            assertEquals(DateTime(time), convert(it, OpcUaDataType.DateTime)) { "$it" }
        }
        listOf("2026-01-31T12:00:00", "2026-01-31", "x", "", "1600-12-31T00:00:00Z", "+10000-01-01T00:00:00Z", Long.MAX_VALUE, 1.5, true)
            .forEach { assertFails(it, OpcUaDataType.DateTime) }
    }

    @Test
    fun `identifiers, binary values and status codes`() {
        val guid = UUID.randomUUID()
        assertEquals(guid, convert(guid.toString(), OpcUaDataType.Guid))
        listOf("1-1-1-1-1", "x", 5, "").forEach { assertFails(it, OpcUaDataType.Guid) }

        val bytes = byteArrayOf(-5, -1, 1, 2)
        assertEquals(ByteString(bytes), convert("+/8BAg==", OpcUaDataType.ByteString))
        val json = JsonObject().put("value", bytes).copy()
        assertEquals(ByteString(bytes), convert(TopicValue.decodeFromJson(json).value, OpcUaDataType.ByteString))
        listOf("%", 5, "").forEach { assertFails(it, OpcUaDataType.ByteString) }

        assertEquals(NodeId(2, "a"), convert("ns=2;s=a", OpcUaDataType.NodeId))
        assertEquals(ExpandedNodeId.of("urn:a", "b"), convert("nsu=urn:a;s=b", OpcUaDataType.ExpandedNodeId))
        listOf("x", "").forEach { assertFails(it, OpcUaDataType.NodeId); assertFails(it, OpcUaDataType.ExpandedNodeId) }

        listOf("Bad_TypeMismatch", "BadTypeMismatch", StatusCodes.Bad_TypeMismatch, "2155085824").forEach {
            assertEquals(StatusCode(StatusCodes.Bad_TypeMismatch), convert(it, OpcUaDataType.StatusCode)) { "$it" }
        }
        assertFails("Unknown", OpcUaDataType.StatusCode)
    }

    @Test
    fun `values that can't be written`() {
        OpcUaDataType.entries.filter { it != OpcUaDataType.Variant }.forEach { type ->
            listOf(null, JsonArray().add(1), JsonObject().put("a", 1), listOf(1)).forEach { assertFails(it, type) }
        }
        listOf(OpcUaDataType.ExtensionObject, OpcUaDataType.DataValue, OpcUaDataType.DiagnosticInfo).forEach { assertFails("1", it) }
        assertThrows(ConversionException::class.java) { convert(null, OpcUaValueType.Any) }
        assertTrue(assertThrows(ConversionException::class.java) { convert("x".repeat(1000), OpcUaDataType.Int32) }.message!!.length < 200)
    }

    @Test
    fun `abstract numbers use the type of the current value if there is room`() {
        assertEquals(5.toShort(), convert("5", OpcUaValueType.Number, 1.toShort()))
        assertEquals(100000, convert("100000", OpcUaValueType.Integer, 1.toShort()))
        assertEquals(3.5, convert("3.5", OpcUaValueType.Number, 1))
        assertEquals(5, convert("5", OpcUaValueType.Integer))
        assertEquals(3000000000, convert("3000000000", OpcUaValueType.Integer))
        assertEquals(uint(3000000000), convert("3000000000", OpcUaValueType.UInteger))
        assertEquals(ulong(5000000000), convert(5000000000, OpcUaValueType.UInteger))
        assertEquals(4.0, convert(4.0, OpcUaValueType.Number))
        assertThrows(ConversionException::class.java) { convert("3.7", OpcUaValueType.Integer) }
        assertThrows(ConversionException::class.java) { convert("-1", OpcUaValueType.UInteger) }
        assertThrows(ConversionException::class.java) { convert("x", OpcUaValueType.Number) }
    }

    @Test
    fun `any type uses the current value or the kind of the value`() {
        assertEquals(ushort(5), convert("5", OpcUaValueType.Any, ushort(1)))
        assertEquals(42.0, convert(42, OpcUaValueType.Any, 1.5))
        assertEquals(3.7, convert(3.7, OpcUaValueType.Any, 1))
        listOf("5", 5, 5L, 2.5, true).forEach { assertEquals(it, convert(it, OpcUaValueType.Any)) }
        val error = assertThrows(ConversionException::class.java) { convert("1O", OpcUaValueType.Any, 1) }
        assertEquals("Can't convert [1O] to BaseDataType: the current value is of type Int32, not a number", error.message)
        assertThrows(ConversionException::class.java) { convert(1, OpcUaValueType.Any, arrayOf(1, 2)) }

        val unreadable = DataValue(StatusCodes.Bad_NotReadable)
        assertEquals(5, OpcUaValueConverter.toVariant(5, OpcUaValueType.Any, current = unreadable).value)
        assertThrows(ConversionException::class.java) { OpcUaValueConverter.toVariant("5", OpcUaValueType.Any, current = unreadable) }
    }

    private fun convertArray(value: Any?, type: OpcUaValueType, valueRank: Int = 1, current: Any? = null) =
        OpcUaValueConverter.toVariant(value, type, valueRank, DataValue(Variant(current))).value

    private fun assertArrayFails(value: Any?, type: OpcUaDataType, valueRank: Int, reason: String) {
        val error = assertThrows(ConversionException::class.java, { convertArray(value, OpcUaValueType.of(type), valueRank) }) { "$value" }
        assertEquals("Can't convert [$value] to $type array: $reason", error.message)
    }

    private fun assertElements(expected: Array<*>, actual: Any?) {
        assertEquals(expected.javaClass, actual?.javaClass)
        assertTrue(expected.contentEquals(actual as Array<*>)) { actual.contentToString() }
    }

    @Test
    fun `an error names the position of the element`() {
        assertArrayFails("[1,2,300]", OpcUaDataType.Byte, 1, "element [2] is [300], not in the range from 0 to 255")
        assertArrayFails("[1,null]", OpcUaDataType.Int32, 1, "element [1] is [null], there is no value")
        assertArrayFails("""[1,{"a":1}]""", OpcUaDataType.String, 1, "element [1] is [{a=1}], it is an object")
        assertArrayFails("[[1,2],[3,4.5]]", OpcUaDataType.Int32, 2, "element [1][1] is [4.5], not an integer")
        assertArrayFails("[[[1],[2]],[[3],[4]],[[5],[true]]]", OpcUaDataType.Int32, 3, "element [2][1][0] is [true], not a number")
        assertArrayFails("[[1,2],[3]]", OpcUaDataType.Int32, 2, "element [1] has [1] elements, but the first one has [2]")
        assertArrayFails("[[1,2],3]", OpcUaDataType.Int32, 2, "element [1] is not an array, but the first one is")
        assertArrayFails("[1,[2]]", OpcUaDataType.Int32, 1, "element [1] is an array, but the first one is not")
        assertArrayFails("[[1,2]]", OpcUaDataType.Int32, 1, "the node has an array with [1] dimensions, this one has [2]")
        listOf("1", "[1,2", "[1] 2", "", "{}").forEach { assertArrayFails(it, OpcUaDataType.Int32, 1, "the node has an array, but this is not a JSON array") }
        assertArrayFails("[]", OpcUaDataType.ExtensionObject, 1, "writing structures is not supported yet")
    }

    @Test
    fun `arrays for nodes with a single value`() {
        listOf(JsonArray("[1]"), "[1]").forEach {
            val error = assertThrows(ConversionException::class.java) { convert(it, OpcUaDataType.Int32) }
            assertEquals("Can't convert [[1]] to Int32: it is an array, but the node has a single value", error.message)
        }
        assertEquals("[1]", convert("[1]", OpcUaDataType.String)) // any text is valid
    }

    @Test
    fun `empty arrays have the dimensions of the node`() {
        val int32 = OpcUaValueType.of(OpcUaDataType.Int32)
        assertElements(emptyArray<Int>(), convertArray("[]", int32))
        listOf("[]" to listOf(0, 0), "[[],[]]" to listOf(2, 0)).forEach { (text, dimensions) ->
            assertEquals(dimensions, (convertArray(text, int32, 2) as Matrix).dimensions.toList())
        }
        assertElements(emptyArray<Variant>(), convertArray("[]", OpcUaValueType.Any))
        assertElements(emptyArray<Short>(), convertArray("[]", OpcUaValueType.Any, current = arrayOf<Short>(1)))
    }

    @Test
    fun `elements of abstract types`() {
        assertElements(arrayOf<Short>(1, 2), convertArray("[1,2]", OpcUaValueType.Number, current = arrayOf<Short>(5)))
        assertElements(arrayOf(1.0, 2.5), convertArray("[1,2.5]", OpcUaValueType.Number, current = arrayOf(5)))
        assertElements(arrayOf(1L, 5000000000L), convertArray("[1,5000000000]", OpcUaValueType.Integer))
        assertElements(arrayOf(uint(1)), convertArray("[1]", OpcUaValueType.UInteger))
        assertElements(arrayOf("a", null), convertArray("""["a",null]""", OpcUaValueType.Any))
        assertElements(arrayOf(Variant(1), Variant("2"), Variant.NULL_VALUE), convertArray("""[1,"2",null]""", OpcUaValueType.Any))
        assertElements(arrayOf(Variant(1)), convertArray("[1]", OpcUaValueType.Any, current = arrayOf(Variant("a"))))
        val error = assertThrows(ConversionException::class.java) { convertArray("""[1,"x"]""", OpcUaValueType.Any, current = arrayOf(1)) }
        assertTrue(error.message!!.endsWith("element [1] is [x], the current value has elements of type Int32, not a number")) { error.message }
        assertThrows(ConversionException::class.java) { convertArray("[1,true]", OpcUaValueType.Number) }
        // The value rank of some servers is wrong
        assertElements(arrayOf(3), convertArray("[3]", OpcUaValueType.Any, -1, arrayOf(1, 2)))
    }

    @Test
    fun `a single value after an array with different types`() {
        val mixed = arrayOf(Variant(1), Variant("a"))
        listOf<Any>(5, "5", 1.5, true).forEach {
            assertEquals(it, OpcUaValueConverter.toVariant(it, OpcUaValueType.Any, ValueRanks.Any, DataValue(Variant(mixed))).value)
        }
    }

    @Test
    fun `numbers in JSON that are too large`() {
        listOf(OpcUaValueType.of(OpcUaDataType.Double), OpcUaValueType.of(OpcUaDataType.Float), OpcUaValueType.Number, OpcUaValueType.Any).forEach { type ->
            listOf("[1,1e400]", JsonArray("[1,-1e400]")).forEach { value ->
                val error = assertThrows(ConversionException::class.java, { convertArray(value, type) }) { "$value to $type" }
                assertTrue(error.message!!.contains("element [1] is ") && error.message!!.endsWith("the number is too large")) { error.message }
            }
        }
        val double = OpcUaValueType.of(OpcUaDataType.Double)
        val infinite = arrayOf(Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)
        assertElements(infinite, convertArray("""["Infinity","-Infinity"]""", double))
        assertElements(infinite, convertArray(infinite.toList(), OpcUaValueType.Any))
    }

    @Test
    fun `an element can be an empty ByteString`() {
        val bytes = OpcUaValueType.of(OpcUaDataType.ByteString)
        assertElements(arrayOf(ByteString.of(byteArrayOf()), ByteString.of(byteArrayOf(1))), convertArray("""["","AQ=="]""", bytes))
        assertFails("", OpcUaDataType.ByteString)
    }

    @Test
    fun `a missing status is good`() {
        fun decode(json: String) = TopicValue.decodeFromJson(JsonObject(json))
        listOf("""{"value":1}""", """{"value":1,"statusCode":null}""", """{"value":1,"statusCode":""}""", """{"value":1,"statusCode":"Good"}""",
            """{"value":1,"statusCode":"Good_Clamped"}""").forEach { assertTrue(decode(it).isStatusGood()) { it } }
        listOf("Bad", "Uncertain", "x").forEach { assertFalse(TopicValue(1, it).isStatusGood()) }
        assertEquals(StatusCode(StatusCodes.Bad_NotConnected), OpcUaValueConverter.toStatusCode("BadNotConnected"))
        assertEquals(StatusCode.UNCERTAIN, OpcUaValueConverter.toStatusCode("Uncertain"))
        assertEquals(StatusCode.BAD, OpcUaValueConverter.toStatusCode("x"))
    }
}
