package at.rocworks.gateway.core.logger

import at.rocworks.gateway.core.data.DataPoint
import java.io.ByteArrayInputStream
import java.io.ObjectInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Reads the disk queue file of the gateway up to version 1.38: read and write position, followed by records of
 * a length and a Java serialized data point. The length 0 marks the end, the next record is at the start again.
 */
internal class LoggerQueueOldFile private constructor(
    private val file: RandomAccessFile,
    private val readPosition: Long,
    private val writePosition: Long
) {
    companion object {
        private const val START = Int.SIZE_BYTES * 2L
        private const val STREAM_HEADER = 0xACED0005.toInt()
        private const val SCAN_SIZE = 65536

        /** Returns null when it is not such a file. */
        fun open(file: RandomAccessFile): LoggerQueueOldFile? {
            if (file.length() < START) return null
            file.seek(0)
            val readPosition = file.readInt().toLong()
            val writePosition = file.readInt().toLong()
            val valid = START..file.length()
            return if (readPosition in valid && writePosition in valid) LoggerQueueOldFile(file, readPosition, writePosition) else null
        }
    }

    var isDamaged = false
        private set

    fun records(): Sequence<DataPoint> =
        if (readPosition <= writePosition) records(readPosition, writePosition)
        else records(readPosition, file.length()) + records(START, writePosition)

    private fun records(start: Long, end: Long): Sequence<DataPoint> = sequence {
        var position = start
        while (position + Int.SIZE_BYTES <= end) {
            file.seek(position)
            val length = file.readInt()
            if (length == 0) break
            if (length < Int.SIZE_BYTES || length > end - position - Int.SIZE_BYTES || file.readInt() != STREAM_HEADER) {
                // The old version could overwrite values which were not written yet
                isDamaged = true
                position = findRecord(position + 1, end)
                continue
            }
            val bytes = ByteArray(length)
            file.seek(position + Int.SIZE_BYTES)
            file.readFully(bytes)
            val dp = deserialize(bytes)
            if (dp != null) {
                position += length + Int.SIZE_BYTES
                yield(dp)
            } else {
                isDamaged = true
                position = findRecord(position + 1, end)
            }
        }
    }

    // Damaged data can also end in an error, for example an OutOfMemoryError because of a wrong size
    private fun deserialize(bytes: ByteArray): DataPoint? = try {
        ObjectInputStream(ByteArrayInputStream(bytes)).use { it.readObject() as DataPoint }
    } catch (e: Throwable) {
        null
    }

    private fun findRecord(start: Long, end: Long): Long {
        var position = start
        while (position + Int.SIZE_BYTES * 2 <= end) {
            val block = ByteArray(minOf(SCAN_SIZE.toLong(), end - position).toInt())
            file.seek(position)
            file.readFully(block)
            val data = ByteBuffer.wrap(block)
            val last = block.size - Int.SIZE_BYTES * 2
            for (offset in 0..last) {
                if (data.getInt(offset + Int.SIZE_BYTES) == STREAM_HEADER
                    && data.getInt(offset) in Int.SIZE_BYTES..(end - position - offset - Int.SIZE_BYTES).toInt()) return position + offset
            }
            position += last + 1
        }
        return end
    }
}
