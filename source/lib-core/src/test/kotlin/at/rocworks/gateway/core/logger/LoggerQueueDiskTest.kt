package at.rocworks.gateway.core.logger

import at.rocworks.gateway.core.data.BrowsePath
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.time.Instant
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.concurrent.thread
import kotlin.random.Random

class LoggerQueueDiskTest {
    @TempDir
    lateinit var directory: File

    private val messages = CopyOnWriteArrayList<String>()
    private val logger = Logger.getAnonymousLogger().also {
        it.useParentHandlers = false
        it.addHandler(object : Handler() {
            override fun publish(record: LogRecord) { messages.add(record.message) }
            override fun flush() {}
            override fun close() {}
        })
    }
    private val queues = mutableListOf<LoggerQueueDisk>()

    @AfterEach
    fun close() = queues.forEach { it.close() }

    private fun queue(size: Int = 65536, blockSize: Int = 100, path: File = directory) =
        LoggerQueueDisk("test", logger, size, blockSize, 0, path.path).also { queues.add(it) }

    private fun open(size: Int = 65536, blockSize: Int = 100, path: File = directory) = queue(size, blockSize, path).also { it.open() }

    private val bufferFile get() = File(directory, "test.buf")

    private fun point(value: Any?) = DataPoint(
        Topic.parseTopic("opc/demo/node/ns=2;s=Tag"),
        TopicValue(value, "Good", Instant.ofEpochSecond(1_700_000_000, 123_456_789), Instant.ofEpochSecond(1_700_000_001, 1))
    )

    private fun LoggerQueueDisk.poll(): List<Any?> = mutableListOf<Any?>().also { list -> pollBlock { list.add(it.value.value) } }

    private fun LoggerQueueDisk.drain(): List<Any?> {
        val result = mutableListOf<Any?>()
        while (true) {
            val block = poll()
            if (block.isEmpty()) return result
            result.addAll(block)
            pollCommit()
        }
    }

    /** What another process finds after this one was killed */
    private fun crash(name: String): File = File(directory, name).also {
        it.mkdir()
        bufferFile.copyTo(File(it, "test.buf"), overwrite = true)
    }

    private fun randomText(random: Random, max: Int) = "x".repeat(random.nextInt(max)) + random.nextInt()

    @Test
    fun keepsRunningOverManyRounds() {
        for (size in 2000..2060) {
            val random = Random(size)
            val queue = open(size, path = File(directory, "$size").also { it.mkdir() })
            repeat(300) {
                val value = randomText(random, 300)
                queue.add(point(value))
                assertEquals(listOf<Any?>(value), queue.poll())
                queue.pollCommit()
                assertEquals(0, queue.getSize())
            }
            queue.close()
        }
        assertFalse(messages.any { it.contains("damaged") || it.contains("Error") }, messages.toString())
    }

    @Test
    fun behavesLikeTheModel() {
        for (seed in 1..60) {
            val random = Random(seed)
            val path = File(directory, "$seed").also { it.mkdir() }
            val size = random.nextInt(1024, 8192)
            var queue = open(size, random.nextInt(1, 20), path)
            val waiting = ArrayDeque<Any?>() // accepted but not read
            val block = ArrayDeque<Any?>() // read but not committed
            repeat(1500) { step ->
                when (random.nextInt(10)) {
                    in 0..4 -> {
                        val value = randomText(random, 400)
                        val data = LoggerQueueCodec.encode(point(value)).size + LoggerQueueRing.RECORD_HEADER_SIZE
                        val before = queue.getSize()
                        queue.add(point(value))
                        if (before + data <= size - LoggerQueueRing.HEADER_SIZE) {
                            assertEquals(before + data, queue.getSize(), "seed $seed step $step")
                            waiting.add(value)
                        } else {
                            assertEquals(before, queue.getSize(), "seed $seed step $step")
                            assertTrue(queue.isQueueFull())
                        }
                    }
                    in 5..6 -> if (block.isEmpty()) {
                        val values = queue.poll()
                        assertEquals(waiting.take(values.size), values, "seed $seed step $step")
                        assertEquals(waiting.isEmpty(), values.isEmpty())
                        repeat(values.size) { block.add(waiting.removeFirst()) }
                    }
                    in 7..8 -> {
                        queue.pollCommit()
                        block.clear()
                        if (waiting.isEmpty()) {
                            assertEquals(0, queue.getSize())
                            assertFalse(queue.isQueueFull())
                        }
                    }
                    else -> {
                        val target = File(path, "$step").also { it.mkdir() }
                        if (random.nextBoolean()) queue.close() // otherwise a crash
                        File(path, "test.buf").copyTo(File(target, "test.buf"))
                        queue.close()
                        File(target, "test.buf").copyTo(File(path, "test.buf"), overwrite = true)
                        target.deleteRecursively()
                        queue = open(size, random.nextInt(1, 20), path)
                        while (block.isNotEmpty()) waiting.addFirst(block.removeLast())
                    }
                }
            }
            queue.close()
            queue = open(size, 20, path)
            assertEquals(block + waiting, queue.drain(), "seed $seed")
            queue.close()
        }
        assertFalse(messages.any { it.contains("damaged") || it.contains("Error") }, messages.toString())
    }

