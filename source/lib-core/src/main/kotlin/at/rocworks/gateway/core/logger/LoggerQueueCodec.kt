package at.rocworks.gateway.core.logger

import at.rocworks.gateway.core.data.BrowsePath
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import io.netty.buffer.ByteBufUtil
import io.netty.buffer.Unpooled
import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.eclipse.milo.opcua.stack.core.encoding.DefaultEncodingContext
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryDecoder
import org.eclipse.milo.opcua.stack.core.encoding.binary.OpcUaBinaryEncoder
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant
import java.io.*
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.*

/**
 * Compact binary form of a data point in the disk queue. The numbers of the types are stored in the
 * queue files: never change an existing one, only add new ones.
 */
internal object LoggerQueueCodec {
    private const val NULL = 0
    private const val FALSE = 1
    private const val TRUE = 2
    private const val BYTE = 3
    private const val SHORT = 4
    private const val INT = 5
    private const val LONG = 6
    private const val FLOAT = 7
    private const val DOUBLE = 8
    private const val CHAR = 9
    private const val STRING = 10
    private const val INSTANT = 11
    private const val UUID_ = 12
    private const val BIG_DECIMAL = 13
    private const val BIG_INTEGER = 14
    private const val DATE = 15
    private const val BUFFER = 16
    private const val JSON_OBJECT = 17
    private const val JSON_ARRAY = 18
    private const val MAP = 19
    private const val LIST = 20
    private const val LOCAL_DATE = 21
    private const val LOCAL_TIME = 22
    private const val LOCAL_DATE_TIME = 23
    private const val DURATION = 24
    private const val ARRAY = 25
    private const val OPC_UA = 26
    private const val SERIALIZED = 27

    private const val MAX_DEPTH = 1100 // the JSON parser stops at 1000

    // The position of a type is stored in the queue files
    private val arrayTypes: List<Class<*>> = listOf(
        java.lang.Boolean.TYPE, java.lang.Byte.TYPE, java.lang.Short.TYPE, Integer.TYPE,
        java.lang.Long.TYPE, java.lang.Float.TYPE, java.lang.Double.TYPE, Character.TYPE,
        java.lang.Boolean::class.java, java.lang.Byte::class.java, java.lang.Short::class.java, Integer::class.java,
        java.lang.Long::class.java, java.lang.Float::class.java, java.lang.Double::class.java, Character::class.java,
        Any::class.java, String::class.java, Instant::class.java, UUID::class.java,
        BigDecimal::class.java, BigInteger::class.java, Date::class.java,
        Buffer::class.java, JsonObject::class.java, JsonArray::class.java,
        LocalDate::class.java, LocalTime::class.java, LocalDateTime::class.java, Duration::class.java
    )

    fun encode(dp: DataPoint): ByteArray {
        val bytes = ByteArrayOutputStream(256)
        val out = DataOutputStream(bytes)
        out.writeTopic(dp.topic)
        out.writeText(dp.value.statusCode)
        out.writeInstant(dp.value.sourceTime)
        out.writeInstant(dp.value.serverTime)
        out.writeAny(dp.value.value, 0)
        return bytes.toByteArray()
    }

    fun decode(bytes: ByteArray): DataPoint {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        val topic = input.readTopic()
        val statusCode = input.readText()
        val sourceTime = input.readInstant()
        val serverTime = input.readInstant()
        return DataPoint(topic, TopicValue(input.readAny(), statusCode, sourceTime, serverTime))
    }

    private fun DataOutputStream.writeTopic(topic: Topic) {
        writeText(topic.topicName)
        writeText(topic.systemType.name)
        writeText(topic.systemName)
        writeText(topic.topicType.name)
        writeText(topic.topicPath)
        writeText(topic.topicNode)
        writeText(topic.dataFormat.name)
        val items = topic.browsePath.toList()
        writeNumber(items.size.toLong())
        items.forEach { writeText(it) }
    }

