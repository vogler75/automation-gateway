package at.rocworks.gateway.core.service

import at.rocworks.gateway.core.service.ConnectionStatus.State
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import java.io.IOException

class ConnectionStatusTest {
    private fun status(config: JsonObject = JsonObject()) = ConnectionStatus(config).also { it.started() }

    @Test
    fun `the last error stays after a reconnect`() {
        val status = status()
        assertEquals(State.Disconnected, status.current.state)
        status.connected()
        assertNull(status.current.lastError)
        val connected = status.current
        status.connected()
        assertSame(connected, status.current)
        status.disconnected(IOException("no route"))
        val lost = status.current
        assertEquals(State.Disconnected, lost.state)
        assertEquals("IOException: no route", lost.lastError)
        assertEquals(lost.since, lost.lastErrorTime)
        status.disconnected("still no route")
        assertEquals(lost.since, status.current.since)
        status.connected()
        assertEquals(State.Connected, status.current.state)
        assertEquals("still no route", status.current.lastError)
        status.error("value refused")
        assertEquals(State.Connected, status.current.state)
        assertEquals("value refused", status.current.lastError)
    }

    @Test
    fun `late events do not change a stopped component`() {
        val status = ConnectionStatus(JsonObject())
        status.connected()
        assertEquals(State.Stopped, status.current.state)
        status.started()
        status.connected()
        status.stopped()
        status.disconnected("closed")
        status.connected()
        assertEquals(State.Stopped, status.current.state)
        assertNull(status.current.lastError)
    }

    @Test
    fun `errors contain no passwords and tokens`() {
        val config = JsonObject()
            .put("Username", "operator")
            .put("Password", "pa ss&1")
            .put("Token", "tok==")
            .put("Url", "http://reader:url%2Fsecret@db:8086/?p=x")
            .put("Number", JsonObject().put("Password", 4711))
            .put("Configs", JsonObject().put("sasl.jaas.config", "module required username=\"u\" password=\"jaas-secret\";"))
            .put("List", JsonArray().add(JsonObject().put("ApiKey", "key-in-list")))
        val status = status(config)
        fun masked(text: String) = status.also { it.error(text) }.current.lastError!!
        listOf(
            "login with pa ss&1 failed", "header tok== refused", "http://reader:url%2Fsecret@db:8086 refused", "password was url/secret",
            "code 4711", "module password=\"jaas-secret\"", "jaas-secret", "key-in-list"
        ).forEach { text ->
            listOf("pa ss&1", "tok==", "url%2Fsecret", "url/secret", "4711", "jaas-secret", "key-in-list").forEach {
                assertFalse(masked(text).contains(it)) { masked(text) }
            }
        }
        // Also if they are not in the configuration
        assertEquals("no driver for jdbc:x://db/y?user=a&password=***&ssl=true", masked("no driver for jdbc:x://db/y?user=a&password=b&ssl=true"))
        assertEquals("amqp://***@host failed", masked("amqp://a:b@host failed"))
        assertEquals("operator is not allowed on db:8086", masked("operator is not allowed on db:8086"))
        assertEquals("http://***@h/x failed", masked("http://user:pa/s@s@h/x failed"))
    }

    @Test
    fun `errors contain no credentials of JDBC URLs`() {
        mapOf(
            "jdbc:oracle:thin:scott/tiger@//h:1521/x" to "jdbc:oracle:thin:***@//h:1521/x",
            "jdbc:oracle:thin:scott/tiger@h:1521:x" to "jdbc:oracle:thin:***@h:1521:x",
            "jdbc:oracle:thin:@h:1521:x" to "jdbc:oracle:thin:@h:1521:x",
            "jdbc:sqlserver://h:1;user=sa;password={a;b}}!Secret};encrypt=true" to "jdbc:sqlserver://h:1;user=sa;password=***;encrypt=true",
            "jdbc:h2:mem:x;PASSWORD=abcd" to "jdbc:h2:mem:x;PASSWORD=***"
        ).forEach { (url, expected) ->
            // With and without the URL in the configuration
            listOf(JsonObject().put("Url", url), JsonObject()).forEach { config ->
                val status = status(config)
                status.disconnected("No suitable driver found for $url")
                assertEquals("No suitable driver found for $expected", status.current.lastError)
            }
        }
        val status = status(JsonObject().put("Url", "jdbc:oracle:thin:scott/tiger@h:1521:x"))
        status.error("login of scott with tiger failed")
        assertEquals("login of scott with *** failed", status.current.lastError)
    }

    @Test
    fun `a short password does not change other words`() {
        val status = status(JsonObject().put("Password", "e"))
        status.error("Connection refused, password e, http://u:e@host")
        assertEquals("Connection refused, password ***, http://***@host", status.current.lastError)
    }

    @Test
    fun `texts that are made to be slow are filtered fast and completely`() {
        val filter = SecretFilter(JsonObject())
        assertEquals("password=*** x", filter.hide("password={a b}}c} x"))
        assertEquals("password=***", filter.hide("password={never closed, a b"))
        assertEquals("a tcp://***@host b", filter.hide("a tcp://u:p@x/y@host b"))
        assertEquals("jdbc:oracle:thin:***@host", filter.hide("jdbc:oracle:thin:u/p@host"))
        assertEquals("http://host/a and x@y", filter.hide("http://host/a and x@y"))
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(5)) {
            repeat(300) {
                listOf("://".repeat(1330), "a://x@" + "://".repeat(1330), "pwd={" + "a".repeat(3900), "pwd={" + "}}".repeat(1950), "pwd={ ".repeat(660)).forEach(filter::hide)
            }
            SecretFilter(JsonObject().put("Url", "://".repeat(60_000)))
        }
    }

    @Test
    fun `the filter for messages keeps the length and the lines`() {
        val filter = SecretFilter(JsonObject().put("Password", "top-secret"))
        val text = "x".repeat(1000) + "\n  at top-secret\n"
        assertEquals(text.replace("top-secret", "***"), filter.hide(text))
        assertEquals("x".repeat(300) + "...", filter.remove(text))
    }

    @Test
    fun `errors contain no part of a password in a URL`() {
        mapOf(
            "jdbc:postgresql://h/db?user=u&password=se;cret,tail99" to "se;cret,tail99",
            "jdbc:postgresql://h/db?user=u&password=my tail99" to "my tail99",
            "http://user:my tail99@h" to "my tail99",
            "jdbc:postgresql://h:1/db?user=u&password=a@tail99" to "a@tail99",
            "jdbc:sqlserver://h:1;password=a:b@tail99;encrypt=true" to "a:b@tail99"
        ).forEach { (url, password) ->
            val filter = SecretFilter(JsonObject().put("Url", url))
            assertEquals("login with *** failed", filter.hide("login with $password failed"))
            assertFalse("tail99" in filter.hide("can't connect to $url"))
        }
    }
}
