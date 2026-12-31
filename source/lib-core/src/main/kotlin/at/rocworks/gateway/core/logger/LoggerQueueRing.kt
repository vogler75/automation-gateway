package at.rocworks.gateway.core.logger

import java.io.EOFException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.logging.Logger
import java.util.zip.CRC32

/**
 * Ring buffer of byte records in a file. Not thread safe.
 *
 * The file starts with two header slots, which are written in turn, so one of them is always complete.
 * The positions in the header only ever grow, the place in the file is the position modulo the capacity.
 * So an empty ring (commit = write) can't be mistaken for a full one (write - commit = capacity).
 *
 * A record is its length, the checksum of the data, the checksum of the record header and the data. The
 * checksum of the record header includes the position, so old data of a previous round is never taken for a record.
 */
internal class LoggerQueueRing private constructor(
    private val file: RandomAccessFile,
    private val logger: Logger,
    private val capacity: Long,
    private var sequence: Long,
    private var commitPosition: Long,
    private var writePosition: Long
) {
    private var readPosition = commitPosition

    private class Header(val capacity: Long, val sequence: Long, val commitPosition: Long, val writePosition: Long)

    companion object {
        private const val MAGIC = -0x1b8b8a9aadba8a3L // negative, so that the old format can't start with it
        private const val VERSION = 1
        private const val SLOT_SIZE = 64
        private const val SLOT_USED = Long.SIZE_BYTES * 5 + Int.SIZE_BYTES * 2
        const val HEADER_SIZE = SLOT_SIZE * 2
        const val RECORD_HEADER_SIZE = Int.SIZE_BYTES * 3
        private const val SCAN_SIZE = 65536

        /**
         * Writes a new file with the given records. The size of the file depends on the space they need,
         * which is known at the end only.
         */
        fun create(file: RandomAccessFile, logger: Logger, records: Sequence<ByteArray>, fileSize: (Long) -> Long): LoggerQueueRing {
            val ring = LoggerQueueRing(file, logger, Long.MAX_VALUE, 0, 0, 0)
            records.forEach {
                ring.writeRing(ring.writePosition, ring.recordOf(it))
                ring.writePosition += it.size + RECORD_HEADER_SIZE
            }
            val size = fileSize(ring.writePosition + HEADER_SIZE)
            require(size >= ring.writePosition + HEADER_SIZE && size > HEADER_SIZE) { "Disk queue file is too small" }
            file.setLength(size)
            return LoggerQueueRing(file, logger, size - HEADER_SIZE, 0, 0, ring.writePosition).also { result ->
                repeat(2) { result.writeHeader(result.commitPosition, result.writePosition) }
                file.fd.sync()
            }
        }

        /** Returns null when the file has no valid header. */
        fun open(file: RandomAccessFile, logger: Logger): LoggerQueueRing? {
            if (file.length() < HEADER_SIZE) return null
            val bytes = ByteArray(HEADER_SIZE)
            file.seek(0)
            file.readFully(bytes)
            val headers = listOf(0, SLOT_SIZE).mapNotNull { readHeader(ByteBuffer.wrap(bytes, it, SLOT_USED).slice()) }
            val header = headers.maxByOrNull { it.sequence } ?: return null
            if (headers.size < 2) logger.warning("One of the two headers of the disk queue is damaged, continue with the other one.")
            if (file.length() != header.capacity + HEADER_SIZE) {
                logger.warning("The disk queue file has [${file.length()}] instead of [${header.capacity + HEADER_SIZE}] bytes, values can be missing.")
                file.setLength(header.capacity + HEADER_SIZE)
            }
            return LoggerQueueRing(file, logger, header.capacity, header.sequence, header.commitPosition, header.writePosition)
                .also { it.findNewerRecords() }
        }

        private fun readHeader(slot: ByteBuffer): Header? {
            if (slot.getLong() != MAGIC || slot.getInt() != VERSION) return null
            val header = Header(slot.getLong(), slot.getLong(), slot.getLong(), slot.getLong())
            return if (slot.getInt() == checksum(slot.array(), slot.arrayOffset(), SLOT_USED - Int.SIZE_BYTES)
                && header.capacity > 0
                && header.commitPosition >= 0
                && header.writePosition - header.commitPosition in 0..header.capacity) header else null
        }

        private fun checksum(bytes: ByteArray, offset: Int, length: Int): Int =
            CRC32().also { it.update(bytes, offset, length) }.value.toInt()

        private fun headerChecksum(position: Long, length: Int, dataChecksum: Int): Int {
            val bytes = ByteBuffer.allocate(Long.SIZE_BYTES + Int.SIZE_BYTES * 2)
            bytes.putLong(position).putInt(length).putInt(dataChecksum)
            return checksum(bytes.array(), 0, bytes.capacity())
        }
    }

    val fileSize: Long get() = capacity + HEADER_SIZE

    /** Bytes of all records which are not committed */
    val used: Long get() = writePosition - commitPosition

    val free: Long get() = capacity - used

    fun fits(data: ByteArray): Boolean = data.size + RECORD_HEADER_SIZE <= capacity

    /** Returns false when there is not enough space. */
    fun append(data: ByteArray): Boolean {
        val size = data.size + RECORD_HEADER_SIZE
        if (size > free) return false
        writeRing(writePosition, recordOf(data))
        writeHeader(commitPosition, writePosition + size)
        writePosition += size
        return true
    }

    /** Returns the next record, or null when there is none. Damaged records are skipped. */
    fun next(): ByteArray? {
        while (readPosition < writePosition) {
            val header = ByteBuffer.wrap(readRing(readPosition, minOf(RECORD_HEADER_SIZE.toLong(), writePosition - readPosition).toInt()))
            val length = if (header.remaining() == RECORD_HEADER_SIZE) recordLength(header, readPosition, writePosition) else null
            if (length == null) {
                val position = findRecord(readPosition + 1)
                logger.warning("The disk queue is damaged, skipped [${position - readPosition}] bytes.")
                readPosition = position
            } else {
                val data = readRing(readPosition + RECORD_HEADER_SIZE, length)
                readPosition += length + RECORD_HEADER_SIZE
                if (checksum(data, 0, length) == header.getInt(Int.SIZE_BYTES)) return data
                logger.warning("The disk queue is damaged, skipped one value.")
            }
        }
        return null
    }

    /** Releases the space of all records that were read. */
    fun commit() {
        if (commitPosition != readPosition) {
            writeHeader(readPosition, writePosition)
            commitPosition = readPosition
        }
    }

    /** Copies the records which are not committed. */
    fun copyTo(target: RandomAccessFile, fileSize: (Long) -> Long): LoggerQueueRing =
        create(target, logger, generateSequence { next() }, fileSize)

    // After a power failure the header on the disk can be older than the records
    private fun findNewerRecords() {
        val limit = commitPosition + capacity
        var position = writePosition
        while (position + RECORD_HEADER_SIZE < limit) {
            val header = ByteBuffer.wrap(readRing(position, RECORD_HEADER_SIZE))
            val length = recordLength(header, position, limit) ?: break
            if (checksum(readRing(position + RECORD_HEADER_SIZE, length), 0, length) != header.getInt(Int.SIZE_BYTES)) break
            position += length + RECORD_HEADER_SIZE
        }
        if (position != writePosition) {
            writeHeader(commitPosition, position)
            writePosition = position
        }
    }

    private fun recordOf(data: ByteArray): ByteArray {
        val dataChecksum = checksum(data, 0, data.size)
        return ByteBuffer.allocate(data.size + RECORD_HEADER_SIZE)
            .putInt(data.size)
            .putInt(dataChecksum)
            .putInt(headerChecksum(writePosition, data.size, dataChecksum))
            .put(data)
            .array()
    }

    private fun recordLength(header: ByteBuffer, position: Long, end: Long): Int? {
        val offset = header.position()
        val length = header.getInt(offset)
        return if (length > 0
            && length <= end - position - RECORD_HEADER_SIZE
            && header.getInt(offset + Int.SIZE_BYTES * 2) == headerChecksum(position, length, header.getInt(offset + Int.SIZE_BYTES))) length else null
    }

    private fun findRecord(start: Long): Long {
        var position = start
        while (position + RECORD_HEADER_SIZE < writePosition) {
            val block = ByteBuffer.wrap(readRing(position, minOf(SCAN_SIZE.toLong(), writePosition - position).toInt()))
            val last = block.capacity() - RECORD_HEADER_SIZE
            for (offset in 0..last) {
                block.position(offset)
                if (recordLength(block, position + offset, writePosition) != null) return position + offset
            }
            position += last + 1
        }
        return writePosition
    }

    private fun writeHeader(commit: Long, write: Long) {
        val slot = ByteBuffer.allocate(SLOT_USED)
        slot.putLong(MAGIC).putInt(VERSION).putLong(capacity).putLong(sequence + 1).putLong(commit).putLong(write)
        slot.putInt(checksum(slot.array(), 0, slot.position()))
        file.seek((sequence + 1) % 2 * SLOT_SIZE)
        file.write(slot.array())
        sequence++
    }

    private fun writeRing(position: Long, data: ByteArray) {
        val offset = position % capacity
        val first = minOf(data.size.toLong(), capacity - offset).toInt()
        file.seek(HEADER_SIZE + offset)
        file.write(data, 0, first)
        if (first < data.size) {
            file.seek(HEADER_SIZE.toLong())
            file.write(data, first, data.size - first)
        }
    }

    private fun readRing(position: Long, length: Int): ByteArray {
        val data = ByteArray(length)
        val offset = position % capacity
        val first = minOf(length.toLong(), capacity - offset).toInt()
        file.seek(HEADER_SIZE + offset)
        readOrZero(data, 0, first)
        if (first < length) {
            file.seek(HEADER_SIZE.toLong())
            readOrZero(data, first, length - first)
        }
        return data
    }

    // Missing data at the end of a truncated file is handled like damaged data
    private fun readOrZero(data: ByteArray, offset: Int, length: Int) {
        try {
            file.readFully(data, offset, length)
        } catch (e: EOFException) {
            data.fill(0, offset, offset + length)
        }
    }

    fun sync() = file.fd.sync()
}
