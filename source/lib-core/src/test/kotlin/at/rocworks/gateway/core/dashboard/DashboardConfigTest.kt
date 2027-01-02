package at.rocworks.gateway.core.dashboard

import at.rocworks.gateway.core.config.ConfigFile
import at.rocworks.gateway.core.config.ConfigLogin
import at.rocworks.gateway.core.config.ConfigService
import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.graphql.ConfigServer
import at.rocworks.gateway.core.graphql.GraphQLServer
import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.ComponentHandler
import at.rocworks.gateway.core.service.ComponentLogger
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.file.Path
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Changes of the configuration in the page, with the routes of the GraphQL server. */
class DashboardConfigTest {
    private companion object {
        const val PASSWORD = "dashboard-pw"
        const val SECRET = "0123456789012345678901234567890123456789"
    }

    @TempDir
    lateinit var directory: Path
    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val http = HttpClient.newHttpClient()
    private val port = freePort()
    private val id = "d" + System.nanoTime()
    private val server = JsonObject().put("Id", id).put("Host", "127.0.0.1").put("Port", port).put("JWTSecret", SECRET).put("DashboardConfiguration", true)
    private val file by lazy { directory.resolve("gateway.yaml") }
    private var adminPassword: String? = null
    private lateinit var handler: ComponentHandler
    private lateinit var service: ConfigService