    @Test
    fun rejectsNewValuesWhenFull() {
        val queue = open(4096)
        repeat(200) { queue.add(point("value $it")) }
        assertTrue(queue.isQueueFull())
        assertTrue(queue.getSize() <= queue.getCapacity())
        assertEquals(1, messages.count { it.contains("queue is full") })

        val first = queue.poll()
        assertTrue(queue.isQueueFull(), "values which are not committed still need their space")
        queue.pollCommit()
        assertFalse(queue.isQueueFull())
        assertEquals(1, messages.count { it.contains("not full anymore") && it.contains("[${200 - first.size}]") }, messages.toString())
        assertEquals(List(first.size) { "value $it" }, first)

        queue.add(point("next"))
        assertEquals(listOf<Any?>("next"), queue.drain())
    }

    @Test
    fun rejectsAValueLargerThanTheFile() {
        val queue = open(4096)
        queue.add(point("x".repeat(5000)))
        queue.add(point("small"))
        assertFalse(queue.isQueueFull())
        assertEquals(1, messages.count { it.contains("larger than the disk queue") })
        assertEquals(listOf<Any?>("small"), queue.drain())
    }

    @Test
    fun keepsValuesOverARestart() {
        var queue = open()
        repeat(10) { queue.add(point(it)) }
        queue.close()
        queue = open()
        assertEquals(List(10) { it }, queue.drain())
        queue.close()
        assertEquals(emptyList<Any?>(), open().drain())
    }

    @Test
    fun repeatsValuesAfterACrashBetweenReadAndCommit() {
        val queue = open(4096, blockSize = 5)
        repeat(10) { queue.add(point("value $it")) }
        assertEquals(5, queue.poll().size)
        repeat(200) { queue.add(point("more $it")) } // must not overwrite the block
        val afterRead = open(4096, path = crash("read")).drain()
        assertEquals(List(10) { "value $it" }, afterRead.take(10))

        queue.pollCommit()
        assertEquals(afterRead.drop(5), open(4096, path = crash("commit")).drain())
    }

    @Test
    fun extendsABlockWhichIsNotCommitted() {
        val queue = open(blockSize = 2)
        (1..5).forEach { queue.add(point(it)) }
        assertEquals(listOf<Any?>(1, 2), queue.poll())
        val added = mutableListOf<Any?>()
        assertEquals(2, queue.extendBlock(2) { added.add(it.value.value) })
        assertEquals(listOf<Any?>(3, 4), added)
        assertEquals(listOf<Any?>(1, 2, 3, 4), queue.poll())
        val crashed = open(path = crash("extended"))
        assertEquals(listOf<Any?>(1, 2, 3, 4, 5), crashed.drain())
        queue.pollCommit()
        assertEquals(listOf<Any?>(5), queue.drain())
        assertEquals(0, queue.extendBlock(2) {})
    }

    @Test
    fun surviveAnIncompleteHeader() {
        val queue = open()
        queue.add(point("first"))
        queue.add(point("second"))
        queue.poll()
        for (slot in 0..1) {
            val path = crash("header$slot")
            RandomAccessFile(File(path, "test.buf"), "rw").use { it.seek(slot * 64 + 20L); it.write(ByteArray(20) { 1 }) }
            val restarted = open(path = path)
            assertEquals(listOf<Any?>("first", "second"), restarted.drain())
            restarted.add(point("third"))
            restarted.close()
            assertEquals(listOf<Any?>("third"), open(path = path).drain())
        }
    }