    private fun DataInputStream.readTopic() = Topic(
        topicName = readText(),
        systemType = Topic.SystemType.valueOf(readText()),
        systemName = readText(),
        topicType = Topic.TopicType.valueOf(readText()),
        topicPath = readText(),
        topicNode = readText(),
        dataFormat = Topic.Format.valueOf(readText()),
        browsePath = BrowsePath(List(readSize()) { readText() })
    )

    private fun DataOutputStream.writeAny(value: Any?, depth: Int) {
        if (depth > MAX_DEPTH) throw IOException("Value is nested too deeply")
        when {
            value == null -> writeByte(NULL)
            value is Boolean -> writeByte(if (value) TRUE else FALSE)
            value is Byte -> { writeByte(BYTE); writeByte(value.toInt()) }
            value is Short -> { writeByte(SHORT); writeShort(value.toInt()) }
            value is Int -> { writeByte(INT); writeSigned(value.toLong()) }
            value is Long -> { writeByte(LONG); writeSigned(value) }
            value is Float -> { writeByte(FLOAT); writeFloat(value) }
            value is Double -> { writeByte(DOUBLE); writeDouble(value) }
            value is Char -> { writeByte(CHAR); writeChar(value.code) }
            value is String -> { writeByte(STRING); writeText(value) }
            value is Instant -> { writeByte(INSTANT); writeInstant(value) }
            value is UUID -> {
                writeByte(UUID_)
                writeLong(value.mostSignificantBits)
                writeLong(value.leastSignificantBits)
            }
            value.javaClass == BigDecimal::class.java -> {
                writeByte(BIG_DECIMAL)
                writeInt((value as BigDecimal).scale())
                writeBytes(value.unscaledValue().toByteArray())
            }
            value.javaClass == BigInteger::class.java -> { writeByte(BIG_INTEGER); writeBytes((value as BigInteger).toByteArray()) }
            // Not for subclasses such as java.sql.Timestamp
            value.javaClass == Date::class.java -> { writeByte(DATE); writeSigned((value as Date).time) }
            value is LocalDate -> { writeByte(LOCAL_DATE); writeSigned(value.toEpochDay()) }
            value is LocalTime -> { writeByte(LOCAL_TIME); writeNumber(value.toNanoOfDay()) }
            value is LocalDateTime -> {
                writeByte(LOCAL_DATE_TIME)
                writeSigned(value.toLocalDate().toEpochDay())
                writeNumber(value.toLocalTime().toNanoOfDay())
            }
            value is Duration -> { writeByte(DURATION); writeSigned(value.seconds); writeNumber(value.nano.toLong()) }
            value is Buffer -> { writeByte(BUFFER); writeBytes(value.bytes) }
            value is JsonObject -> { writeByte(JSON_OBJECT); writeMap(value.map, depth) }
            value is JsonArray -> { writeByte(JSON_ARRAY); writeList(value.list, depth) }
            value is Map<*, *> -> { writeByte(MAP); writeMap(value, depth) }
            value is List<*> -> { writeByte(LIST); writeList(value, depth) }
            else -> writeOther(value, depth)
        }
    }

