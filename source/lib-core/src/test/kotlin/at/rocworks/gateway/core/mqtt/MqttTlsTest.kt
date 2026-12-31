package at.rocworks.gateway.core.mqtt

import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.ComponentLogger
import at.rocworks.gateway.logger.MqttLogger
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.VertxOptions
import io.vertx.core.buffer.Buffer
import io.vertx.core.dns.AddressResolverOptions
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.core.net.PfxOptions
import io.vertx.mqtt.MqttServer
import io.vertx.mqtt.MqttServerOptions
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.File
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.net.ssl.ExtendedSSLSession
import javax.net.ssl.SNIHostName

class MqttTlsTest {
    companion object {
        private const val PASSWORD = "changeit"
        private const val NAME = "broker.test" // of the certificates
        private const val ADDRESS = "127.0.0.1"
        private const val TRUST_STORE = "javax.net.ssl.trustStore"
        private const val TRUST_STORE_PASSWORD = "javax.net.ssl.trustStorePassword"

        @TempDir
        @JvmStatic
        lateinit var directory: File

        private fun file(name: String) = File(directory, "$name.p12")

        @BeforeAll
        @JvmStatic
        fun createCertificates() {
            listOf("trusted", "untrusted").forEach { createCertificate(it) }
            val certificate = KeyStore.getInstance(file("trusted"), PASSWORD.toCharArray()).getCertificate("trusted")
            val trustStore = KeyStore.getInstance("PKCS12")
            trustStore.load(null, null)
            trustStore.setCertificateEntry("trusted", certificate)
            file("truststore").outputStream().use { trustStore.store(it, PASSWORD.toCharArray()) }
        }

        private fun createCertificate(name: String) {
            val log = File(directory, "$name.log")
            val keytool = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/keytool").path,
                "-genkeypair", "-alias", name, "-keyalg", "EC", "-dname", "CN=$NAME", "-ext", "san=dns:$NAME",
                "-storetype", "PKCS12", "-keystore", file(name).path, "-storepass", PASSWORD
            ).redirectErrorStream(true).redirectOutput(log).start()
            assertTrue(keytool.waitFor(60, TimeUnit.SECONDS)) { "keytool does not end" }
            assertEquals(0, keytool.exitValue()) { log.readText() }
        }
    }

    private val vertx = Vertx.vertx(VertxOptions().setAddressResolverOptions(
        AddressResolverOptions().setHostsValue(Buffer.buffer("$ADDRESS $NAME\n"))
    ))
    private val requestedNames = CopyOnWriteArrayList<List<String>>() // one entry for each connection
    private val properties = listOf(TRUST_STORE, TRUST_STORE_PASSWORD).associateWith { System.getProperty(it) }

    @BeforeEach
    fun setTrustStore() {
        System.setProperty(TRUST_STORE, file("truststore").path)
        System.setProperty(TRUST_STORE_PASSWORD, PASSWORD)
    }

    @AfterEach
    fun close() {
        vertx.close().get()
        properties.forEach { (key, value) -> if (value == null) System.clearProperty(key) else System.setProperty(key, value) }
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: $what" }
            Thread.sleep(5)
        }
    }

    private fun listen(certificate: String): Int {
        val options = MqttServerOptions().setSsl(true)
        options.setKeyCertOptions(PfxOptions().setPath(file(certificate).path).setPassword(PASSWORD))
        return MqttServer.create(vertx, options).endpointHandler { endpoint ->
            val session = endpoint.sslSession() as ExtendedSSLSession
            requestedNames.add(session.requestedServerNames.map { (it as SNIHostName).asciiName })
            endpoint.accept(false)
        }.exceptionHandler { }.listen(0, ADDRESS).get().actualPort()
    }

    private fun start(type: String, id: String, port: Int, host: String, trustAll: Boolean?) {
        val config = JsonObject()
            .put("Id", id).put("Host", host).put("Port", port).put("Ssl", true).put("ReconnectInterval", 50)
            .put("Logging", JsonArray())
        trustAll?.let { config.put("TrustAll", it) }
        val component: Component = if (type == "MqttDriver") MqttDriver(config) else MqttLogger(config)
        vertx.deployVerticle(component)
    }

    private fun attempts(type: String, id: String) =
        ComponentLogger.getMessages(type, id, 0).map { it.message }.filter { it.startsWith("Mqtt client connect [") }

    @ParameterizedTest
    @CsvSource(
        "MqttDriver,trusted,$NAME,false", "MqttLogger,trusted,$NAME,false",
        "MqttDriver,trusted,$NAME,true", "MqttLogger,trusted,$NAME,true",
        "MqttDriver,trusted,$ADDRESS,true", "MqttLogger,trusted,$ADDRESS,true",
        "MqttDriver,untrusted,$NAME,true", "MqttLogger,untrusted,$NAME,true",
        "MqttDriver,untrusted,$ADDRESS,", "MqttLogger,untrusted,$ADDRESS," // TrustAll is the default
    )
    fun connects(type: String, certificate: String, host: String, trustAll: Boolean?) {
        val id = "connects-$certificate-$host-$trustAll"
        start(type, id, listen(certificate), host, trustAll)
        waitFor("connection") { attempts(type, id).isNotEmpty() }
        assertEquals(listOf("Mqtt client connect [true] []"), attempts(type, id))
        // Brokers with several host names need the name to select the certificate
        assertEquals(listOf(if (host == NAME) listOf(NAME) else listOf()), requestedNames.toList())
    }

    @ParameterizedTest
    @CsvSource(
        "MqttDriver,trusted,$ADDRESS,No subject alternative names matching IP address",
        "MqttLogger,trusted,$ADDRESS,No subject alternative names matching IP address",
        "MqttDriver,untrusted,$NAME,PKIX path",
        "MqttLogger,untrusted,$NAME,PKIX path"
    )
    fun refusesTheBrokerAndTriesAgain(type: String, certificate: String, host: String, reason: String) {
        val id = "refuses-$certificate-$host"
        start(type, id, listen(certificate), host, false)
        waitFor("connection attempts") { attempts(type, id).size >= 3 }
        attempts(type, id).forEach {
            assertTrue(it.contains("[false] [javax.net.ssl.SSLHandshakeException") && it.contains(reason)) { it }
        }
        assertEquals(0, requestedNames.size)
    }
}
