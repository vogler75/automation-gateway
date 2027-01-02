package at.rocworks.gateway.core.config

import at.rocworks.gateway.core.auth.AuthService
import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.graphql.ConfigServer
import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.Component.ComponentType
import at.rocworks.gateway.core.service.ComponentException
import at.rocworks.gateway.core.service.ComponentHandler
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** The configuration API over HTTP. */
class ConfigApiTest {
    private class TestClock(@Volatile var now: Instant) : Clock() {
        override fun instant() = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?) = this
    }

    private companion object {
        const val PASSWORD = "config-pw"
        const val SECRET = "0123456789012345678901234567890123456789"
    }

    @TempDir
    lateinit var directory: Path
    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val http = vertx.createHttpClient()
    private val clock = TestClock(Instant.now())
    private val login = ConfigLogin(vertx, PASSWORD, SECRET, clock)
    private val port = freePort()
    private val id = "c" + System.nanoTime()
    private val file by lazy { directory.resolve("gateway.yaml") }
    private val handler by lazy { ComponentHandler(vertx, JsonObject().put("Extra", 1), Component::defaultFactory) }

    private val log = CopyOnWriteArrayList<String>()
    private val logHandler = object : Handler() {
        override fun publish(record: LogRecord) { log.add(record.message) }
        override fun flush() {}
        override fun close() {}
    }.also { Logger.getLogger("").addHandler(it) }

    private fun freePort() = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS)

    private fun start() {
        file.writeText("# comment\nExtra: 1\n")
        vertx.deployVerticle(ConfigServer(ConfigService(vertx, handler, ConfigFile(file)), login, port)).get()
    }

    @AfterEach
    fun close() {
        ComponentHandler.getAllComponents().forEach { handler.deleteComponent(it.type, it.id) } // the list is shared by all handlers
        vertx.close().get()
        Logger.getLogger("").removeHandler(logHandler)
    }

    private fun request(text: String, token: String? = null, headers: Map<String, String> = emptyMap(), path: String = "/graphql"): Pair<Int, String> =
        http.request(io.vertx.core.http.HttpMethod.POST, port, "127.0.0.1", path).compose { request ->
            request.putHeader("Content-Type", "application/json")
            token?.let { request.putHeader("Authorization", it) }
            headers.forEach { request.putHeader(it.key, it.value) }
            request.send(JsonObject().put("query", text).encode())
        }.compose { response -> response.body().map { response.statusCode() to it.toString() } }.get()

    private fun query(text: String, token: String?) = JsonObject(request(text, token).second)
    private fun result(text: String, token: String? = this.token): JsonObject =
        query("mutation { r: $text }", token).let { it.getJsonObject("data")?.getJsonObject("r") ?: throw AssertionError(it.encode()) }

    private fun tryLogin(password: String, user: String = "admin") = result("""createAccessToken(username: "$user", password: "$password") { ok code message }""", null)
    private val token by lazy { tryLogin(PASSWORD).also { assertTrue(it.getBoolean("ok")) { it.encode() } }.getString("message") }
    private fun isAccepted(token: String?) = query("{ getComponents { id } }", token).let { !it.containsKey("errors") }

    private fun quote(config: JsonObject) = JsonObject().put("x", config.encode()).encode().removePrefix("{\"x\":").removeSuffix("}")
    private fun create(type: ComponentType, config: JsonObject) = result("createComponent(type: $type, config: ${quote(config)}) { ok code message id }")
    private fun update(config: JsonObject, type: ComponentType = ComponentType.MqttServer) = result("updateComponent(type: $type, id: \"$id\", config: ${quote(config)}) { ok code message }")
    private fun command(name: String, id: String = this.id) = result("$name(type: MqttServer, id: \"$id\") { ok code message }")
    private fun server(port: Int = freePort()) = JsonObject().put("Id", id).put("Host", "127.0.0.1").put("Port", port)

    private fun assertFailed(code: Int, text: String, result: JsonObject) {
        assertEquals(false, result.getBoolean("ok")) { result.encode() }
        assertEquals(code, result.getInteger("code")) { result.encode() }
        assertTrue(text in result.getString("message")) { result.encode() }
    }
    private fun assertOk(result: JsonObject) = assertTrue(result.getBoolean("ok") && result.getInteger("code") == 0) { result.encode() }

    @Test
    fun `only the right password gives a token`() {
        start()
        assertFailed(8, "Wrong user name or password", tryLogin("x"))
        assertFailed(8, "Wrong user name or password", tryLogin(PASSWORD, "joe"))
        assertFailed(8, "Wrong user name or password", tryLogin(""))
        assertTrue(isAccepted(token))
        assertTrue(isAccepted("Bearer $token"))
        assertFalse(log.any { PASSWORD in it || token in it })
    }

    @Test
    fun `nothing is possible without the token of an administrator`() {
        start()
        login.users.addUser("joe", "pw", setOf("viewer", "operator")).get()
        assertFailed(8, "Wrong", tryLogin("pw", "joe"))
        val viewer = login.users.authenticate("joe", "pw").get().accessToken
        val data = AuthService(vertx, SECRET, adminPassword = "x").authenticate("admin", "x").get().accessToken // of the data API
        val id = "(type: MqttServer, id: \"a\")"
        listOf(null, "x", viewer, data).forEach { token ->
            listOf("{ getComponents { id } }", "{ getMessages$id { message } }",
                "mutation { createComponent(type: MqttServer, config: \"{}\") { ok } }", "mutation { updateComponent(type: MqttServer, id: \"a\", config: \"{}\") { ok } }",
                "mutation { deleteComponent$id { ok } }", "mutation { enableComponent$id { ok } }", "mutation { disableComponent$id { ok } }",
                "mutation { writeConfigurationToFile { ok } }"
            ).forEach {
                val (_, answer) = request(it, token)
                assertTrue("Unauthorized!" in answer) { "$it $answer" }
            }
        }
        assertEquals("# comment\nExtra: 1\n", file.readText())
    }

    @Test
    fun `a deleted or old token is not valid anymore`() {
        start()
        val other = tryLogin(PASSWORD).getString("message")
        assertOk(result("deleteAccessToken(token: \"$token\") { ok code }", null))
        assertFalse(isAccepted(token))
        assertEquals(false, result("deleteAccessToken(token: \"$token\") { ok code }", null).getBoolean("ok"))
        assertTrue(isAccepted(other))
        clock.now = clock.now.plusSeconds(31 * 60)
        assertFalse(isAccepted(other))
    }

    @Test
    fun `too many wrong logins have to wait`() {
        start()
        val answers = query("mutation { ${(1..8).joinToString(" ") { "a$it: createAccessToken(username: \"admin\", password: \"$it\") { code }" }} }", null)
        assertEquals(3, answers.getJsonObject("data").count { (it.value as JsonObject).getInteger("code") == 9 })
        assertFailed(9, "Too many", tryLogin(PASSWORD))
        clock.now = clock.now.plusSeconds(61)
        repeat(7) { assertOk(tryLogin(PASSWORD)) }
    }

    @Test
    fun `an unsafe password or secret is refused`() {
        listOf(null, "", " ", "changeme").forEach { assertTrue("ADMIN_PASSWORD" in assertThrows(IllegalArgumentException::class.java) { ConfigLogin(vertx, it, null) }.message!!) }
        assertTrue("JWT_SECRET" in assertThrows(IllegalArgumentException::class.java) { ConfigLogin(vertx, "x", "short") }.message!!)
        val token = ConfigLogin(vertx, PASSWORD, null).login("a", "admin", PASSWORD).get()
        assertFalse(ConfigLogin(vertx, PASSWORD, null).isAdmin(token).get()) // each process has its own secret
        assertTrue(ConfigLogin(vertx, PASSWORD, SECRET).isAdmin(ConfigLogin(vertx, PASSWORD, SECRET).login("a", "admin", PASSWORD).get()).get())
    }

    @Test
    fun `pages of other sites can't send requests`() {
        start()
        fun status(vararg headers: Pair<String, String>) = listOf("/graphql", "/admin/api").map { request("{ __typename }", token, headers.toMap(), it).first }.distinct().single()
        assertEquals(403, status("Origin" to "http://evil.example"))
        assertEquals(403, status("Origin" to "http://127.0.0.1:1"))
        assertEquals(403, status("Origin" to "null"))
        assertEquals(403, status("Sec-Fetch-Site" to "cross-site"))
        assertEquals(200, status("Origin" to "http://127.0.0.1:$port"))
        assertEquals(200, status("Origin" to "electron://altair", "Sec-Fetch-Site" to "cross-site"))
        assertEquals(200, status())
    }

    @Test
    fun `all types of components are known`() {
        start()
        val types = query("{ __type(name: \"ComponentType\") { enumValues { name } } }", null).getJsonObject("data").getJsonObject("__type").getJsonArray("enumValues").map { (it as JsonObject).getString("name") }
        assertEquals(ComponentType.entries.map { it.name }.toSet() - "None", types.toSet())
    }

    @Test
    fun `a component is created, changed, disabled, enabled and deleted`() {
        start()
        val created = create(ComponentType.MqttServer, server().put("Password", "s3cret").put("Username", "u"))
        assertOk(created)
        assertEquals(id, created.getString("id"))
        fun component() = query("{ getComponents(id: \"$id\") { __typename type status config messages(last: 0) { time level name message } } }", token).getJsonObject("data").getJsonArray("getComponents").single() as JsonObject
        val config = JsonObject(component().getString("config"))
        assertEquals("***", config.getString("Password"))
        assertEquals("ServerComponent", component().getString("__typename"))
        assertTrue(component().getJsonArray("messages").size() > 0)
        assertEquals(component().getJsonArray("messages"), query("{ getMessages(type: MqttServer, id: \"$id\", last: 0) { time level name message } }", token).getJsonObject("data").getJsonArray("getMessages"))

        val port = freePort()
        assertOk(update(config.put("Port", port)))
        val stored = { handler.getConfig().getJsonObject("Servers").getJsonArray("Mqtt").getJsonObject(0) }
        assertEquals("s3cret", stored().getString("Password"))
        assertEquals(port, stored().getInteger("Port"))
        assertOk(command("disableComponent"))
        assertEquals("Disabled", component().getString("status"))
        ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).close()
        assertOk(command("enableComponent"))
        assertEquals("Enabled", component().getString("status"))
        assertOk(command("deleteComponent"))
        assertEquals("""{"data":{"getComponents":[]}}""", query("{ getComponents(id: \"$id\") { id } }", token).encode())
    }

    @Test
    fun `failures are not ok and have a reason without secrets`() {
        start()
        listOf("deleteComponent", "enableComponent", "disableComponent").forEach { assertFailed(1, "no component", command(it)) }
        assertFailed(1, "no component", update(server()))
        assertFailed(4, "JSON", result("createComponent(type: MqttServer, config: \"{s3cret\") { ok code message }"))
        assertFailed(4, "Port", create(ComponentType.MqttServer, server().put("Port", "abc")))
        assertFailed(4, "Password", create(ComponentType.MqttServer, server().put("Password", "***")))
        assertFailed(3, "KafkaLogger", create(ComponentType.KafkaLogger, JsonObject().put("Id", id)))
        assertFailed(4, "the configuration API", create(ComponentType.MqttServer, server(port)))
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use {
            assertFailed(5, "use", create(ComponentType.MqttServer, server(it.localPort)))
        }
        assertEquals(emptyList<Any>(), handler.getComponents())
        assertOk(create(ComponentType.MqttServer, server()))
        assertFailed(2, "already", create(ComponentType.MqttServer, server()))
        assertFailed(4, "Id", update(server().put("Id", "other")))
        assertFalse(log.any { "s3cret" in it })
    }

    @Test
    fun `a driver that can't connect yet is ok`() {
        start()
        assertOk(create(ComponentType.MqttDriver, server()))
    }

    @Test
    fun `the configuration is saved to the loaded file`() {
        start()
        assertOk(create(ComponentType.MqttServer, server().put("Password", "s3cret")))
        assertEquals("# comment\nExtra: 1\n", file.readText()) // only on request
        val result = result("writeConfigurationToFile { ok code message }")
        assertOk(result)
        assertTrue("Comments" in result.getString("message") && "gateway.yaml.bak" in result.getString("message")) { result.encode() }
        assertTrue(file.readText().let { it.startsWith("Extra: 1\n") && "Password: s3cret" in it }) { file.readText() }
        assertEquals("# comment\nExtra: 1\n", directory.resolve("gateway.yaml.bak").readText())
    }

    @Test
    fun `a failed save is not ok`() {
        start()
        directory.toFile().deleteRecursively()
        assertFailed(10, "can't be written", result("writeConfigurationToFile { ok code message }"))
        directory.toFile().mkdirs()
    }

    @Test
    fun `a used port is an error`() {
        fun fails(text: String) {
            val server = ConfigServer(ConfigService(vertx, handler, ConfigFile(file)), login, port)
            val error = assertThrows(ExecutionException::class.java) { vertx.deployVerticle(server).get() }
            assertTrue(text in error.message!!) { "$error" }
            assertTrue(log.any { "can't listen on 127.0.0.1:$port" in it }) { "$log" }
            log.clear()
        }
        ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use { fails("use") }
        handler.createComponent(ComponentType.MqttServer, server(port)).get()
        fails("MqttServer/$id") // Vert.x would share the port
        handler.deleteComponent(ComponentType.MqttServer, id).get()
        start()
        fails("the configuration API")
    }

    @Test
    fun `many logins at the same time are checked one after the other`() {
        fun codes(passwords: List<String>, address: String) = passwords.map { login.login(address, "admin", it) }.map { login ->
            login.transform { Future.succeededFuture((it.cause() as? ComponentException)?.error) }.get()
        }
        assertEquals(List(8) { null }, codes(List(8) { PASSWORD }, "a"))
        val wrong = codes(List(20) { "x" }, "a")
        assertEquals(5, wrong.count { it == ComponentException.Error.LoginFailed }) { "$wrong" }
        assertEquals(15, wrong.count { it == ComponentException.Error.TooManyLogins }) { "$wrong" }
        assertEquals(listOf(ComponentException.Error.TooManyLogins), codes(listOf(PASSWORD), "a"))
        assertEquals(listOf(null), codes(listOf(PASSWORD), "b"))
        assertEquals(20, codes(List(30) { PASSWORD }, "b").count { it == null }) // the others do not wait
    }

    @Test
    fun `a login is answered in the context of its caller`() {
        val contexts = List(3) { vertx.orCreateContext }
        val results = contexts.map { context ->
            Future.future<Boolean> { promise ->
                context.runOnContext { login.login("a", "admin", PASSWORD).onComplete { promise.complete(Vertx.currentContext() === context) } }
            }
        }
        assertEquals(listOf(true, true, true), results.map { it.get() })
    }

    @Test
    fun `a new password makes the old tokens invalid`() {
        val token = login.login("a", "admin", PASSWORD).get()
        assertTrue(ConfigLogin(vertx, PASSWORD, SECRET, clock).isAdmin(token).get())
        assertFalse(ConfigLogin(vertx, "new-pw", SECRET, clock).isAdmin(token).get())
    }

    @Test
    fun `a masked password is not sent to another address`() {
        start()
        val driver = server().put("Password", "s3cret").put("Username", "u")
        assertOk(create(ComponentType.MqttDriver, driver))
        assertFailed(4, "Enter Password again, because Port has changed", update(driver.copy().put("Password", "***").put("Port", freePort()), ComponentType.MqttDriver))
        assertEquals(driver.getInteger("Port"), handler.getConfig().getJsonObject("Drivers").getJsonArray("Mqtt").getJsonObject(0).getInteger("Port"))
        assertOk(update(driver.copy().put("Password", "***").put("LogLevel", "WARNING"), ComponentType.MqttDriver))
        assertOk(update(driver.copy().put("Port", freePort()), ComponentType.MqttDriver))
    }
}
