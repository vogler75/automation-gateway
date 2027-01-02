package at.rocworks.gateway.core.auth

import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.ext.web.Router
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.mindrot.jbcrypt.BCrypt
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit

class AuthRefreshTest {
    private class TestClock(@Volatile var now: Instant) : Clock() {
        override fun instant() = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
    }

    private val vertx = Vertx.vertx()
    private val http = HttpClient.newHttpClient()
    private val clock = TestClock(Instant.parse("2027-01-02T10:00:00Z"))
    private val service = AuthService(vertx, "0123456789".repeat(5), clock = clock)
    private val port = Router.router(vertx).let { router ->
        AuthController(vertx, service).mount(router)
        vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1").get().actualPort()
    }

    @AfterEach
    fun close() {
        vertx.close().get()
        http.close()
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)

    private fun setUser(vararg roles: String) {
        val user = JsonObject().put("username", "joe").put("password", BCrypt.hashpw("pw", BCrypt.gensalt(4))).put("roles", JsonArray(roles.toList()))
        service.loadUsersFromConfig(JsonObject().put("users", JsonArray().add(user))).get()
    }

    private fun request(method: String, path: String, token: String? = null, body: JsonObject? = null): Pair<Int, JsonObject> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/auth/$path")).header("Content-Type", "application/json")
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it.encode()) } ?: HttpRequest.BodyPublishers.noBody())
        token?.let { request.header("Authorization", "Bearer $it") }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString()).let { it.statusCode() to JsonObject(it.body()) }
    }

    private fun login() = request("POST", "login", body = JsonObject().put("username", "joe").put("password", "pw")).second
    private fun tokenOf(answer: JsonObject) = answer.getString("access_token")
    private fun refresh(token: String?) = request("POST", "refresh", token)

    @Test
    fun `a refresh answers like the login, with the current roles`() {
        setUser("viewer")
        val login = login()
        setUser("viewer", "admin")
        clock.now = clock.now.plusSeconds(14 * 60)
        val (status, answer) = refresh(tokenOf(login))
        assertEquals(200, status)
        assertNotEquals(tokenOf(login), tokenOf(answer))
        assertEquals(login.copy().put("access_token", "").put("roles", JsonArray().add("viewer").add("admin")), answer.copy().put("access_token", ""))
        clock.now = clock.now.plusSeconds(10 * 60) // the first one has expired
        assertEquals(401, refresh(tokenOf(login)).first)
        val me = request("GET", "me", tokenOf(answer))
        assertEquals(200, me.first)
        assertEquals(JsonArray().add("viewer").add("admin"), me.second.getJsonArray("roles"))
    }

    @Test
    fun `the login ends after 12 hours`() {
        setUser("viewer")
        val start = clock.now
        var token = tokenOf(login())
        while (clock.now < start + Duration.ofHours(12) - Duration.ofMinutes(10)) {
            clock.now = clock.now.plusSeconds(600)
            refresh(token).let { (status, answer) ->
                assertEquals(200, status)
                token = tokenOf(answer)
            }
        }
        clock.now = start + Duration.ofHours(12) - Duration.ofSeconds(1)
        assertEquals(200, refresh(token).first)
        clock.now = start + Duration.ofHours(12)
        assertEquals(401, refresh(token).first)
        assertEquals(200, request("GET", "me", token).first) // it is still valid, but there is no new one
        assertEquals(200, refresh(tokenOf(login())).first)
    }

    @Test
    fun `a token is not valid after the logout`() {
        setUser("viewer")
        val token = tokenOf(login())
        val other = tokenOf(login())
        assertEquals(200, request("POST", "logout", token).first)
        assertEquals(401, request("GET", "me", token).first)
        assertEquals(401, refresh(token).first)
        assertEquals(401, request("POST", "logout", token).first)
        assertEquals(200, request("GET", "me", other).first)
    }

    @Test
    fun `a refresh needs a valid token of an existing user`() {
        setUser("viewer")
        val token = tokenOf(login())
        assertEquals(401, refresh(null).first)
        assertEquals(401, refresh("x").first)
        val other = AuthService(vertx, "another key".repeat(5), clock = clock)
        other.addUser("joe", "pw", setOf("admin")).get()
        assertEquals(401, refresh(other.authenticate("joe", "pw").get().accessToken).first)
        service.removeUser("joe").get()
        assertEquals(401, refresh(token).first)
    }
}
