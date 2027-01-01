import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** A TCP device on the loopback interface which can be switched off, on again and muted. */
abstract class FakeDevice : AutoCloseable {
    private val host = InetAddress.getLoopbackAddress()
    private val sockets = CopyOnWriteArrayList<Socket>()
    private var server = ServerSocket(0, 50, host)
    private lateinit var acceptor: Thread
    val port = server.localPort
    val connections = AtomicInteger()
    val reads = AtomicInteger()
    @Volatile var mute = false

    /** The open connections stay open, but only new ones get answers. */
    fun muteOpenConnections() = muted.addAll(sockets)
    private val muted = CopyOnWriteArrayList<Socket>()

    init {
        listen()
    }

    private fun listen() {
        val current = server
        acceptor = thread(isDaemon = true) {
            untilClosed {
                while (true) {
                    val socket = current.accept()
                    connections.incrementAndGet()
                    sockets.add(socket)
                    thread(isDaemon = true) {
                        untilClosed {
                            socket.use { serve(DataInputStream(it.getInputStream()), it.getOutputStream()) { mute || socket in muted } }
                        }
                    }
                }
            }
        }
    }

    private fun untilClosed(action: () -> Unit) {
        try {
            action()
        } catch (_: IOException) {
            // the socket was closed
        }
    }

    fun switchOff() {
        server.close()
        acceptor.join() // the port is in use until accept() has returned
        sockets.forEach { it.close() }
        sockets.clear()
    }

    fun switchOn() {
        server = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(host, port))
        }
        listen()
    }

    override fun close() = switchOff()

    protected abstract fun serve(input: DataInputStream, output: OutputStream, isMute: () -> Boolean)

    protected fun bytes(write: DataOutputStream.() -> Unit): ByteArray =
        ByteArrayOutputStream().also { DataOutputStream(it).write() }.toByteArray()

    protected fun ByteArray.u8(index: Int) = this[index].toInt() and 0xFF
    protected fun ByteArray.u16(index: Int) = (u8(index) shl 8) or u8(index + 1)
}

/** Modbus TCP with holding registers. Like a real device it rejects a block with a single unknown register. */
class FakeModbus : FakeDevice() {
    val registers = ConcurrentHashMap<Int, Int>() // number as in the address, so it starts with 1
    val written = CopyOnWriteArrayList<Int>() // numbers of the registers
    val muteUnits: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    @Volatile var muteFunction = -1
    @Volatile var brokenUnit = -1 // answers like a gateway whose serial device doesn't respond
    @Volatile var brokenDelay = 300L
    @Volatile var answerDelay = 0L
    val busyAnswers = AtomicInteger() // number of requests to refuse with "device busy"
    val requestsByUnit = ConcurrentHashMap<Int, AtomicInteger>()

    override fun serve(input: DataInputStream, output: OutputStream, isMute: () -> Boolean) {
        while (true) {
            val header = input.readNBytes(7)
            if (header.size < 7) return
            val request = input.readNBytes(header.u16(4) - 1)
            reads.incrementAndGet()
            requestsByUnit.computeIfAbsent(header.u8(6)) { AtomicInteger() }.incrementAndGet()
            if (isMute() || header.u8(6) in muteUnits || request.u8(0) == muteFunction) continue
            Thread.sleep(answerDelay)
            val refusal = when {
                header.u8(6) == brokenUnit -> 11.also { Thread.sleep(brokenDelay) }
                busyAnswers.getAndUpdate { maxOf(0, it - 1) } > 0 -> 6
                else -> 0
            }
            val write = request.u8(0) == 6 || request.u8(0) == 16
            val numbers = (1..if (request.u8(0) == 6) 1 else request.u16(3)).map { request.u16(1) + it }
            val values = numbers.map { registers[it] }
            val response = bytes {
                if (refusal == 0 && null !in values && write) {
                    numbers.forEachIndexed { index, number ->
                        registers[number] = request.u16(if (request.u8(0) == 6) 3 else 6 + index * 2)
                        written.add(number)
                    }
                    write(request, 0, 5)
                } else if (refusal > 0 || null in values) {
                    writeByte(request.u8(0) or 0x80)
                    writeByte(if (refusal > 0) refusal else 2) // illegal data address
                } else {
                    writeByte(request.u8(0))
                    writeByte(values.size * 2)
                    values.forEach { writeShort(it!!) }
                }
            }
            output.write(bytes {
                write(header, 0, 4)
                writeShort(response.size + 1)
                writeByte(header.u8(6))
                write(response)
            })
        }
    }
}

/** S7 with a PDU size of 240 bytes, like an S7-1200. Each data block consists of 16 bit words. */
class FakeS7 : FakeDevice() {
    val blocks = ConcurrentHashMap<Int, IntArray>()

    override fun serve(input: DataInputStream, output: OutputStream, isMute: () -> Boolean) {
        while (true) {
            val header = input.readNBytes(4)
            if (header.size < 4) return
            val packet = input.readNBytes(header.u16(2) - 4)
            when (packet.u8(1) and 0xF0) {
                0xE0 -> send(output, bytes { // connection request -> confirm
                    writeByte(packet.u8(0))
                    writeByte(0xD0)
                    write(packet, 4, 2)
                    writeShort(1)
                    write(packet, 6, packet.size - 6)
                })
                0xF0 -> {
                    val message = packet.copyOfRange(3, packet.size)
                    if (message.u8(1) != 1) continue
                    when (message.u8(10)) {
                        0xF0 -> reply(output, message, bytes { // setup communication
                            writeShort(0xF000); writeShort(1); writeShort(1); writeShort(240)
                        }, ByteArray(0))
                        0x04 -> {
                            reads.incrementAndGet()
                            if (!isMute()) reply(output, message, byteArrayOf(4, message[11]), readItems(message))
                        }
                    }
                }
            }
        }
    }

    private fun readItems(message: ByteArray) = bytes {
        for (item in 0 until message.u8(11)) {
            val at = 12 + item * 12
            val elementSize = if (message.u8(at + 3) in 1..3) 1 else if (message.u8(at + 3) in 4..5) 2 else 4
            val length = message.u16(at + 4) * elementSize
            val start = ((message.u8(at + 9) shl 16) or message.u16(at + 10)) / 8
            val words = blocks[message.u16(at + 6)]
            if (size() % 2 == 1) writeByte(0)
            if (words == null || start + length > words.size * 2) {
                writeInt(0x0A000000) // object doesn't exist
            } else {
                writeShort(0xFF04)
                writeShort(length * 8)
                for (i in start until start + length) writeByte(if (i % 2 == 0) words[i / 2] shr 8 else words[i / 2])
            }
        }
    }

    private fun reply(output: OutputStream, request: ByteArray, parameter: ByteArray, data: ByteArray) {
        send(output, bytes {
            writeByte(2); writeShort(0xF080)
            writeShort(0x3203); writeShort(0)
            write(request, 4, 2)
            writeShort(parameter.size); writeShort(data.size); writeShort(0)
            write(parameter); write(data)
        })
    }

    private fun send(output: OutputStream, packet: ByteArray) =
        output.write(bytes { writeShort(0x0300); writeShort(packet.size + 4); write(packet) })
}