    @Test
    fun startsEmptyWithoutAReadableHeader() {
        listOf(ByteArray(65536), ByteArray(65536) { -1 }, ByteArray(3), "some text of somebody else".toByteArray()).forEachIndexed { i, content ->
            val path = File(directory, "$i").also { it.mkdir() }
            File(path, "test.buf").writeBytes(content)
            val queue = open(path = path)
            assertTrue(content.contentEquals(File(path, "test.buf.unreadable-1").readBytes()))
            queue.add(point(i))
            assertEquals(listOf<Any?>(i), queue.drain())
        }
        assertEquals(4, messages.count { it.contains("not readable") })
    }

    @Test
    fun skipsDamagedValues() {
        val queue = open(8192)
        val sizes = (0 until 20).map { queue.add(point("value $it")); queue.getSize() }
        queue.close()
        val original = bufferFile.readBytes()
        val random = Random(1)
        repeat(300) {
            val damaged = original.copyOf()
            val position = random.nextInt(sizes.last())
            damaged[LoggerQueueRing.HEADER_SIZE + position] = (damaged[LoggerQueueRing.HEADER_SIZE + position] + 1).toByte()
            bufferFile.writeBytes(damaged)
            val lost = sizes.indexOfFirst { end -> position < end }
            val restarted = open(8192)
            assertEquals((0 until 20).filter { it != lost }.map { "value $it" }, restarted.drain(), "position $position")
            assertEquals(0, restarted.getSize())
            restarted.close()
        }
    }

    @Test
    fun neverGetsStuckWithRandomDamage() {
        val queue = open(4096)
        repeat(100) { queue.add(point("value $it")) }
        queue.close()
        val original = bufferFile.readBytes()
        for (seed in 1..200) {
            val random = Random(seed)
            val damaged = if (random.nextInt(4) == 0) original.copyOf(random.nextInt(original.size)) else original.copyOf()
            repeat(random.nextInt(1, 30)) { if (damaged.isNotEmpty()) damaged[random.nextInt(damaged.size)] = random.nextInt().toByte() }
            bufferFile.writeBytes(damaged)
            val restarted = open(4096)
            restarted.drain()
            assertEquals(0, restarted.getSize(), "seed $seed")
            repeat(50) {
                restarted.add(point("x".repeat(random.nextInt(200))))
                assertEquals(1, restarted.drain().size, "seed $seed")
            }
            restarted.close()
        }
    }

    @Test
    fun releasesSkippedValues() {
        val queue = open(4096)
        val point = point("no time")
        repeat(500) {
            queue.add(point.copy(value = point.value.copy(sourceTime = Instant.EPOCH)))
            assertEquals(0, queue.pollBlock { })
        }
        assertEquals(0, queue.getSize())
        assertFalse(queue.isQueueFull())
    }

    @Test
    fun logsAndDropsWhatCanNotBeStored() {
        val queue = open()
        repeat(3) { queue.add(point(Any())) }
        val cyclic = JsonObject().also { it.put("self", it) }
        queue.add(point(cyclic))
        queue.add(point(1))
        assertEquals(1, messages.count { it.contains("can't be stored") })
        assertEquals(listOf<Any?>(1), queue.drain())
    }

    @Test
    fun changesTheSizeWithoutLosingValues() {
        var queue = open(8192)
        repeat(30) { queue.add(point("value $it")) }
        assertEquals(30, queue.poll().size)
        queue.pollCommit()
        val values = List(40) { "next $it" } // the values pass the end of the file
        values.forEach { queue.add(point(it)) }
        queue.close()

        queue = open(20000)
        assertEquals(20000, queue.getCapacity())
        assertEquals(20000, bufferFile.length())
        queue.close()

        queue = open(2048)
        assertEquals(20000, queue.getCapacity())
        assertTrue(messages.any { it.contains("too small") })
        assertEquals(values, queue.drain())
        queue.close()

        queue = open(2048)
        assertEquals(2048, bufferFile.length())
        queue.add(point("last"))
        assertEquals(listOf<Any?>("last"), queue.drain())
    }

    private fun oldFile() = javaClass.getResource("/disk-queue-1.38.1.buf")!!.readBytes()

    // The file was written by version 1.38.1: 16 KB, the values 0 to 5 are committed, the values 6 to 13 pass the end of the file
    private fun oldPoint(i: Int) = DataPoint(
        if (i % 2 == 0) Topic("opc/demo/path/Objects/Line/#", Topic.SystemType.Opc, "demo", Topic.TopicType.Path, "Objects/Line/#",
            "ns=2;s=Tag$i", Topic.Format.Json, BrowsePath(listOf("Objects", "Line", "Tag$i")))
        else Topic.parseTopic("opc/demo/node/ns=2;s=Tag$i"),
        TopicValue(
            when (i % 4) { 0 -> i * 1.5; 1 -> "text $i"; 2 -> i.toLong(); else -> Date(1_700_000_000_000 + i) },
            "Good",
            Instant.ofEpochSecond(1_700_000_000L + i, 123_456_789),
            Instant.ofEpochSecond(1_700_000_001L + i, 987_654_321)
        )
    )

