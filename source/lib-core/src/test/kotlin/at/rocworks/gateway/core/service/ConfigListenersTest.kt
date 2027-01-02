package at.rocworks.gateway.core.service

import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Base64
import java.util.concurrent.TimeUnit

/** The environment variables of the listeners that change the configuration, with a process of its own. */
class ConfigListenersTest {
    @TempDir
    lateinit var directory: File
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val uploadPort = freePort()
    private val apiPort = freePort()
    private val mqttPort = freePort()
    private val output by lazy { File(directory, "output.txt") }
    private val config = "Servers: {Mqtt: [{Id: a, Host: 127.0.0.1, Port: $mqttPort}]}\n"
    private var process: Process? = null

    private fun freePort() = ServerSocket(0, 1, loopback).use { it.localPort }
    private fun isListening(port: Int, address: InetAddress = loopback) = try { Socket(address, port).close(); true } catch (e: IOException) { false }

    private fun start(vararg variables: Pair<String, String>) {
        process = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, "-Xmx512m", "-cp", System.getProperty("java.class.path"), GatewayProcess::class.java.name, "config")
            .directory(directory).redirectErrorStream(true).redirectOutput(output)
            .also {
                it.environment().keys.removeAll { key -> key.startsWith("GATEWAY_") || key in setOf("ADMIN_PASSWORD", "JWT_SECRET") }
                it.environment()["GATEWAY_CONFIG_HTTP"] = "$uploadPort"
                it.environment()["GATEWAY_CONFIG_PORT"] = "$apiPort"
                it.environment().putAll(variables)
            }.start()
    }

    @AfterEach
    fun close() {
        process?.destroyForcibly()?.waitFor(10, TimeUnit.SECONDS)
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (!condition()) {
            assertTrue(System.nanoTime() < end && process!!.isAlive) { "$what\n${output.readText()}" }
            Thread.sleep(50)
        }
    }

    @Test
    fun `without a password only the gateway starts`() {
        File(directory, "config.yaml").writeText(config)
        start()
        waitFor("gateway") { isListening(mqttPort) }
        waitFor("end of the start") { "Config GraphQL Server not started" in output.readText() }
        assertFalse(isListening(uploadPort) || isListening(apiPort))
        assertTrue(Regex("(SEVERE|ERROR).*\\R?.*ADMIN_PASSWORD is not set").containsMatchIn(output.readText())) { output.readText() }
    }

    @Test
    fun `the gateway waits for an upload of a missing file`() {
        start("ADMIN_PASSWORD" to "a-password", "GATEWAY_CONFIG_RETRY" to "1")
        waitFor("upload page") { isListening(uploadPort) }
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$uploadPort/upload")).header("Content-Type", "multipart/form-data; boundary=x")
            .header("Authorization", "Basic " + Base64.getEncoder().encodeToString("admin:a-password".toByteArray()))
            .POST(HttpRequest.BodyPublishers.ofString("--x\r\nContent-Disposition: form-data; name=\"file\"; filename=\"c.yaml\"\r\n\r\n$config\r\n--x--\r\n")).build()
        HttpClient.newHttpClient().use { assertEquals(200, it.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()) }
        waitFor("gateway") { isListening(mqttPort) }
        waitFor("configuration API") { isListening(apiPort) }
        InetAddress.getAllByName(InetAddress.getLocalHost().hostName).filter { !it.isLoopbackAddress }.forEach {
            assertFalse(isListening(uploadPort, it) || isListening(apiPort, it))
        }
        assertFalse("a-password" in output.readText())
    }

    @Test
    fun `the gateway continues if the ports are used`() {
        File(directory, "config.yaml").writeText(config)
        ServerSocket(uploadPort, 1, loopback).use {
            start("ADMIN_PASSWORD" to "a-password", "GATEWAY_CONFIG_PORT" to "$mqttPort") // the one of a component
            waitFor("gateway") { isListening(mqttPort) }
            waitFor("message") { "can't listen on 127.0.0.1:$mqttPort: The port is already used by MqttServer/a" in output.readText() }
            assertTrue("can't listen on 127.0.0.1:$uploadPort" in output.readText()) { output.readText() }
            assertTrue(process!!.isAlive)
        }
    }

    @Test
    fun `the page of a GraphQL server can change the configuration`() {
        val port = freePort()
        File(directory, "config.yaml").writeText("Servers: {GraphQL: [{Id: api, Host: 127.0.0.1, Port: $port, DashboardConfiguration: true}]}\n")
        start("ADMIN_PASSWORD" to "a-password", "GATEWAY_CONFIG_HTTP" to "", "GATEWAY_CONFIG_PORT" to "")
        waitFor("end of the start") { isListening(port) && "Config GraphQL Server not started" in output.readText() }
        HttpClient.newHttpClient().use { http ->
            fun post(path: String, body: String, token: String = ""): JsonObject {
                val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Content-Type", "application/json")
                    .header("Authorization", "Bearer $token").POST(HttpRequest.BodyPublishers.ofString(body)).build()
                return JsonObject(http.send(request, HttpResponse.BodyHandlers.ofString()).body())
            }
            val token = post("/auth/login", """{"username": "admin", "password": "a-password"}""").getString("access_token")
            val result = post("/ui/config", """{"query": "mutation { writeConfigurationToFile { ok message } }"}""", token)
            assertTrue(result.getJsonObject("data").getJsonObject("writeConfigurationToFile").getBoolean("ok")) { result.encode() }
        }
        assertTrue(File(directory, "config.yaml.bak").exists())
    }
}