    private fun DataInputStream.readAny(): Any? = when (val type = readUnsignedByte()) {
        NULL -> null
        FALSE -> false
        TRUE -> true
        BYTE -> readByte()
        SHORT -> readShort()
        INT -> readSigned().toInt()
        LONG -> readSigned()
        FLOAT -> readFloat()
        DOUBLE -> readDouble()
        CHAR -> readChar()
        STRING -> readText()
        INSTANT -> readInstant()
        UUID_ -> UUID(readLong(), readLong())
        BIG_DECIMAL -> { val scale = readInt(); BigDecimal(BigInteger(readByteArray()), scale) }
        BIG_INTEGER -> BigInteger(readByteArray())
        DATE -> Date(readSigned())
        LOCAL_DATE -> LocalDate.ofEpochDay(readSigned())
        LOCAL_TIME -> LocalTime.ofNanoOfDay(readNumber())
        LOCAL_DATE_TIME -> LocalDateTime.of(LocalDate.ofEpochDay(readSigned()), LocalTime.ofNanoOfDay(readNumber()))
        DURATION -> Duration.ofSeconds(readSigned(), readNumber())
        BUFFER -> Buffer.buffer(readByteArray())
        JSON_OBJECT -> {
            val map = LinkedHashMap<String, Any?>()
            repeat(readSize()) { map[readAny() as String] = readAny() }
            JsonObject(map)
        }
        JSON_ARRAY -> JsonArray(readList())
        MAP -> {
            val map = LinkedHashMap<Any?, Any?>()
            repeat(readSize()) { map[readAny()] = readAny() }
            map
        }
        LIST -> readList()
        ARRAY -> readArray()
        OPC_UA -> OpcUaBinaryDecoder(DefaultEncodingContext.INSTANCE).setBuffer(Unpooled.wrappedBuffer(readByteArray())).decodeVariant().value
        SERIALIZED -> readByteArray().let { bytes -> javaSerialization { ObjectInputStream(ByteArrayInputStream(bytes)).use { it.readObject() } } }
        else -> throw IOException("Unknown type [$type]")
    }

    private fun DataOutputStream.writeMap(map: Map<*, *>, depth: Int) {
        writeNumber(map.size.toLong())
        map.forEach { (key, value) ->
            writeAny(key, depth + 1)
            writeAny(value, depth + 1)
        }
    }

    private fun DataOutputStream.writeList(list: List<*>, depth: Int) {
        writeNumber(list.size.toLong())
        list.forEach { writeAny(it, depth + 1) }
    }

    private fun DataInputStream.readList(): MutableList<Any?> {
        val size = readSize()
        val list = ArrayList<Any?>(size)
        repeat(size) { list.add(readAny()) }
        return list
    }

    private fun DataOutputStream.writeOther(value: Any, depth: Int) {
        var type: Class<*> = value.javaClass
        var dimensions = 0
        while (type.isArray) {
            type = type.componentType
            dimensions++
        }
        val arrayType = arrayTypes.indexOf(type)
        when {
            dimensions > 0 && arrayType >= 0 -> {
                writeByte(ARRAY)
                writeByte(dimensions)
                writeByte(arrayType)
                writeElements(value, depth)
            }
            // The types of Milo are not serializable, but they have a binary encoding
            type.packageName.startsWith("org.eclipse.milo.opcua.stack.core.types.builtin") -> {
                val buffer = Unpooled.buffer()
                OpcUaBinaryEncoder(DefaultEncodingContext.INSTANCE).setBuffer(buffer).encodeVariant(Variant(value))
                writeByte(OPC_UA)
                writeBytes(ByteBufUtil.getBytes(buffer))
            }
            value is Serializable -> {
                val bytes = ByteArrayOutputStream()
                javaSerialization { ObjectOutputStream(bytes).use { it.writeObject(value) } }
                writeByte(SERIALIZED)
                writeBytes(bytes.toByteArray())
            }
            else -> throw NotSerializableException(value.javaClass.name)
        }
    }

    // Native executables throw an error for classes that are not registered for serialization
    private fun <T> javaSerialization(block: () -> T): T = try {
        block()
    } catch (e: OutOfMemoryError) {
        throw e
    } catch (e: Error) {
        throw IOException("Java serialization failed [$e]", e)
    }

    private fun DataOutputStream.writeElements(array: Any, depth: Int) {
        writeNumber(java.lang.reflect.Array.getLength(array).toLong())
        when (array) {
            is ByteArray -> write(array)
            is BooleanArray -> array.forEach { writeBoolean(it) }
            is ShortArray -> array.forEach { writeShort(it.toInt()) }
            is IntArray -> array.forEach { writeInt(it) }
            is LongArray -> array.forEach { writeLong(it) }
            is FloatArray -> array.forEach { writeFloat(it) }
            is DoubleArray -> array.forEach { writeDouble(it) }
            is CharArray -> array.forEach { writeChar(it.code) }
            else -> (array as Array<*>).forEach { writeAny(it, depth + 1) }
        }
    }