    private fun LoggerQueueDisk.drainPoints() = mutableListOf<DataPoint>().also { list -> pollBlock { list.add(it) }; pollCommit() }

    @Test
    fun convertsTheOldFormat() {
        for (size in listOf(16384, 65536, 1024)) {
            bufferFile.writeBytes(oldFile())
            File(directory, "test.buf.tmp").writeText("left over by a crash")
            var queue = open(size)
            assertEquals(if (size == 1024) 16384 else size, queue.getCapacity())
            queue.close()
            queue = open(size)
            assertEquals((6..13).map { oldPoint(it) }, queue.drainPoints())
            queue.close()
            assertEquals(setOf("test.buf", "test.buf.lock"), directory.list()!!.toSet())
        }
    }

    @Test
    fun convertsADamagedOldFile() {
        val content = oldFile()
        val start = 7647 // position of value 6
        for (i in start until start + 100) content[i] = 99
        bufferFile.writeBytes(content)
        val queue = open(16384)
        assertEquals((7..13).map { oldPoint(it) }, queue.drainPoints())
        assertTrue(content.contentEquals(File(directory, "test.buf.unreadable-1").readBytes()))
    }

    @Test
    fun onlyOneQueueUsesTheFile() {
        val first = open()
        val second = queue()
        assertTrue(assertThrows(IOException::class.java) { second.open() }.message!!.contains("used by another logger"))
        first.add(point(1))
        first.close()
        second.open()
        assertEquals(listOf<Any?>(1), second.drain())
    }

    /** Tries to lock the file given as argument, in a process of its own */
    object OtherProcess {
        @JvmStatic
        fun main(args: Array<String>) {
            val locked = RandomAccessFile(args[0], "rw").use { it.channel.tryLock() != null }
            println(if (locked) "free" else "locked")
        }
    }

    private fun lockSeenByAnotherProcess(): String {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(
            java, "-cp", System.getProperty("java.class.path"), OtherProcess::class.java.name, File(directory, "test.buf.lock").path
        ).redirectErrorStream(true).start()
        return process.inputStream.bufferedReader().readText().trim().also { process.waitFor() }
    }

    @Test
    fun aRefusedQueueKeepsTheLockOfTheFirstOne() {
        val first = open()
        val second = queue()
        assertThrows(IOException::class.java) { second.open() }
        second.close()
        assertEquals("locked", lockSeenByAnotherProcess())
        first.close()
        assertEquals("free", lockSeenByAnotherProcess())
    }

    @Test
    fun ignoresCallsWhenItIsNotOpen() {
        val queue = open()
        queue.add(point(1))
        assertEquals(listOf<Any?>(1), queue.poll())
        queue.close()
        assertDoesNotThrow {
            queue.add(point(2))
            queue.pollCommit()
            queue.close()
        }
        assertEquals(0, queue.poll().size)
        assertEquals(0, queue.getSize())
        assertFalse(queue.isQueueFull())
        queue.open()
        assertEquals(listOf<Any?>(1), queue.drain(), "the commit after the close must have no effect")
    }

    @Test
    fun waitsForValues() {
        val queue = LoggerQueueDisk("test", logger, 65536, 10, 50, directory.path).also { queues.add(it); it.open() }
        repeat(100) { queue.add(point(it)) }
        assertEquals(100, queue.drain().size)
        // Values of the past must not make the next polls return at once
        val start = System.nanoTime()
        repeat(4) { queue.poll() }
        assertTrue(System.nanoTime() - start >= 190_000_000)
    }

    @Test
    fun writesAndReadsAtTheSameTime() {
        val queue = open(1_000_000)
        val count = 20000
        val writer = thread {
            repeat(count) {
                while (queue.getSize() > 900_000) Thread.sleep(1)
                queue.add(point(it))
            }
        }
        val values = mutableListOf<Any?>()
        val end = System.nanoTime() + 30_000_000_000
        while (values.size < count && System.nanoTime() < end) {
            values.addAll(queue.poll())
            queue.pollCommit()
        }
        writer.join()
        assertEquals(List(count) { it }, values)
    }
}
