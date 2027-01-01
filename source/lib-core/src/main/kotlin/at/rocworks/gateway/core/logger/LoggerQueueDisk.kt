package at.rocworks.gateway.core.logger

import at.rocworks.gateway.core.data.DataPoint
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import java.util.logging.Logger
import kotlin.concurrent.withLock

class LoggerQueueDisk(
    id: String,
    private val logger: Logger,
    private val queueSize: Int,
    private val blockSize: Int,
    private val pollTimeout: Long,
    diskPath: String,
    private val onLost: (Int) -> Unit = {}
) : ILoggerQueue {
    private val bufferFile = File(diskPath, "$id.buf")
    private val temporaryFile = File(diskPath, "$id.buf.tmp")
    private val lockFile = File(diskPath, "$id.buf.lock")

    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()

    // Everything below is guarded by the lock, except the output block, which belongs to the writer thread
    private var ring: LoggerQueueRing? = null
    private var file: RandomAccessFile? = null
    private var fileLock: RandomAccessFile? = null
    private var lockedPath: String? = null

    private var rejectedSize = 0L // size of the last value which did not fit, 0 if the queue is not full
    private var rejectedCount = 0L

    private val outputBlock = arrayListOf<DataPoint>()

    private class Warning(var time: Long, var hidden: Int = 0)
    private val warnings = HashMap<String, Warning>()

    companion object {
        private const val MIN_FILE_SIZE = 1024
        private const val WARNING_INTERVAL_NANOS = 60_000_000_000L

        // Closing a file releases all locks which the process has on it (POSIX), also those of another
        // queue. So a second queue in the same process must be refused before it opens the lock file.
        private val lockedPaths = ConcurrentHashMap.newKeySet<String>()
    }

    /** Throws an [IOException] when the file can't be used, for example because another logger has it open. */
    override fun open() = lock.withLock {
        check(ring == null) { "Disk queue is already open" }
        outputBlock.clear()
        rejectedSize = 0
        rejectedCount = 0
        try {
            lockQueue()
            ring = openRing()
        } catch (e: Exception) {
            closeFiles()
            throw e
        }
        logger.info("Disk queue [$bufferFile] opened with [${ring?.used}] of [${ring?.fileSize}] bytes in use")
    }

    override fun close() = lock.withLock {
        try {
            ring?.sync()
        } catch (e: IOException) {
            logger.warning("Error closing disk queue [${e.message}]")
        }
        ring = null
        closeFiles()
    }

    private fun closeFiles() {
        listOf(file, fileLock).forEach {
            try {
                it?.close()
            } catch (e: IOException) {
                logger.warning("Error closing disk queue [${e.message}]")
            }
        }
        file = null
        fileLock = null
        lockedPath?.let { lockedPaths.remove(it) }
        lockedPath = null
    }

    // A separate file, because the queue file gets replaced when it is converted
    private fun lockQueue() {
        val path = lockFile.canonicalPath
        if (!lockedPaths.add(path)) throw IOException("[$bufferFile] is used by another logger")
        lockedPath = path
        val access = RandomAccessFile(lockFile, "rw")
        fileLock = access
        val locked = try {
            access.channel.tryLock() != null
        } catch (e: OverlappingFileLockException) {
            false
        } catch (e: IOException) {
            logger.warning("Disk queue [$bufferFile] can't be locked, make sure that no other gateway uses it [${e.message}]")
            true
        }
        if (!locked) throw IOException("[$bufferFile] is used by another logger")
    }

    private fun openRing(): LoggerQueueRing {
        Files.deleteIfExists(temporaryFile.toPath())
        if (bufferFile.length() > 0) {
            val current = RandomAccessFile(bufferFile, "rw").also { file = it }
            val ring = LoggerQueueRing.open(current, logger)
            when {
                ring == null -> convertOldFile(current)?.let { return it }
                ring.fileSize == wantedSize() -> return ring
                ring.used + LoggerQueueRing.HEADER_SIZE > wantedSize() -> {
                    logger.warning("QueueSize [$queueSize] is too small for the values in the disk queue, keep the size of [${ring.fileSize}] bytes")
                    return ring
                }
                else -> {
                    logger.info("Change the size of the disk queue from [${ring.fileSize}] to [${wantedSize()}] bytes")
                    return replaceFile { target -> ring.copyTo(target) { wantedSize() } }
                }
            }
            current.close()
            val unreadable = unreadableFile()
            Files.move(bufferFile.toPath(), unreadable.toPath())
            logger.severe("The disk queue is not readable, start with an empty one. The file was renamed to [$unreadable]")
        }
        return replaceFile { target -> LoggerQueueRing.create(target, logger, emptySequence()) { wantedSize() } }
    }

    private fun wantedSize(): Long = maxOf(queueSize, MIN_FILE_SIZE).toLong()

    private fun convertOldFile(current: RandomAccessFile): LoggerQueueRing? {
        val oldFile = LoggerQueueOldFile.open(current) ?: return null
        val oldSize = current.length()
        var count = 0
        var lost = 0
        logger.info("Convert the disk queue to the new file format...")
        return replaceFile { target ->
            val records = oldFile.records().mapNotNull {
                try {
                    LoggerQueueCodec.encode(it).also { count++ }
                } catch (e: Exception) {
                    lost++
                    null
                }
            }
            val ring = LoggerQueueRing.create(target, logger, records) { needed ->
                if (needed <= wantedSize()) wantedSize()
                else maxOf(oldSize, needed).also {
                    logger.warning("QueueSize [$queueSize] is too small for the values in the disk queue, use [$it] bytes")
                }
            }
            if (oldFile.isDamaged || lost > 0) {
                val unreadable = unreadableFile()
                Files.copy(bufferFile.toPath(), unreadable.toPath())
                logger.warning("Some values of the old disk queue are not readable. A copy of the file was kept as [$unreadable]")
            }
            logger.info("Converted [$count] values of the disk queue")
            ring
        }
    }

    // The new file is complete before it takes the place of the current one
    private fun replaceFile(create: (RandomAccessFile) -> LoggerQueueRing): LoggerQueueRing {
        try {
            RandomAccessFile(temporaryFile, "rw").use { create(it) }
            file?.close() // Windows can't replace open files
            Files.move(temporaryFile.toPath(), bufferFile.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            temporaryFile.delete()
            throw e
        }
        val current = RandomAccessFile(bufferFile, "rw").also { file = it }
        return LoggerQueueRing.open(current, logger) ?: throw IOException("[$bufferFile] is not readable")
    }

    private fun unreadableFile(): File =
        generateSequence(1) { it + 1 }.map { File("$bufferFile.unreadable-$it") }.first { !it.exists() }

    override val isSizeInBytes get() = true
    override val isPersistent get() = true

    override fun isQueueFull(): Boolean = lock.withLock { rejectedSize > 0 }

    override fun getCapacity(): Int = lock.withLock { ring?.fileSize?.toInt() ?: queueSize }

    /** Bytes of the values which are not committed yet */
    override fun getSize(): Int = lock.withLock { ring?.used?.toInt() ?: 0 }

    override fun add(dp: DataPoint) {
        val data = try {
            LoggerQueueCodec.encode(dp)
        } catch (e: Exception) {
            onLost(1)
            lock.withLock { warn("encode") { "Value of [${dp.topic.topicName}] with type [${dp.value.dataTypeName()}] can't be stored in the disk queue [$e]" } }
            return
        }
        lock.withLock {
            val ring = this.ring
            if (ring == null) {
                onLost(1)
                warn("closed") { "Disk queue is not open, value of [${dp.topic.topicName}] discarded" }
            } else if (!ring.fits(data)) {
                onLost(1)
                warn("size") { "Value of [${dp.topic.topicName}] with [${data.size}] bytes is larger than the disk queue, value discarded" }
            } else try {
                if (ring.append(data)) {
                    notEmpty.signal()
                } else {
                    if (rejectedSize == 0L) logger.warning("Logger write queue is full! [${ring.used}]")
                    rejectedSize = (data.size + LoggerQueueRing.RECORD_HEADER_SIZE).toLong()
                    rejectedCount++
                    onLost(1)
                }
            } catch (e: IOException) {
                onLost(1)
                warn("write") { "Error writing to the disk queue, value of [${dp.topic.topicName}] discarded [${e.message}]" }
            }
        }
    }

    override fun pollBlock(handler: (DataPoint) -> Unit): Int {
        if (outputBlock.isNotEmpty()) {
            logger.warning("Repeat last data block in one second...")
            Thread.sleep(1000)
            logger.warning("Repeat last data block.")
            outputBlock.forEach(handler)
            return outputBlock.size
        } else {
            var point: DataPoint? = pollWait()
            while (point != null) {
                if (point.value.sourceTime.epochSecond > 0) {
                    outputBlock.add(point)
                    handler(point)
                } else onLost(1)
                point = if (outputBlock.size < blockSize) pollNoWait() else null
            }
            // The logger only commits blocks with values, but skipped values need space too
            if (outputBlock.isEmpty()) pollCommit()
            return outputBlock.size
        }
    }

    override fun extendBlock(maxCount: Int, handler: (DataPoint) -> Unit): Int {
        var count = 0
        while (count < maxCount) {
            val point = pollNoWait() ?: break
            if (point.value.sourceTime.epochSecond > 0) {
                outputBlock.add(point)
                handler(point)
                count++
            } else onLost(1)
        }
        return count
    }

    private fun pollWait(): DataPoint? = lock.withLock {
        dequeue() ?: run {
            notEmpty.await(pollTimeout, TimeUnit.MILLISECONDS)
            dequeue()
        }
    }

    private fun pollNoWait(): DataPoint? = lock.withLock { dequeue() }

    private fun dequeue(): DataPoint? {
        try {
            while (true) {
                val data = ring?.next() ?: return null
                try {
                    return LoggerQueueCodec.decode(data)
                } catch (e: Exception) {
                    onLost(1)
                    warn("decode") { "Skipped a value of the disk queue which is not readable [$e]" }
                }
            }
        } catch (e: IOException) {
            warn("read") { "Error reading from the disk queue [${e.message}]" }
            return null
        }
    }

    override fun pollCommit() {
        outputBlock.clear()
        lock.withLock {
            val ring = this.ring ?: return
            try {
                ring.commit()
            } catch (e: IOException) {
                // The next commit includes these values
                warn("commit") { "Error writing to the disk queue [${e.message}]" }
            }
            if (rejectedSize > 0 && ring.free >= rejectedSize) {
                logger.warning("Logger write queue not full anymore. [${ring.used}] Discarded values: [$rejectedCount]")
                rejectedSize = 0
                rejectedCount = 0
            }
        }
    }

    // Problems of single values can occur with every value, so don't log each of them
    private fun warn(kind: String, message: () -> String) {
        val now = System.nanoTime()
        val last = warnings[kind]
        if (last != null && now - last.time < WARNING_INTERVAL_NANOS) {
            last.hidden++
        } else {
            val hidden = if (last != null && last.hidden > 0) " (${last.hidden} more since the last message)" else ""
            logger.warning(message() + hidden)
            warnings[kind] = Warning(now)
        }
    }
}
