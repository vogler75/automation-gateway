import org.apache.plc4x.java.api.PlcConnection
import org.apache.plc4x.java.api.types.PlcResponseCode
import org.apache.plc4x.java.api.value.PlcValue
import java.util.concurrent.TimeUnit

/** What has to be considered when several tags are read with one request. Depends on the protocol driver of PLC4X. */
class Plc4xProtocol(url: String) {
    private companion object {
        val NUMBER = Regex("\\d+")
        val MODBUS_NUMBER = Regex("^(?:[a-z-]+:|\\dx)?(\\d+)")
        const val MODBUS_BLOCK = 120 // PLC4X reads up to 125 registers at once, and a value can have four
    }

    val isS7 = url.startsWith("s7", ignoreCase = true)
    private val isModbus = url.startsWith("modbus", ignoreCase = true)

    // The S7 driver of PLC4X 1.0.0 returns wrong values with code OK if a block of joined tags exceeds a PDU
    // (240 bytes or more). Ten values of up to 8 bytes always fit, including the gaps between them.
    val maxTags = if (isS7) 10 else Int.MAX_VALUE

    /** Returns the reason if PLC4X can't read this kind of address although it is valid. */
    fun unsupported(address: String): String? =
        if (isModbus && address.contains("STRING(", ignoreCase = true)) "PLC4X can't read Modbus strings with a length" else null

    /** Only tags of the same group share a request. The [name] is different for each tag. */
    fun groupOf(name: String, address: String) = when {
        isS7 && listOf("[", "STRING", "DTL").any { address.contains(it, ignoreCase = true) } -> "alone $name"
        // Units and register types are separate, because one of them may never answer
        isModbus -> (if (address.first().isDigit()) address.take(1) else address.substringBefore(':')) + address.substringAfter('{', "")
        else -> ""
    }

    /**
     * False if PLC4X could read the tags, and everything between them, with more than one message. With Modbus they are
     * sent one after the other, so each of them takes a round trip, and a request timeout if the unit doesn't answer.
     */
    fun isOneBlock(first: String, last: String): Boolean {
        if (!isModbus) return true
        if ('[' in first || '[' in last) return false
        val (start, end) = listOf(first, last).map { MODBUS_NUMBER.find(it)?.groupValues?.get(1)?.toIntOrNull() ?: return false }
        return end - start in 0..MODBUS_BLOCK
    }

    // S7 values which don't fit into a PDU are returned as raw bytes, whatever their type is
    fun isUndecoded(address: String, value: PlcValue) =
        isS7 && value.getObject() is ByteArray && !address.substringAfterLast(':').startsWith("BYTE", ignoreCase = true)

    /** This is how S7 reports a missing answer. */
    fun isUnanswered(connection: PlcConnection, started: Long, codes: List<PlcResponseCode>) =
        codes.all { it == PlcResponseCode.INTERNAL_ERROR } &&
            (!connection.isConnected || System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(1))

    /** Neighbours stay together if the numbers in the address are sorted by value. */
    fun sortKey(address: String) = address.replace(NUMBER) { it.value.padStart(10, '0') }
}
