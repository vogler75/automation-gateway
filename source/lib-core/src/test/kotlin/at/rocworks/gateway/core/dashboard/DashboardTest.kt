package at.rocworks.gateway.core.dashboard

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.opcua.loadTestKeyStore
import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.Component.ComponentType
import at.rocworks.gateway.core.service.ComponentHandler
import at.rocworks.gateway.core.service.ComponentLogger
import at.rocworks.gateway.core.service.ComponentMetrics
import io.netty.handler.codec.mqtt.MqttQoS
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.mqtt.MqttEndpoint
import io.vertx.mqtt.MqttServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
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
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger

/** The page and its queries on the GraphQL server of a gateway. */
class DashboardTest {
    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val http = HttpClient.newHttpClient()
    private val port = freePort()
    private val unique = System.nanoTime().toString()
    private lateinit var handler: ComponentHandler

    private fun freePort() = ServerSocket(0).use { it.localPort }

    @AfterEach
    fun close() {
        handler.getComponents().forEach { handler.deleteComponent(it.type, it.id) } // the list is shared by all handlers
        vertx.close().get()
        http.close()
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: $what" }
            Thread.sleep(20)
        }
    }

    private fun list(vararg configs: JsonObject) = JsonArray(configs.toList())

    private fun start(
        server: JsonObject = JsonObject(), servers: JsonObject = JsonObject(), drivers: JsonObject = JsonObject(), loggers: JsonObject = JsonObject(),
        auth: Boolean = false, factory: (ComponentType, JsonObject) -> Component? = Component::defaultFactory
    ) {
        val api = JsonObject().put("Id", "api").put("Host", "127.0.0.1").put("Port", port).put("AuthEnabled", auth).mergeIn(server)
        val config = JsonObject()
            // Another order than in the answers
            .put("Loggers", loggers).put("Servers", servers.copy().put("GraphQL", list(api))).put("Drivers", drivers)
        handler = ComponentHandler(vertx, config, factory)
        waitFor("http server") { try { get("/healthz").statusCode() == 200 } catch (e: IOException) { false } }
    }

    private fun get(path: String, method: String = "GET", vararg headers: String): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).method(method, HttpRequest.BodyPublishers.noBody())
        if (headers.isNotEmpty()) request.headers(*headers)
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun post(path: String, body: JsonObject, token: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body.encode()))
        token?.let { request.header("Authorization", "Bearer $it") }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun query(text: String): JsonObject {
        val result = JsonObject(post("/graphql", JsonObject().put("query", text)).body())
        assertFalse(result.containsKey("errors")) { result.encode() }
        return result.getJsonObject("data")
    }

    private fun JsonObject.list(name: String) = getJsonArray(name).map { it as JsonObject }
    private fun component(fields: String, id: String) = query("{ Components { Id $fields } }").list("Components").single { it.getString("Id") == id }
    private fun messages(arguments: String) = query("{ Messages($arguments) { Time Level Type Id Message } }").list("Messages")

    private fun HttpResponse<*>.header(name: String): String? = headers().firstValue(name).orElse(null)

    private fun checkHeaders(response: HttpResponse<*>) {
        val policy = response.header("Content-Security-Policy")!!.split("; ")
        assertTrue(policy.containsAll(listOf("default-src 'self'", "frame-ancestors 'none'", "base-uri 'none'", "form-action 'self'"))) { "$policy" }
        assertFalse(policy.any { "unsafe" in it })
        assertEquals("nosniff", response.header("X-Content-Type-Options"))
        assertEquals("no-referrer", response.header("Referrer-Policy"))
        assertEquals("no-cache", response.header("Cache-Control"))
    }

    @Test
    fun `the files are public`() {
        start(auth = true)
        DashboardFiles.names.forEach { name ->
            val response = http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/ui/$name")).build(), HttpResponse.BodyHandlers.ofByteArray())
            assertEquals(200, response.statusCode(), name)
            assertArrayEquals(javaClass.getResourceAsStream("/${DashboardFiles.RESOURCES}/$name")!!.readBytes(), response.body(), name)
            val type = mapOf("html" to "text/html", "css" to "text/css", "js" to "text/javascript", "svg" to "image/svg+xml").getValue(name.substringAfterLast('.'))
            assertEquals(type, response.header("Content-Type")!!.substringBefore(';'), name)
            checkHeaders(response)

            val eTag = response.header("ETag")!!
            listOf(eTag, "W/$eTag", "\"x\", $eTag", "*").forEach {
                val cached = get("/ui/$name", "GET", "If-None-Match", it)
                assertEquals(304, cached.statusCode(), it)
                assertEquals("", cached.body())
                assertEquals(eTag, cached.header("ETag"))
            }
            assertEquals(200, get("/ui/$name", "GET", "If-None-Match", "\"x\"").statusCode())
            get("/ui/$name", "HEAD").let {
                assertEquals(200, it.statusCode())
                assertEquals("${response.body().size}", it.header("Content-Length"))
            }
        }
        assertEquals(get("/ui/index.html").body(), get("/ui/").body())
        assertEquals("text/html; charset=utf-8", get("/ui/").header("Content-Type"))
        listOf("/", "/ui").forEach {
            val response = get(it)
            assertEquals(302, response.statusCode(), it)
            assertEquals("/ui/", URI("http://h$it").resolve(response.header("Location")!!).path, it)
        }
        get("/ui/info.json").let {
            assertEquals("""{"authEnabled":true,"configuration":false}""", it.body())
            assertEquals("application/json", it.header("Content-Type"))
            checkHeaders(it)
        }
    }

    @Test
    fun `nothing else is served`() {
        start()
        assertEquals("""{"authEnabled":false,"configuration":false}""", get("/ui/info.json").body())
        listOf("x", "../version.properties", "%2e%2e/version.properties", "..%2fversion.properties", "//index.html", "index.html/", "INDEX.HTML", "%00").forEach { name ->
            // The Java client would change some of these paths
            val status = Socket(InetAddress.getLoopbackAddress(), port).use {
                it.soTimeout = 5000
                it.getOutputStream().write("GET /ui/$name HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n".toByteArray())
                it.getInputStream().bufferedReader().readLine()
            }
            assertTrue(status.contains("404") || status.contains("400")) { "$name $status" }
        }
        assertEquals(404, get("/other").statusCode())
        assertEquals(405, get("/ui/", "POST").statusCode())
    }

    @Test
    fun `the dashboard can be turned off`() {
        fun samplers() = Thread.getAllStackTraces().keys.count { it.name == "dashboard-sampler" }
        val before = samplers()
        start(JsonObject().put("DashboardEnabled", false))
        Thread.sleep(200)
        assertEquals(before, samplers())
        listOf("/", "/ui", "/ui/", "/ui/index.html", "/ui/info.json").forEach { assertEquals(404, get(it).statusCode(), it) }
        val data = query("{ GatewayHistory { Time } ComponentHistory { Id Samples { Time } } Gateway { CpuCores Version } }")
        assertEquals("""{"GatewayHistory":[],"ComponentHistory":[{"Id":"api","Samples":[]}],"Gateway":{"CpuCores":null,"Version":"1""", data.encode().substringBefore("."))
    }

    @Test
    fun `the data needs a login`() {
        start(auth = true)
        listOf("Gateway { Version }", "Components { Id }", "ComponentHistory { Id }", "GatewayHistory { Time }", "Messages { Message }").forEach {
            val query = JsonObject().put("query", "{ $it }")
            assertEquals(401, post("/graphql", query).statusCode(), it)
            assertEquals(401, post("/graphql", query, "x").statusCode(), it)
        }
        val login = post("/auth/login", JsonObject().put("username", "admin").put("password", System.getenv("ADMIN_PASSWORD") ?: "changeme"))
        val token = JsonObject(post("/auth/refresh", JsonObject(), JsonObject(login.body()).getString("access_token")).body()).getString("access_token")
        assertTrue(post("/graphql", JsonObject().put("query", "{ Components { Id } }"), token).body().contains("api"))
    }

    @Test
    fun `the page is there while the schema is not ready`() {
        start(JsonObject().put("Schemas", list(JsonObject().put("System", "missing$unique"))))
        assertEquals(200, get("/ui/").statusCode())
        assertEquals("""{"authEnabled":false,"configuration":false}""", get("/ui/info.json").body())
        assertEquals(503, post("/graphql", JsonObject().put("query", "{ __typename }")).statusCode())
    }

    @Test
    fun `a server that is stopped closes its port`() {
        start()
        handler.undeployComponent(ComponentType.GraphQLServer, "api")
        waitFor("stop") { handler.isStopped() }
        assertThrows(IOException::class.java) { get("/healthz") }
        handler.deployComponent(ComponentType.GraphQLServer, "api")
        waitFor("start") { try { get("/healthz").statusCode() == 200 } catch (e: IOException) { false } }
        waitFor("sample") { query("{ GatewayHistory { Time } }").list("GatewayHistory").size == 1 }
    }

    @Test
    fun `the gateway shows its process`() {
        start()
        val before = Instant.now()
        val gateway = query("{ Gateway { Version StartTime Time UptimeSeconds Java Os Processors HeapUsed HeapMax Threads } }").getJsonObject("Gateway")
        assertTrue(gateway.map { it.value }.none { it == null || it == "" }) { gateway.encode() }
        assertTrue(Instant.parse(gateway.getString("Time")) in before..Instant.now())
        assertTrue(Instant.parse(gateway.getString("StartTime")) < before)
        assertTrue(gateway.getDouble("HeapUsed") in 1.0..gateway.getDouble("HeapMax"))
    }

    /** An MQTT driver and logger with real values */
    @Test
    fun `the components show their numbers and the history`() {
        val messages = CopyOnWriteArrayList<String>()
        val subscriptions = CopyOnWriteArrayList<String>()
        lateinit var source: MqttEndpoint
        fun broker(accepted: (MqttEndpoint) -> Unit) = MqttServer.create(vertx).endpointHandler { endpoint ->
            endpoint.subscribeHandler { message ->
                endpoint.subscribeAcknowledge(message.messageId(), message.topicSubscriptions().map { MqttQoS.AT_MOST_ONCE })
                subscriptions.addAll(message.topicSubscriptions().map { it.topicName() })
            }
            endpoint.publishHandler { messages.add(it.payload().toString()) }
            endpoint.publishAutoAck(true)
            accepted(endpoint)
            endpoint.accept(false)
        }.listen(0, "127.0.0.1").get().actualPort()

        val sourcePort = broker { source = it }
        val targetPort = broker { }
        val mqtt = JsonObject().put("Host", "127.0.0.1").put("ReconnectInterval", 50).put("Format", "Raw").put("Username", "operator").put("Password", "top-secret")
        val driver = "line$unique"
        val logger = "out$unique"
        start(
            drivers = JsonObject().put("Mqtt", list(mqtt.copy().put("Id", driver).put("Port", sourcePort), mqtt.copy().put("Id", "off").put("Enabled", false))),
            loggers = JsonObject().put("Mqtt", list(mqtt.copy().put("Id", logger).put("Port", targetPort).put("Topic", "out").put("Qos", 1)
                .put("Logging", list(JsonObject().put("Topic", "mqtt/$driver/path/a")))))
        )
        waitFor("subscription") { "a" in subscriptions }
        waitFor("first sample") { query("{ GatewayHistory { Time } }").list("GatewayHistory").isNotEmpty() }
        repeat(20) { source.publish("a", Buffer.buffer("$it"), MqttQoS.AT_MOST_ONCE, false, false).get() }
        waitFor("values") { component("ValuesOut", logger).getDouble("ValuesOut") == 20.0 }

        val components = query("""{ Components { Group Type Id Enabled State Since LastError LastErrorTime Endpoint Sources { Type Id } ValuesIn ValuesOut
            ValuesLost WriteFailures SubscriptionFailures SubscribedTopics QueueSize QueueCapacity QueueUnit } }""").list("Components")
        assertEquals(listOf("Driver $driver Connected", "Driver off Stopped", "Server api Running", "Logger $logger Connected"),
            components.map { "${it.getString("Group")} ${it.getString("Id")} ${it.getString("State")}" })
        components.forEach { Instant.parse(it.getString("Since")) }
        components[0].let {
            assertEquals("MqttDriver", it.getString("Type"))
            assertEquals("mqtt://127.0.0.1:$sourcePort", it.getString("Endpoint"))
            assertEquals(20.0, it.getDouble("ValuesIn"))
            assertEquals(1, it.getInteger("SubscribedTopics"))
            listOf("Sources", "ValuesLost", "QueueSize", "QueueUnit").forEach { name -> assertNull(it.getValue(name), name) }
        }
        assertEquals(false, components[1].getBoolean("Enabled"))
        assertEquals("127.0.0.1:$port", components[2].getString("Endpoint"))
        components[3].let {
            assertEquals(JsonArray().add(JsonObject().put("Type", "MqttDriver").put("Id", driver)), it.getJsonArray("Sources"))
            assertEquals(listOf<Any?>(20.0, 0.0, 0.0, 10000.0, "Values"), listOf("ValuesIn", "ValuesLost", "QueueSize", "QueueCapacity", "QueueUnit").map(it::getValue))
        }

        fun history() = query("{ GatewayHistory(Minutes: 1) { Time CpuCores HeapUsed InRate OutRate Lost } }").list("GatewayHistory")
        waitFor("second sample") { history().size > 1 }
        history()[1].let {
            val seconds = history().map { sample -> Instant.parse(sample.getString("Time")).toEpochMilli() / 1000.0 }.let { times -> times[1] - times[0] }
            assertEquals(20.0, it.getDouble("InRate") * seconds, 1.0)
            assertEquals(20.0, it.getDouble("OutRate") * seconds, 1.0)
            assertEquals(0.0, it.getDouble("Lost"))
            assertTrue(it.getDouble("CpuCores") > 0)
        }
        val samples = query("{ ComponentHistory { Type Id Samples { Time Connected InRate OutRate Lost QueueSize } } }").list("ComponentHistory")
        assertEquals(components.map { it.getString("Id") }, samples.map { it.getString("Id") })
        assertEquals(listOf(true, false, true, true), samples.map { it.list("Samples")[1].getBoolean("Connected") })
        assertTrue(samples[0].list("Samples")[1].getDouble("InRate") > 0)
        assertEquals(1, query("{ ComponentHistory(Type: \"MqttLogger\", Id: \"$logger\") { Id } }").list("ComponentHistory").size)

        handler.deleteComponent(ComponentType.MqttLogger, logger)
        assertEquals(listOf(driver, "off", "api"), query("{ ComponentHistory { Id } }").list("ComponentHistory").map { it.getString("Id") })
        val all = query("{ Components { Endpoint LastError } Messages(Last: 1000) { Message } }").encode()
        listOf("top-secret", "operator").forEach { assertFalse(all.contains(it)) { all } }
    }

    @Test
    fun `servers that can not be started are failed`(@TempDir directory: Path) {
        loadTestKeyStore(directory)
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { used ->
            start(
                servers = JsonObject()
                    .put("Mqtt", list(JsonObject().put("Id", "mqtt$unique").put("Host", "127.0.0.1").put("Port", used.localPort), JsonObject().put("Id", "wrong").put("Port", "abc")))
                    .put("OpcUa", list(JsonObject().put("Id", "opc$unique").put("BindAddresses", JsonArray().add("127.0.0.1")).put("EndpointAddresses", JsonArray().add("127.0.0.1")).put("Port", used.localPort))),
                drivers = JsonObject().put("Mqtt", list(JsonObject().put("Id", "driver").put("Port", "abc").put("Password", "abc")))
            )
            fun states() = query("{ Components { Id State LastError LastErrorTime Endpoint } }").list("Components").associateBy { it.getString("Id") }
            waitFor("failed servers ${states()}") { states().let { it.getValue("mqtt$unique").getString("State") == "Failed" && it.getValue("opc$unique").getString("State") == "Failed" } }
            states().let { states ->
                assertTrue(states.getValue("mqtt$unique").getString("LastError").contains("in use")) { "$states" }
                assertEquals("Can't listen on 127.0.0.1 port ${used.localPort}, is the port in use?", states.getValue("opc$unique").getString("LastError"))
                assertEquals("Failed", states.getValue("wrong").getString("State"))
                assertEquals("Disconnected", states.getValue("driver").getString("State"))
                listOf("wrong", "driver").forEach { assertTrue(states.getValue(it).getString("LastError").startsWith("Can't be created")) }
                Instant.parse(states.getValue("driver").getString("LastErrorTime"))
                assertFalse(states.getValue("driver").encode().contains("abc")) { states.getValue("driver").encode() }
            }
            assertTrue(messages("Type: \"OpcUaServer\"").any { it.getString("Message").startsWith("Can't listen on 127.0.0.1") })
        }
        handler.deployComponent(ComponentType.MqttServer, "mqtt$unique")
        waitFor("start") { component("State", "mqtt$unique").getString("State") == "Running" }
        handler.undeployComponent(ComponentType.MqttServer, "mqtt$unique")
        waitFor("stop") { component("State", "mqtt$unique").getString("State") == "Stopped" }
    }

    private class Fake(config: JsonObject) : Component(config) {
        override val metrics = ComponentMetrics()
        override fun getComponentGroup() = ComponentGroup.Logger
        override fun getComponentId() = config.getString("Id")!!
        override fun getComponentConfig() = config
    }

    @Test
    fun `the messages have no secrets and the newest is the first`() {
        val loggers = mutableListOf<Logger>()
        start(
            loggers = JsonObject()
                .put("InfluxDB", list(JsonObject().put("Id", "a$unique").put("Token", "token-of-influx")))
                .put("Kafka", list(JsonObject().put("Id", "b$unique").put("Configs", JsonObject().put("ssl.key.password", "key-of-kafka"))))
        ) { type, config ->
            Component.defaultFactory(type, config) ?: Fake(config).also {
                val name = if (type == ComponentType.InfluxDBLogger) "InfluxDBLoggerV1" else type.name
                loggers.add(ComponentLogger.getLogger(name, config.getString("Id")).also { logger -> logger.level = Level.ALL })
            }
        }
        val (influx, kafka) = loggers
        val long = "x".repeat(500)
        influx.info("first")
        kafka.warning("$long\n  at line 2")
        influx.log(Level.SEVERE, "write {0} failed", arrayOf<Any>(3))
        kafka.log(Level.SEVERE, "no connection", IOException("key-of-kafka is wrong"))
        influx.fine("details")
        kafka.warning("token-of-influx and http://joe:pw-in-url@host?password=unknown") // not its own one
        kafka.finest("most details")

        val newest = messages("Last: 7")
        assertEquals(
            listOf("most details", "*** and http://***@host?password=***", "details", "no connection\njava.io.IOException: *** is wrong", "write 3 failed", "$long\n  at line 2", "first"),
            newest.map { it.getString("Message") }
        )
        assertEquals(newest.map { Instant.parse(it.getString("Time")) }.sortedDescending(), newest.map { Instant.parse(it.getString("Time")) })
        assertEquals(listOf<Any?>("SEVERE", "InfluxDBLogger", "a$unique"), newest[4].run { listOf(getString("Level"), getString("Type"), getString("Id")) })

        fun count(arguments: String) = messages("$arguments, Last: 100").count { it.getString("Id").endsWith(unique) }
        assertEquals(listOf(2, 4, 5, 6), listOf("SEVERE", "WARNING", "INFO", "FINE").map { count("Level: \"$it\"") })
        assertEquals(3, count("Type: \"InfluxDBLogger\""))
        assertEquals(4, count("Id: \"b$unique\""))
        assertEquals(1, messages("Last: 0").size)
        assertTrue(messages("Type: \"GraphQLServer\"").isNotEmpty())
        val error = JsonObject(post("/graphql", JsonObject().put("query", "{ Messages(Level: \"LOUD\") { Message } }")).body())
        assertTrue(error.getJsonArray("errors").encode().contains("Unknown level [LOUD]")) { error.encode() }
    }
}