    private fun DataInputStream.readArray(): Any {
        val dimensions = readUnsignedByte()
        var type = arrayTypes[readUnsignedByte()]
        repeat(dimensions - 1) { type = type.arrayType() }
        val array = java.lang.reflect.Array.newInstance(type, readSize())
        when (array) {
            is ByteArray -> readFully(array)
            is BooleanArray -> array.indices.forEach { array[it] = readBoolean() }
            is ShortArray -> array.indices.forEach { array[it] = readShort() }
            is IntArray -> array.indices.forEach { array[it] = readInt() }
            is LongArray -> array.indices.forEach { array[it] = readLong() }
            is FloatArray -> array.indices.forEach { array[it] = readFloat() }
            is DoubleArray -> array.indices.forEach { array[it] = readDouble() }
            is CharArray -> array.indices.forEach { array[it] = readChar() }
            else -> repeat(java.lang.reflect.Array.getLength(array)) { java.lang.reflect.Array.set(array, it, readAny()) }
        }
        return array
    }

    private fun DataOutputStream.writeInstant(value: Instant) {
        writeSigned(value.epochSecond)
        writeNumber(value.nano.toLong())
    }

    private fun DataInputStream.readInstant(): Instant = Instant.ofEpochSecond(readSigned(), readNumber())

    private fun DataOutputStream.writeBytes(bytes: ByteArray) {
        writeNumber(bytes.size.toLong())
        write(bytes)
    }

    private fun DataInputStream.readByteArray() = ByteArray(readSize()).also { readFully(it) }

    // The lowest bit of the length tells the character set, because UTF-8 can't hold unpaired surrogates
    private fun DataOutputStream.writeText(text: String) {
        val utf8 = text.toByteArray(Charsets.UTF_8)
        val exact = text.none { it.isSurrogate() } || String(utf8, Charsets.UTF_8) == text
        val bytes = if (exact) utf8 else ByteArray(text.length * 2) { (text[it / 2].code shr (if (it % 2 == 0) 8 else 0)).toByte() }
        writeNumber(bytes.size.toLong() * 2 + (if (exact) 0 else 1))
        write(bytes)
    }

    private fun DataInputStream.readText(): String {
        val header = readNumber()
        val bytes = ByteArray(checkSize(header ushr 1)).also { readFully(it) }
        return if (header and 1L == 0L) String(bytes, Charsets.UTF_8)
        else String(CharArray(bytes.size / 2) { ((bytes[it * 2].toInt() and 0xFF shl 8) or (bytes[it * 2 + 1].toInt() and 0xFF)).toChar() })
    }

    private fun DataOutputStream.writeSigned(value: Long) = writeNumber((value shl 1) xor (value shr 63))

    private fun DataInputStream.readSigned(): Long = readNumber().let { (it ushr 1) xor -(it and 1) }

    /** Seven bits per byte, small numbers need less space */
    private fun DataOutputStream.writeNumber(value: Long) {
        var rest = value
        while (rest and 0x7FL.inv() != 0L) {
            writeByte((rest.toInt() and 0x7F) or 0x80)
            rest = rest ushr 7
        }
        writeByte(rest.toInt())
    }

    private fun DataInputStream.readNumber(): Long {
        var value = 0L
        var shift = 0
        while (shift < 64) {
            val byte = readUnsignedByte()
            value = value or ((byte and 0x7F).toLong() shl shift)
            if (byte and 0x80 == 0) return value
            shift += 7
        }
        throw IOException("Invalid number")
    }

    private fun DataInputStream.readSize(): Int = checkSize(readNumber())

    // Every element needs at least one byte
    private fun DataInputStream.checkSize(size: Long): Int {
        if (size < 0 || size > available()) throw EOFException("Invalid size [$size]")
        return size.toInt()
    }
}
