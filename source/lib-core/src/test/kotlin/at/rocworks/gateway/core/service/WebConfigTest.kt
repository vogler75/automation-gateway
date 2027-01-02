package at.rocworks.gateway.core.service

import at.rocworks.gateway.core.config.ConfigFile
import at.rocworks.gateway.core.config.ConfigLogin
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.http.HttpMethod
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.readText

/** The page to upload a configuration file. */
class WebConfigTest {
    @TempDir
    lateinit var directory: Path
    private val vertx = Vertx.vertx()
    private val http = vertx.createHttpClient()
    private val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
    private val file by lazy { directory.resolve("config.yaml") }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS)
    private fun deploy() = vertx.deployVerticle(WebConfig(ConfigLogin(vertx, "pä:w", null), port) { ConfigFile(file) }).get()

    @AfterEach
    fun close() {
        vertx.close().get()
    }

    private fun basic(password: String) = "Authorization" to "Basic " + Base64.getEncoder().encodeToString("admin:$password".toByteArray())

    private fun send(method: HttpMethod, path: String, body: String, vararg headers: Pair<String, String>): Pair<Int, String> =
        http.request(method, port, "127.0.0.1", path).compose { request ->
            headers.forEach { request.putHeader(it.first, it.second) }
            request.send(body)
        }.compose { response -> response.body().map { response.statusCode() to it.toString() } }.get()

    private fun part(content: String, fileName: String = "a.yaml") =
        "--x\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$fileName\"\r\nContent-Type: text/plain\r\n\r\n$content\r\n"

    private fun upload(parts: String, vararg headers: Pair<String, String> = arrayOf(basic("pä:w"))) =
        send(HttpMethod.POST, "/upload", "$parts--x--\r\n", "Content-Type" to "multipart/form-data; boundary=x", *headers)

    private val valid = "# my file\nDrivers:\n  Mqtt:\n    - Id: a\n"

    @Test
    fun `a file can be uploaded with the login`() {
        deploy()
        val page = send(HttpMethod.GET, "/", "", basic("pä:w"))
        assertEquals(200, page.first)
        assertTrue("multipart/form-data" in page.second)
        upload(part(valid)).let { assertEquals(200, it.first) { it.second } }
        assertEquals(valid, file.readText())
        assertEquals(200, upload(part("Loggers: {}")).first)
        assertEquals("Loggers: {}", file.readText())
        assertEquals(listOf("config.yaml", "config.yaml.bak"), Files.list(directory).use { files -> files.map { it.fileName.toString() }.sorted().toList() })
    }

    @Test
    fun `nothing is possible without the login`() {
        deploy()
        assertEquals(401, send(HttpMethod.GET, "/", "").first)
        assertEquals(401, upload(part(valid), "X" to "y").first)
        assertEquals(401, upload(part(valid), "Authorization" to "Basic ???").first)
        repeat(5) { assertEquals(401, upload(part(valid), basic("x$it")).first) }
        assertEquals(429, upload(part(valid)).first)
        assertFalse(file.exists())
        assertFalse(Path.of("config").exists() || Path.of("file-uploads").resolve("a.yaml").exists())
    }

    @Test
    fun `forms of other sites are refused`() {
        deploy()
        assertEquals(403, upload(part(valid), basic("pä:w"), "Origin" to "http://evil.example").first)
        assertEquals(403, upload(part(valid), basic("pä:w"), "Origin" to "null").first)
        assertFalse(file.exists())
        assertEquals(200, upload(part(valid), basic("pä:w"), "Origin" to "http://127.0.0.1:$port").first)
    }

    @Test
    fun `wrong uploads change nothing`() {
        deploy()
        upload(part(valid))
        assertEquals(400, upload("").first)
        assertEquals(400, upload("--x\r\nContent-Disposition: form-data; name=\"a\"\r\n\r\nb\r\n").first)
        assertEquals(400, upload(part("", "")).first)
        assertEquals(400, send(HttpMethod.POST, "/upload", "text", basic("pä:w")).first)
        assertEquals(400, send(HttpMethod.POST, "/upload", "text", basic("pä:w"), "Content-Type" to "multipart/form-data").first)
        upload(part("Drivers: {<b>: 1}")).let {
            assertEquals(400, it.first)
            assertTrue("Drivers.&lt;b>" in it.second) { it.second }
        }
        assertEquals(413, upload(part("x".repeat(WebConfig.MAX_FILE_SIZE + 1))).first)
        assertEquals(413, upload(part("x".repeat(WebConfig.MAX_FILE_SIZE + 100_000))).first)
        assertEquals(valid, file.readText())
        assertEquals(200, upload(part(valid + "#".repeat(1_900_000))).first)
    }

    @Test
    fun `a used port is an error`() {
        ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use {
            assertThrows(ExecutionException::class.java) { deploy() }
        }
        deploy()
    }
}
