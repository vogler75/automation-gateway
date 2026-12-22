package at.rocworks.gateway

import org.apache.kafka.common.Uuid
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit.SECONDS

/** One local KRaft node with fresh storage for each test. */
internal class KafkaTestBroker(private val directory: File) {
    private val host = "127.0.0.1"
    private val log = File(directory, "broker.log")

    private fun start(vararg args: String): Process {
        val java = File(System.getProperty("java.home"), "bin/java")
        val libs = File(System.getProperty("kafka.test.libs"), "*")
        return ProcessBuilder(java.absolutePath, "-cp", libs.absolutePath, *args)
            .directory(directory)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
            .start()
    }

    private fun freePort() = ServerSocket(0, 1, InetAddress.getByName(host)).use { it.localPort }

    fun run(test: (Int) -> Unit) {
        val port = freePort()
        val controller = generateSequence { freePort() }.first { it != port }
        val config = File(directory, "server.properties")
        config.writeText("""
            process.roles=broker,controller
            node.id=1
            controller.quorum.bootstrap.servers=$host:$controller
            controller.listener.names=CONTROLLER
            listeners=PLAINTEXT://$host:$port,CONTROLLER://$host:$controller
            advertised.listeners=PLAINTEXT://$host:$port
            listener.security.protocol.map=CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT
            log.dirs=kafka-data
            offsets.topic.replication.factor=1
        """.trimIndent())

        val format = start("kafka.tools.StorageTool", "format", "--standalone",
            "-t", Uuid.randomUuid().toString(), "-c", config.name)
        try {
            check(format.waitFor(30, SECONDS) && format.exitValue() == 0) { log.readText() }
        } finally {
            if (format.isAlive) format.destroyForcibly().waitFor(5, SECONDS)
        }

        val broker = start("kafka.Kafka", config.name)
        try {
            val deadline = System.nanoTime() + SECONDS.toNanos(45)
            while (broker.isAlive && System.nanoTime() < deadline) {
                if ("Kafka Server started" in log.readText()) {
                    test(port)
                    return
                }
                Thread.sleep(100)
            }
            error("Kafka did not start: ${log.readText()}")
        } finally {
            broker.destroy()
            if (!broker.waitFor(5, SECONDS)) broker.destroyForcibly().waitFor(5, SECONDS)
        }
    }
}
