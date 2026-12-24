package at.rocworks.gateway

import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.vertx.core.json.JsonObject
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.KeyStore
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** Loopback Modbus TCP source and recording endpoints for the two outbound loggers. */
internal class LoggerTestEndpoints(private val host: String, store: File) : AutoCloseable {
    private val address = "holding-register:1:INT"
    private val topic = "plc/sim/node/$address"
    private val bulk = LinkedBlockingQueue<String>()
    private val events = LinkedBlockingQueue<String>()
    private val modbus = ServerSocket(0, 1, InetAddress.getByName(host))
    private val search = HttpServer.create(InetSocketAddress(host, 0), 0)
    private val imply = HttpsServer.create(InetSocketAddress(host, 0), 0)

    init {
        val password = "password".toCharArray()
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keys.init(KeyStore.getInstance(store, password), password)
        val tls = SSLContext.getInstance("TLS")
        tls.init(keys.keyManagers, null, null)
        imply.httpsConfigurator = HttpsConfigurator(tls)
        search.record("/_bulk", bulk, """{"errors":false,"took":1,"items":[]}""")
        imply.record("/v1/projects/test/connections")
        imply.record("/v1/projects/test/jobs")
        imply.record("/v1/projects/test/events/gateway", events)
        search.start()
        imply.start()
    }

    private fun HttpServer.record(path: String, queue: LinkedBlockingQueue<String>? = null, reply: String = "{}") {
        createContext(path) { request ->
            request.use {
                val body = it.requestBody.bufferedReader().readText()
                it.responseHeaders.add("Content-Type", "application/json")
                val bytes = reply.toByteArray()
                it.sendResponseHeaders(200, bytes.size.toLong())
                it.responseBody.write(bytes)
                queue?.add(body)
            }
        }
    }

    fun config() = """
        Drivers:
          Plc4x:
            - Id: sim
              Url: "modbus-tcp://$host:${modbus.localPort}"
              Polling: { Time: 500, Timeout: 450, OldNew: false }
        Loggers:
          OpenSearch:
            - Id: search
              Host: "http://$host"
              Port: ${search.address.port}
              Index: test
              Logging: [{ Topic: "$topic" }]
          Imply:
            - Id: analytics
              Host: "$host:${imply.address.port}"
              ProjectId: test
              ApiKey: dummy
              ConnectionName: gateway
              Logging: [{ Topic: "$topic" }]
    """.trimIndent()

    fun verifyDelivery() {
        modbus.soTimeout = 15000
        modbus.accept().use { socket ->
            socket.soTimeout = 10000
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            val deadline = System.nanoTime() + SECONDS.toNanos(30)
            while ((bulk.isEmpty() || events.isEmpty()) && System.nanoTime() < deadline) {
                // Function 03 reads one register. Echo the transaction and unit IDs.
                val request = input.readNBytes(12)
                check(request.size == 12 && request[7].toInt() == 3 && request[11].toInt() == 1)
                output.write(request, 0, 4)
                output.write(byteArrayOf(0, 5, request[6], 3, 2, 0, 42))
            }
        }
        val lines = checkNotNull(bulk.peek()) { "No OpenSearch bulk request" }.lines()
        check(JsonObject(lines[0]).getJsonObject("index").getString("_index").startsWith("test-"))
        val document = JsonObject(lines[1])
        check(document.getString("topicName") == topic && document.getDouble("valueAsNumber") == 42.0)
        val event = JsonObject(checkNotNull(events.peek()) { "No Imply events request" }.lines().first())
        check(event.getString("system") == "sim" && event.getString("address") == address)
        check(event.getDouble("value") == 42.0 && event.getLong("time") > 0)
    }

    override fun close() {
        modbus.close()
        search.stop(0)
        imply.stop(0)
    }
}
