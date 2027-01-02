package at.rocworks.gateway.core.config

import at.rocworks.gateway.core.service.ComponentException
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ConfigSecretsTest {
    private val stored = JsonObject("""{
        "Id": "a", "Port": 1883, "Password": "s3cret", "Pin": {"Password": 4711}, "JWTSecret": "s3cret", "AccessKey": "s3cret", "ApiKey": "s3cret", "Token": "s3cret",
        "Url": "http://user:s3cret@host:8086/x?a=b", "Jdbc": "jdbc:postgresql://host/db?user=u&password=s3cret&x=y", "Oracle": "jdbc:oracle:thin:scott/s3cret@//host:1521/x",
        "Configs": {"sasl.jaas.config": "x password=\"s3cret\";", "ssl.keystore.key": "s3cret", "basic.auth.user.info": "u:s3cret"},
        "Credentials": {"User": "s3cret", "On": true}, "Passwords": ["s3cret"],
        "EmptyPassword": "", "Logging": [{"Topic": "opc/a/path/x@y/***"}], "Sql": "insert token=1"
    }""")
    private val masked = ConfigSecrets.mask(stored)

    private fun fails(path: String, config: JsonObject, stored: JsonObject? = this.stored) {
        val error = assertThrows(ComponentException::class.java) { ConfigSecrets.unmask(config, stored) }
        assertEquals(ComponentException.Error.InvalidConfig, error.error)
        assertTrue(error.message.startsWith("$path ") && "s3cret" !in error.message) { error.message }
    }

    @Test
    fun `secrets are masked and the rest is not`() {
        assertFalse("s3cret" in masked.encode() || "4711" in masked.encode()) { masked.encode() }
        listOf("Id", "Port", "EmptyPassword", "Logging", "Sql").forEach { assertEquals(stored.getValue(it), masked.getValue(it)) }
        assertEquals("http://***@host:8086/x?a=b", masked.getString("Url"))
        assertEquals("jdbc:postgresql://host/db?user=u&password=***&x=y", masked.getString("Jdbc"))
        assertEquals(true, masked.getJsonObject("Credentials").getValue("On"))
        assertTrue("s3cret" in stored.encode())
    }

    @Test
    fun `masked values keep the stored ones`() {
        assertEquals(stored, ConfigSecrets.unmask(masked, stored))
        val changed = masked.copy().put("Password", "new").put("Port", 1).also { it.remove("Token") }
        assertEquals(stored.copy().put("Password", "new").put("Port", 1).also { it.remove("Token") }, ConfigSecrets.unmask(changed, stored))
    }

    @Test
    fun `masked values without a stored one are errors`() {
        fails("Password", JsonObject().put("Password", "***"), null)
        fails("Other.Password", JsonObject().put("Other", JsonObject().put("Password", "***")))
        fails("Url", JsonObject().put("Url", "http://***@other:8086"))
        fails("Url", JsonObject().put("Url", "http://user:***@other:8086"))
        fails("Jdbc", masked.copy().put("Jdbc", "jdbc:postgresql://other/db?password=***"))
        fails("EmptyPassword", masked.copy().put("EmptyPassword", "***"))
        val topic = JsonObject().put("Topic", "a/***").put("Url", "http://new:new@host/***").put("Password", "a***b")
        assertEquals(topic, ConfigSecrets.unmask(topic, null)) // no placeholders
    }

    @Test
    fun `secrets do not get to another item of a list`() {
        val users = JsonObject("""{"Users": [{"Name": "a", "Password": "1"}, {"Name": "b", "Password": "2"}]}""")
        val swapped = JsonObject("""{"Users": [{"Name": "b", "Password": "***"}, {"Name": "a", "Password": "***"}]}""")
        assertEquals("""{"Users":[{"Name":"b","Password":"2"},{"Name":"a","Password":"1"}]}""", ConfigSecrets.unmask(swapped, users).encode())
        fails("Users[0].Password", JsonObject("""{"Users": [{"Name": "c", "Password": "***"}]}"""), users)
        val list = JsonObject("""{"Passwords": ["1", "2"]}""")
        assertEquals(list, ConfigSecrets.unmask(ConfigSecrets.mask(list), list))
        fails("Passwords[2]", JsonObject("""{"Passwords": ["***", "***", "***"]}"""), list)
    }

    @Test
    fun `secrets of a driver or logger are not kept for another address`() {
        fun check(stored: String, change: (JsonObject) -> Unit, secret: String, target: String) {
            val old = JsonObject(stored)
            val new = ConfigSecrets.mask(old).also(change)
            val error = assertThrows(ComponentException::class.java) { ConfigSecrets.unmask(new, old, isClient = true) }
            assertEquals(ComponentException.Error.InvalidConfig, error.error)
            assertEquals("Enter $secret again, because $target has changed", error.message)
            ConfigSecrets.unmask(new, old) // the address of a server is its own one
            assertEquals(old.copy().put("LogLevel", "ALL"), ConfigSecrets.unmask(ConfigSecrets.mask(old).put("LogLevel", "ALL"), old, isClient = true))
        }
        val driver = """{"Host": "a", "Port": 1, "Ssl": true, "Password": "s3cret"}"""
        check(driver, { it.put("Host", "b") }, "Password", "Host")
        check(driver, { it.put("Port", 2) }, "Password", "Port")
        check(driver, { it.put("Ssl", false) }, "Password", "Ssl")
        check(driver, { it.remove("Ssl") }, "Password", "Ssl")
        check(driver, { it.put("TrustAll", true) }, "Password", "TrustAll")
        check("""{"Mqtt": {"Host": "a", "Password": "s3cret"}}""", { it.getJsonObject("Mqtt").put("Host", "b") }, "Mqtt.Password", "Mqtt.Host")
        check("""{"EndpointUrl": "a", "UsernameProvider": {"Password": "s3cret"}}""", { it.put("EndpointUrl", "b") }, "UsernameProvider.Password", "EndpointUrl")
        check("""{"Url": "http://u:s3cret@a", "Port": 1}""", { it.put("Port", 2) }, "Url", "Port")
        val kafka = """{"Servers": "a", "Configs": {"sasl.jaas.config": "s3cret", "security.protocol": "SASL_SSL"}}"""
        check(kafka, { it.put("Servers", "b") }, "Configs.sasl.jaas.config", "Servers")
        check(kafka, { it.getJsonObject("Configs").put("bootstrap.servers", "b") }, "Configs.sasl.jaas.config", "Configs.bootstrap.servers")
        check(kafka, { it.getJsonObject("Configs").put("security.protocol", "SASL_PLAINTEXT") }, "Configs.sasl.jaas.config", "Configs.security.protocol")
        val changed = JsonObject(driver).put("Host", "b").put("Password", "new")
        assertEquals(changed, ConfigSecrets.unmask(changed, JsonObject(driver), isClient = true))
    }

    @Test
    fun `the whole password in a URL is masked`() {
        mapOf(
            "jdbc:postgresql://h:1/db?user=u&password=s3;cret,tail99&x=y" to "jdbc:postgresql://h:1/db?user=u&password=***&x=y",
            "jdbc:postgresql://h:1/db?user=u&password=my tail99" to "jdbc:postgresql://h:1/db?user=u&password=***",
            "jdbc:postgresql://h:1/db?password=a;b=tail99" to "jdbc:postgresql://h:1/db?password=***",
            "jdbc:postgresql://h:1/db?password=\"a\"tail99" to "jdbc:postgresql://h:1/db?password=***",
            "jdbc:postgresql://h:1/db?user=u&password=a@tail99&x=y" to "jdbc:postgresql://***&x=y",
            "jdbc:sqlserver://h:1;user=sa;password=my &,tail99;encrypt=true" to "jdbc:sqlserver://h:1;user=sa;password=***;encrypt=true",
            "jdbc:sqlserver://h:1;password={a;b}}c;tail99};encrypt=true" to "jdbc:sqlserver://h:1;password=***;encrypt=true",
            "jdbc:sqlserver://h:1;password={a}tail99;encrypt=true" to "jdbc:sqlserver://h:1;password=***;encrypt=true",
            "http://user:my tail99@h:1/x" to "http://***@h:1/x",
            "http://token:tail99@h:1/x" to "http://***@h:1/x",
            "http://u:a?token=b@h:1/tail99" to "http://***"
        ).forEach { (url, expected) ->
            val config = JsonObject().put("Url", url)
            assertEquals(expected, ConfigSecrets.mask(config).getString("Url"))
            assertEquals(config, ConfigSecrets.unmask(ConfigSecrets.mask(config), config))
            assertThrows(ComponentException::class.java) { ConfigSecrets.unmask(ConfigSecrets.mask(config), null) }
        }
    }
}