    private fun freePort() = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS)

    @AfterEach
    fun close() {
        handler.getComponents().forEach { handler.deleteComponent(it.type, it.id) } // the list is shared by all handlers
        vertx.close().get()
        http.close()
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: $what" }
            Thread.sleep(20)
        }
    }

    private fun isStatus(path: String, status: Int) = try { send("GET", path).statusCode() == status } catch (e: IOException) { false }
    private fun isRunning() = isStatus("/healthz", 200)

    private fun start(config: JsonObject = server, password: String? = PASSWORD, withService: Boolean = true) {
        adminPassword = password
        file.writeText("# comment\nExtra: 1\n")
        // The other server has no Id
        val servers = JsonObject().put("GraphQL", JsonArray().add(config)).put("Mqtt", JsonArray().add(JsonObject().put("Host", "127.0.0.1").put("Port", freePort())))
        handler = ComponentHandler(vertx, JsonObject().put("Extra", 1).put("Servers", servers)) { type, component ->
            Component.defaultFactory(type, component)?.also { if (it is GraphQLServer) it.adminPassword = adminPassword }
        }
        service = ConfigService(vertx, handler, ConfigFile(file))
        if (withService) handler.configService = service
        waitFor("http server", ::isRunning)
    }

    private fun send(method: String, path: String, body: String? = null, token: String? = null, vararg headers: String): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
        if (body != null && "Content-Type" !in headers) request.header("Content-Type", "application/json")
        if (headers.isNotEmpty()) request.headers(*headers)
        token?.let { request.header("Authorization", "Bearer $it") }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun login(user: String = "admin", password: String = PASSWORD): String =
        JsonObject(send("POST", "/auth/login", JsonObject().put("username", user).put("password", password).encode()).body()).getString("access_token")
    private val token by lazy { login() }

    private fun gql(text: String) = JsonObject().put("query", text).encode()
    private fun query(text: String): JsonObject = send("POST", "/ui/config", gql(text), token).let {
        assertEquals(200, it.statusCode()) { it.body() }
        JsonObject(it.body()).also { result -> assertFalse(result.containsKey("errors")) { result.encode() } }.getJsonObject("data")
    }
    private fun mutation(text: String) = query("mutation { r: $text { ok code message id restart } }").getJsonObject("r")
    private fun quote(config: JsonObject) = JsonObject().put("x", config.encode()).encode().removePrefix("{\"x\":").removeSuffix("}")
    private fun update(config: JsonObject, id: String = this.id, type: String = "GraphQLServer") = mutation("updateComponent(type: $type, id: \"$id\", config: ${quote(config)})")
    private fun hasUnsavedChanges() = query("{ hasUnsavedChanges }").getBoolean("hasUnsavedChanges")
    private fun info() = JsonObject(send("GET", "/ui/info.json").body())

    private fun assertOk(result: JsonObject) = assertTrue(result.getBoolean("ok") && result.getInteger("code") == 0) { result.encode() }
    private fun assertFailed(code: Int, text: String, result: JsonObject) =
        assertTrue(!result.getBoolean("ok") && result.getInteger("code") == code && text in result.getString("message") && !result.getBoolean("restart")) { result.encode() }

    private fun assertOff() {
        assertEquals(false, info().getBoolean("configuration"))
        assertEquals(405, send("POST", "/ui/config", gql("{ hasUnsavedChanges }"), token).statusCode())
        assertEquals(404, send("GET", "/ui/config/schema.json", token = token).statusCode())
    }

    private fun messages() = ComponentLogger.getMessages("GraphQLServer", id, 0).map { "${it.level} ${it.message}" }

    @Test
    fun `it is off by default`() {
        start(server.copy().also { it.remove("DashboardConfiguration") })
        assertOff()
        assertFalse(messages().any { "configuration" in it })
    }

    @Test
    fun `without a password it stays off`() {
        start(password = null)
        assertEquals(false, info().getBoolean("configuration"))
        assertEquals(405, send("POST", "/ui/config", gql("{ hasUnsavedChanges }"), login(password = "changeme")).statusCode())
        assertTrue(messages().any { it.startsWith("SEVERE") && "ADMIN_PASSWORD is not set" in it }) { "${messages()}" }
    }

    @Test
    fun `with the default password it stays off`() {
        start(password = "changeme")
        assertEquals(false, info().getBoolean("configuration"))
        assertTrue(messages().any { it.startsWith("SEVERE") && "default password" in it }) { "${messages()}" }
    }

    @Test
    fun `without a login it stays off`() {
        start(server.copy().put("AuthEnabled", false))
        assertOff()
        assertTrue(messages().any { it.startsWith("SEVERE") && "AuthEnabled is false" in it }) { "${messages()}" }
    }

    @Test
    fun `without the page it stays off`() {
        start(server.copy().put("DashboardEnabled", false))
        assertEquals(404, send("POST", "/ui/config", gql("{ hasUnsavedChanges }"), token).statusCode())
        assertTrue(messages().any { it.startsWith("SEVERE") && "DashboardEnabled is false" in it }) { "${messages()}" }
    }

    @Test
    fun `only administrators can use it`() {
        start()
        assertEquals("""{"authEnabled":true,"configuration":true}""", info().encode())
        assertEquals(201, send("POST", "/auth/users", """{"username": "v", "password": "pw", "roles": ["operator", "viewer"]}""", token).statusCode())
        val viewer = login("v", "pw")
        fun statuses(token: String?) = listOf(
            send("POST", "/ui/config", gql("{ getComponents { id } }"), token).statusCode(), send("GET", "/ui/config/schema.json", token = token).statusCode()
        )
        assertEquals(listOf(401, 401), statuses(null))
        assertEquals(listOf(401, 401), statuses("x"))
        assertEquals(listOf(403, 403), statuses(viewer))
        assertEquals(listOf(200, 200), statuses(token))
        // The login is the one of the page
        assertTrue("createAccessToken" in send("POST", "/ui/config", gql("""mutation { createAccessToken(username: "admin", password: "x") { ok } }"""), token).body())
        assertNull(JsonObject(send("POST", "/ui/config", gql("mutation { createAccessToken(username: \"admin\", password: \"x\") { ok } }"), token).body()).getValue("data"))
    }

    @Test
    fun `only the page itself can send requests`() {
        start()
        val body = gql("{ hasUnsavedChanges }")
        fun status(vararg headers: String) = send("POST", "/ui/config", body, token, *headers).statusCode()
        assertEquals(200, status("Origin", "http://127.0.0.1:$port", "Sec-Fetch-Site", "same-origin"))
        assertEquals(403, status("Origin", "http://example.org"))
        assertEquals(403, status("Origin", "null"))
        assertEquals(403, status("Sec-Fetch-Site", "cross-site"))
        assertEquals(403, send("GET", "/ui/config/schema.json", null, token, "Sec-Fetch-Site", "same-site").statusCode())
        assertEquals(405, send("OPTIONS", "/ui/config", null, null, "Origin", "http://example.org", "Access-Control-Request-Method", "POST").statusCode())

        assertEquals(200, status("Content-Type", "Application/JSON; charset=utf-8"))
        listOf("text/plain", "application/graphql", "application/x-www-form-urlencoded", "multipart/form-data; boundary=x").forEach { assertEquals(415, status("Content-Type", it), it) }
        assertEquals(413, send("POST", "/ui/config", gql("#" + "x".repeat(5 * 1024 * 1024)), token).statusCode())
        assertEquals(404, send("GET", "/ui/config?query=%7BhasUnsavedChanges%7D", null, token).statusCode())

        val response = send("POST", "/ui/config", body, token)
        assertEquals("no-store", response.headers().firstValue("Cache-Control").get())
        assertFalse(response.headers().map().keys.any { it.lowercase().startsWith("access-control") })

        assertThrows(CompletionException::class.java) {
            http.newWebSocketBuilder().subprotocols("graphql-transport-ws").header("Authorization", "Bearer $token")
                .buildAsync(URI("ws://127.0.0.1:$port/ui/config"), object : WebSocket.Listener {}).join()
        }
    }

    @Test
    fun `it fails until the gateway has started`() {
        start(withService = false)
        assertEquals(503, send("POST", "/ui/config", gql("{ hasUnsavedChanges }"), token).statusCode())
        assertEquals(503, send("GET", "/ui/config/schema.json", token = token).statusCode())
        handler.configService = service
        assertFalse(hasUnsavedChanges())
    }

    @Test
    fun `components can be changed like with the configuration API`() {
        start()
        val apiPort = freePort()
        val login = ConfigLogin(vertx, PASSWORD, null)
        vertx.deployVerticle(ConfigServer(service, login, apiPort)).get()
        val config = JsonObject().put("Id", "m").put("Host", "127.0.0.1").put("Port", freePort()).put("Password", "s3cret")
        assertOk(mutation("createComponent(type: MqttServer, config: ${quote(config)})").also { assertEquals("m", it.getString("id")) })
        val shown = query("""{ getComponents(type: MqttServer, id: "m") { config } }""").getJsonArray("getComponents").getJsonObject(0).getString("config")
        assertEquals("***", JsonObject(shown).getString("Password"))
        assertOk(update(JsonObject(shown).put("LogLevel", "WARNING"), "m", "MqttServer").also { assertEquals(false, it.getBoolean("restart")) })
        assertEquals("s3cret", handler.getComponents().single { it.id == "m" }.config.getString("Password"))

        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$apiPort/graphql")).header("Content-Type", "application/json")
            .header("Authorization", login.login("a", "admin", PASSWORD).get()).POST(HttpRequest.BodyPublishers.ofString(gql("{ hasUnsavedChanges pageServer }"))).build()
        assertEquals("""{"data":{"hasUnsavedChanges":true,"pageServer":null}}""", http.send(request, HttpResponse.BodyHandlers.ofString()).body())
        assertOk(mutation("disableComponent(type: MqttServer, id: \"m\")"))
        assertOk(mutation("deleteComponent(type: MqttServer, id: \"m\")"))
        assertFailed(1, "no component", mutation("enableComponent(type: MqttServer, id: \"m\")"))
    }

    @Test
    fun `it is known if the changes are saved`() {
        start()
        val mqtt = handler.getComponents().single { it.type == Component.ComponentType.MqttServer && it.owner === handler }.id
        assertFalse(hasUnsavedChanges()) // the generated id is no change
        assertOk(mutation("disableComponent(type: MqttServer, id: \"$mqtt\")"))
        assertTrue(hasUnsavedChanges())
        assertOk(mutation("enableComponent(type: MqttServer, id: \"$mqtt\")"))
        assertFalse(hasUnsavedChanges())
        assertOk(mutation("createComponent(type: MqttDriver, config: ${quote(JsonObject().put("Id", "n").put("Enabled", false))})"))
        assertTrue(hasUnsavedChanges())

        directory.toFile().deleteRecursively()
        assertFailed(10, "can't be written", mutation("writeConfigurationToFile"))
        assertTrue(hasUnsavedChanges())
        directory.toFile().mkdirs()
        assertOk(mutation("writeConfigurationToFile"))
        assertTrue("Id: n" in file.readText())
        assertFalse(hasUnsavedChanges())

        assertOk(mutation("deleteComponent(type: MqttDriver, id: \"n\")"))
        assertTrue(hasUnsavedChanges())
    }

    @Test
    fun `the server of the page can't be stopped`() {
        start()
        assertFailed(12, "provides the page", mutation("disableComponent(type: GraphQLServer, id: \"$id\")"))
        assertFailed(12, "provides the page", mutation("deleteComponent(type: GraphQLServer, id: \"$id\")"))
        assertFailed(12, "provides the page", update(server.copy().put("Enabled", false)))
        assertTrue(isRunning())
        assertFalse(hasUnsavedChanges())
        assertEquals(id, query("{ pageServer }").getString("pageServer"))
        // Others can
        val other = server.copy().put("Id", "other$id").put("Port", freePort())
        assertOk(mutation("createComponent(type: GraphQLServer, config: ${quote(other)})"))
        assertOk(mutation("disableComponent(type: GraphQLServer, id: \"other$id\")"))
        assertOk(mutation("deleteComponent(type: GraphQLServer, id: \"other$id\")"))
    }

    @Test
    fun `the server of the page answers before it is started again`() {
        start()
        val before = handler.getComponents().single { it.id == id }.component
        // A mistake is found before the server stops
        assertFailed(4, "Port must be", update(server.copy().put("Port", "x")))
        assertFailed(4, "check the configuration", update(server.copy().put("AuthEnabled", "x")))
        assertFailed(4, "no valid JSON", mutation("updateComponent(type: GraphQLServer, id: \"$id\", config: \"{\")"))
        assertTrue(before === handler.getComponents().single { it.id == id }.component)

        // The server waits for the further operations of the request
        val mqtt = JsonObject().put("Id", "m").put("Host", "127.0.0.1").put("Port", freePort())
        assertOk(mutation("createComponent(type: MqttServer, config: ${quote(mqtt)})"))
        val others = (1..20).joinToString(" ") { "r$it: updateComponent(type: MqttServer, id: \"m\", config: ${quote(mqtt)}) { ok }" }
        val config = server.copy().put("JWTSecret", "***").put("MetricsEnabled", false)
        val results = query("mutation { r: updateComponent(type: GraphQLServer, id: \"$id\", config: ${quote(config)}) { ok restart } $others }")
        assertEquals("""{"ok":true,"restart":true}""", results.getJsonObject("r").encode())
        assertTrue((1..20).all { results.getJsonObject("r$it").getBoolean("ok") }) { results.encode() }
        waitFor("restart") { isStatus("/metrics", 404) }
        assertTrue(hasUnsavedChanges()) // with the old token
    }

    @Test
    fun `the page is there again if its new configuration can't be used`() {
        start()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { used ->
            assertEquals(true, update(server.copy().put("Port", used.localPort)).getBoolean("restart"))
            waitFor("result") { serverUpdate() != null }
            waitFor("old configuration") { messages().any { it.startsWith("SEVERE The new configuration of the server [$id] can't be used: ") && "The old configuration is used again" in it } }
        }
        assertFalse(hasUnsavedChanges())
    }

    private fun serverUpdate() = try { query("{ pageServerUpdate { number error } }").getJsonObject("pageServerUpdate") } catch (e: IOException) { null }

    @Test
    fun `the result of the restart is known without a log`() {
        start(server.copy().put("LogLevel", "OFF"))
        assertNull(serverUpdate())
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { used ->
            assertEquals(true, update(server.copy().put("LogLevel", "OFF").put("Port", used.localPort)).getBoolean("restart"))
            waitFor("failure") { serverUpdate() != null }
            assertEquals(1, serverUpdate()!!.getInteger("number"))
            assertTrue("The old configuration is used again" in serverUpdate()!!.getString("error"))
            assertFalse(messages().any { "can't be used" in it })
        }
        assertEquals(true, update(server.copy().put("LogLevel", "OFF").put("MetricsEnabled", false)).getBoolean("restart"))
        waitFor("success") { serverUpdate()?.getInteger("number") == 2 }
        assertNull(serverUpdate()!!.getString("error"))
        assertEquals(404, send("GET", "/metrics").statusCode())
    }

    private fun createUser(name: String, vararg roles: String, to: Int = port) = HttpRequest.newBuilder(URI("http://127.0.0.1:$to/auth/users")).let {
        val body = JsonObject().put("username", name).put("password", "pw").put("roles", JsonArray(roles.toList()))
        it.header("Content-Type", "application/json").header("Authorization", "Bearer ${loginAt(to)}").POST(HttpRequest.BodyPublishers.ofString(body.encode()))
        assertEquals(201, http.send(it.build(), HttpResponse.BodyHandlers.ofString()).statusCode())
    }
    private fun loginAt(port: Int, user: String = "admin", password: String = PASSWORD): String {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/auth/login")).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(JsonObject().put("username", user).put("password", password).encode()))
        return JsonObject(http.send(request.build(), HttpResponse.BodyHandlers.ofString()).body()).getString("access_token")
    }
    private fun status(token: String) = send("POST", "/ui/config", gql("{ hasUnsavedChanges }"), token).statusCode()

    @Test
    fun `tokens of other servers are not valid`() {
        start()
        listOf(false, true).forEach { hasConfiguration ->
            val other = server.copy().put("Id", "other$id").put("Port", freePort()).put("DashboardConfiguration", hasConfiguration)
            assertOk(mutation("createComponent(type: GraphQLServer, config: ${quote(other)})"))
            createUser("eve", "admin", to = other.getInteger("Port"))
            assertEquals(401, status(loginAt(other.getInteger("Port"), "eve", "pw")))
            assertEquals(401, status(loginAt(other.getInteger("Port"))))
            assertOk(mutation("deleteComponent(type: GraphQLServer, id: \"other$id\")"))
        }
        assertEquals(200, status(token))
    }

    @Test
    fun `a new password makes the old tokens invalid`() {
        start()
        fun restart(password: String) {
            adminPassword = password
            handler.undeployComponent(Component.ComponentType.GraphQLServer, id).get()
            handler.deployComponent(Component.ComponentType.GraphQLServer, id).get()
        }
        val old = token
        restart(PASSWORD)
        assertEquals(200, status(old))
        restart("new-password")
        assertEquals(401, status(old))
        assertEquals(200, status(login(password = "new-password")))
    }

    @Test
    fun `a removed or signed out administrator can't change anything`() {
        start()
        createUser("bob", "admin")
        createUser("amy", "admin")
        val bob = login("bob", "pw")
        val amy = login("amy", "pw")
        assertEquals(listOf(200, 200), listOf(bob, amy).map(::status))
        assertEquals(200, send("DELETE", "/auth/users/bob", token = token).statusCode())
        assertEquals(403, status(bob))
        assertEquals(403, send("GET", "/ui/config/schema.json", token = bob).statusCode())
        // He can't make himself a new user either
        assertEquals(403, send("POST", "/auth/users", """{"username": "bob", "password": "pw", "roles": ["admin"]}""", bob).statusCode())
        assertEquals(403, send("DELETE", "/auth/users/amy", token = bob).statusCode())

        assertEquals(200, send("POST", "/auth/logout", token = amy).statusCode())
        assertEquals(401, status(amy))
        assertEquals(200, status(login("amy", "pw")))
    }

    @Test
    fun `a short secret is refused`() {
        adminPassword = PASSWORD
        handler = ComponentHandler(vertx, JsonObject()) { type, component -> Component.defaultFactory(type, component)?.also { if (it is GraphQLServer) it.adminPassword = adminPassword } }
        val result = handler.createComponent(Component.ComponentType.GraphQLServer, server.copy().put("JWTSecret", "short")).toCompletionStage().toCompletableFuture()
        assertTrue("less than 32" in assertThrows(ExecutionException::class.java) { result.get(20, TimeUnit.SECONDS) }.cause!!.message!!)
    }
}
