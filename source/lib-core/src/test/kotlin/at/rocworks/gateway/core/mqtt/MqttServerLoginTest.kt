package at.rocworks.gateway.core.mqtt

import at.rocworks.gateway.core.service.ComponentLogger
import io.netty.handler.codec.mqtt.MqttConnectReturnCode
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.json.JsonObject
import io.vertx.mqtt.MqttClient
import io.vertx.mqtt.MqttClientOptions
import io.vertx.mqtt.MqttConnectionException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

class MqttServerLoginTest {
    private val vertx = Vertx.vertx()
    private val port = ServerSocket(0).use { it.localPort }
    private val id = "login" + System.nanoTime()

    @BeforeEach
    fun start() {
        val config = JsonObject().put("Id", id).put("Host", "127.0.0.1").put("Port", port).put("Username", "user").put("Password", "right")
        vertx.deployVerticle(MqttServer(config)).get()
    }

    @AfterEach
    fun close() {
        vertx.close().get()
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)

    private fun connect(username: String, password: String) =
        MqttClient.create(vertx, MqttClientOptions().setUsername(username).setPassword(password)).connect(port, "127.0.0.1").get()

    private fun log() = ComponentLogger.getMessages("MqttServer", id, 0).joinToString("\n") { it.message }

    @Test
    fun `the right login is accepted`() {
        assertEquals(MqttConnectReturnCode.CONNECTION_ACCEPTED, connect("user", "right").code())
    }

    @Test
    fun `a wrong login gets an answer and its password is not logged`() {
        val error = assertThrows(ExecutionException::class.java) { connect("user", "almost-right") }.cause
        assertEquals(MqttConnectReturnCode.CONNECTION_REFUSED_BAD_USER_NAME_OR_PASSWORD, (error as MqttConnectionException).code())
        assertTrue(log().contains("Unauthorized access! [user]")) { log() }
        assertFalse(log().contains("almost-right")) { log() }
    }

    /** The codes of MQTT 5 are different, and the client of Vert.x only speaks 3.1.1. */
    @ParameterizedTest
    @ValueSource(ints = [4, 5])
    fun `the answer has the code of the protocol version and the connection is closed`(version: Int) {
        fun text(value: String) = byteArrayOf(0, value.length.toByte()) + value.toByteArray()
        val properties = if (version == 5) byteArrayOf(0) else byteArrayOf()
        val body = text("MQTT") + byteArrayOf(version.toByte(), 0xC2.toByte(), 0, 30) + properties + text("c") + text("user") + text("wrong")
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 10_000
            socket.getOutputStream().write(byteArrayOf(0x10, body.size.toByte()) + body)
            val answer = socket.getInputStream().readAllBytes() // until the server closes the connection
            assertEquals(0x20, answer[0].toInt())
            assertEquals(if (version == 5) 0x86 else 4, answer[3].toInt() and 0xFF)
        }
    }
}
