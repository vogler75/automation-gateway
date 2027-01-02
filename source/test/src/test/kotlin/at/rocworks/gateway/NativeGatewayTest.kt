package at.rocworks.gateway

import io.netty.handler.codec.mqtt.MqttQoS.AT_MOST_ONCE
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.http.UpgradeRejectedException
import io.vertx.core.http.WebSocketConnectOptions
import io.vertx.core.json.JsonObject
import io.vertx.mqtt.MqttClient
import io.vertx.mqtt.MqttClientOptions
import io.vertx.mqtt.MqttEndpoint
import io.vertx.mqtt.MqttServer
import io.vertx.mqtt.messages.MqttPublishMessage
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.serialization.StringDeserializer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS

@Tag("native")
class NativeGatewayTest {
    @TempDir
    lateinit var workDir: File

    private val host = "127.0.0.1"
    private val password = UUID.randomUUID().toString()
    private fun <T> Future<T>.awaitResult(): T = toCompletionStage().toCompletableFuture().get(10, SECONDS)

    private fun executable(name: String): File {
        val suffix = if (File.separatorChar == '\\') ".exe" else ""
        val executable = File(System.getProperty("native.dir"), name + suffix)
        check(executable.isFile && executable.canExecute()) { "Build $executable before running nativeTest" }
        return executable
    }

    @ParameterizedTest(name = "{0} starts without a keystore")
    @ValueSource(strings = ["app", "app-plc4x"])
    fun startsWithoutKeystore(name: String) {
        withGateway(executable(name)) { port, _ ->
            check(File(workDir, "security/rocworks-gateway.pfx").length() > 0)
            java.net.Socket(host, port).close()
        }
    }

    private fun createKeystore() {
        // Isolate message routing from first-run certificate generation.
        val security = File(workDir, "security").apply { mkdir() }
        val keytool = File(System.getProperty("java.home"), "bin/keytool")
        val generator = ProcessBuilder(
            keytool.absolutePath, "-genkeypair", "-alias", "client-ai", "-keyalg", "RSA",
            "-storetype", "PKCS12", "-keystore", "rocworks-gateway.pfx",
            "-storepass", "password", "-dname", "CN=localhost", "-ext", "SAN=ip:$host", "-validity", "1"
        ).directory(security).inheritIO().start()
        try {
            check(generator.waitFor(30, SECONDS) && generator.exitValue() == 0)
        } finally {
            if (generator.isAlive) generator.destroyForcibly()
        }
    }

    private fun plantBroker(vertx: Vertx, subscriptions: LinkedBlockingQueue<Pair<MqttEndpoint, String>>): Int {
        val broker = MqttServer.create(vertx).endpointHandler { endpoint ->
            endpoint.subscribeHandler { request ->
                val topics = request.topicSubscriptions()
                endpoint.subscribeAcknowledge(request.messageId(), topics.map { AT_MOST_ONCE })
                topics.forEach { subscriptions.add(endpoint to it.topicName()) }
            }
            endpoint.accept(false)
        }
        return broker.listen(0, host).awaitResult().actualPort()
    }

    @ParameterizedTest(name = "{0} delivers a timestamped reading to Kafka")
    @ValueSource(strings = ["app", "app-plc4x"])
    fun writesKafkaRecords(name: String) {
        createKeystore()
        val vertx = Vertx.vertx()
        try {
            val subscriptions = LinkedBlockingQueue<Pair<MqttEndpoint, String>>()
            val plant = plantBroker(vertx, subscriptions)
            KafkaTestBroker(workDir).run { kafkaPort ->
                withGateway(executable(name), plant, kafkaPort = kafkaPort) { _, _ ->
                    val (driver, path) = subscriptions.poll(10, SECONDS) ?: error("No Kafka input subscription")
                    assertEquals("room/one", path)
                    val payload = Buffer.buffer("""{"reading":{"temperature":21.5},"time":1767225600000}""")
                    driver.publish(path, payload, AT_MOST_ONCE, false, false).awaitResult()

                    val properties = mapOf(
                        "bootstrap.servers" to "$host:$kafkaPort",
                        "enable.auto.commit" to "false",
                        "auto.offset.reset" to "earliest"
                    )
                    KafkaConsumer(properties, StringDeserializer(), StringDeserializer()).use { consumer ->
                        consumer.assign(listOf(TopicPartition("gateway", 0)))
                        val record = consumer.poll(Duration.ofSeconds(25)).firstOrNull()
                            ?: error("No record read back from gateway")
                        assertEquals(path, record.key())
                        val value = JsonObject(record.value()).getJsonObject("Value")
                        assertEquals(21.5, value.getDouble("value"))
                        assertEquals(1767225600000L, value.getLong("sourceTimeMs"))
                    }
                }
            }
        } finally {
            vertx.close().awaitResult()
        }
    }

    @ParameterizedTest(name = "{0} routes binary MQTT and timestamped JSON")
    @ValueSource(strings = ["app", "app-plc4x"])
    fun routesMqttMessages(name: String) {
        val executable = executable(name)
        createKeystore()
        val vertx = Vertx.vertx()
        try {
            val subscriptions = LinkedBlockingQueue<Pair<MqttEndpoint, String>>()
            withGateway(executable, plantBroker(vertx, subscriptions)) { port, _ ->
                val messages = LinkedBlockingQueue<MqttPublishMessage>()
                val acks = LinkedBlockingQueue<List<Int>>()
                val subscriber = MqttClient.create(vertx, MqttClientOptions().setMaxMessageSize(1024 * 1024))
                    .publishHandler { messages.add(it) }
                    .subscribeCompletionHandler { acks.add(it.grantedQoSLevels()) }
                subscriber.connect(port, host).awaitResult()
                val publisher = MqttClient.create(vertx)
                publisher.connect(port, host).awaitResult()

                fun subscribe(topic: String) {
                    subscriber.subscribe(topic, 0).awaitResult()
                    assertEquals(listOf(0), acks.poll(10, SECONDS), "SUBACK for $topic")
                }
                fun receive(topic: String, sequence: Int = 0): Buffer {
                    val message = messages.poll(10, SECONDS) ?: error("No message $sequence for $topic")
                    assertEquals(topic, message.topicName())
                    return message.payload()
                }

                subscribe("local/binary")
                // Exercise multiple collections. A single handshake can pass even if the
                // native runtime stops serving clients after the first few MiB.
                val binary = Buffer.buffer(ByteArray(64 * 1024) { it.toByte() })
                repeat(1024) { sequence ->
                    binary.setInt(0, sequence)
                    publisher.publish("local/binary", binary, AT_MOST_ONCE, false, false).awaitResult()
                    assertArrayEquals(binary.bytes, receive("local/binary", sequence).bytes, "Message $sequence")
                }

                subscribe("mqtt/plant/path/room/one")
                val (driver, path) = subscriptions.poll(10, SECONDS) ?: error("No upstream subscription")
                assertEquals("room/one", path)
                val measurement = Buffer.buffer("""{"reading":{"temperature":21.5},"time":1767225600000}""")
                driver.publish(path, measurement, AT_MOST_ONCE, false, false).awaitResult()
                val point = JsonObject(receive("Mqtt/plant/Path/room/one"))
                val value = point.getJsonObject("value")
                assertEquals(21.5, value.getDouble("value"))
                assertEquals(1767225600000L, value.getLong("sourceTimeMs"))
                assertEquals("plant", point.getJsonObject("topic").getString("systemName"))
                subscriber.disconnect().awaitResult()
                publisher.disconnect().awaitResult()
            }
        } finally {
            vertx.close().awaitResult()
        }
    }

    @ParameterizedTest(name = "{0} accepts MQTT reconnects alongside authenticated GraphQL and OPC UA")
    @ValueSource(strings = ["app", "app-plc4x"])
    fun servesMultipleProtocols(name: String) {
        createKeystore()
        val opcPort = ServerSocket(0, 1, InetAddress.getByName(host)).use { it.localPort }
        val vertx = Vertx.vertx()
        try {
            val simulatedPlc = name == "app-plc4x"
            withGateway(executable(name), opcPort = opcPort, simulatedPlc = simulatedPlc) { mqttPort, output ->
                val httpPort = Regex("GraphQL server started on port ([0-9]+)").find(output)!!.groupValues[1]
                val namespaceIndex = HttpClient.newHttpClient().use { client ->
                    fun post(path: String, body: JsonObject, token: String? = null): HttpResponse<String> {
                        val request = HttpRequest.newBuilder(URI("http://$host:$httpPort/$path"))
                            .timeout(Duration.ofSeconds(10))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(body.encode()))
                        if (token != null) request.header("Authorization", "Bearer $token")
                        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
                    }
                    // Read the local OPC UA server's standard ProductName node through the driver.
                    val query = JsonObject().put("query", """
                        {
                          NodeValue(System: "demo", NodeId: "i=2261") { Value StatusCode }
                          NodeValues(System: "demo", NodeIds: ["i=2261", "s=Missing"]) { StatusCode }
                          BrowseNode(System: "demo", NodeId: "i=85") { BrowseName }
                          ServerInfo(System: "demo") { Namespace }
                        }
                    """.trimIndent())
                    assertEquals(401, post("graphql", query).statusCode())
                    val login = post("auth/login", JsonObject().put("username", "admin").put("password", password))
                    assertEquals(200, login.statusCode())
                    val token = JsonObject(login.body()).getString("access_token")
                    val page = client.send(HttpRequest.newBuilder(URI("http://$host:$httpPort/ui/")).build(), HttpResponse.BodyHandlers.ofString())
                    assertEquals(200, page.statusCode()) // its resources are in the executable
                    val gateway = post("graphql", JsonObject().put("query", "{ Gateway { Version HeapUsed Threads } Components { Id } }"), token)
                    JsonObject(gateway.body()).let {
                        check(!it.containsKey("errors")) { gateway.body() }
                        check(it.getJsonObject("data").getJsonObject("Gateway").getString("Version").first().isDigit()) { gateway.body() }
                    }
                    val response = post("graphql", query, token)
                    assertEquals(200, response.statusCode())
                    val body = JsonObject(response.body())
                    check(!body.containsKey("errors")) { response.body() }
                    val data = body.getJsonObject("data")
                    assertEquals("Automation Gateway OPC UA Server", data.getJsonObject("NodeValue").getString("Value"))
                    assertEquals("Good", data.getJsonObject("NodeValue").getString("StatusCode"))
                    val statuses = data.getJsonArray("NodeValues").map { (it as JsonObject).getString("StatusCode") }
                    assertEquals(listOf("Good", "Bad_NodeIdUnknown"), statuses)
                    check(data.getJsonArray("BrowseNode").any { (it as JsonObject).getString("BrowseName") == "Server" })
                    if (simulatedPlc) {
                        val plcQuery = """{ NodeValue(Type: Plc, System: "sim", NodeId: "RANDOM/sensor:INT") { Value } }"""
                        val plc = post("graphql", JsonObject().put("query", plcQuery), token)
                        val value = JsonObject(plc.body()).getJsonObject("data")?.getJsonObject("NodeValue")?.getString("Value")
                        check(value?.toIntOrNull() != null) { plc.body() }
                    }
                    checkGraphQLSubscription(vertx, httpPort.toInt(), token)
                    val namespaces = data.getJsonObject("ServerInfo").getJsonArray("Namespace")
                    namespaces.toList().indexOf("urn:rocworks:automation-gateway:opcua:server").also {
                        check(it > 0) { "Gateway namespace missing from $namespaces" }
                    }
                }
                // A bound socket can still stop responding after the initial handshake.
                repeat(6) { attempt ->
                    if (attempt > 0) Thread.sleep(2000)
                    val client = MqttClient.create(vertx)
                    client.connect(mqttPort, host).awaitResult()
                    client.disconnect().awaitResult()
                }
                // The gateway mirrors ProductName into its own namespace. Monitor the mirror
                // so the test exercises the managed address space as well as the client.
                val messages = LinkedBlockingQueue<MqttPublishMessage>()
                val monitor = MqttClient.create(vertx).publishHandler { messages.add(it) }
                monitor.connect(mqttPort, host).awaitResult()
                val topics = listOf(
                    "Opc/demo/Node/ns=$namespaceIndex;s=Opc/demo/Node/i=2261",
                    "Opc/demo/Path/Objects/Server/ServerStatus/BuildInfo/ProductName"
                )
                for (topic in topics) {
                    monitor.subscribe(topic, 0).awaitResult()
                    val notification = messages.poll(10, SECONDS) ?: error("No OPC UA data change on $topic")
                    assertEquals(topic, notification.topicName())
                    val value = JsonObject(notification.payload()).getJsonObject("value")
                    assertEquals("Automation Gateway OPC UA Server", value.getString("value"))
                    monitor.unsubscribe(topic).awaitResult()
                }
                monitor.disconnect().awaitResult()
                val wsPort = Regex("port ([0-9]+) Websocket").find(output)!!.groupValues[1].toInt()
                val options = WebSocketConnectOptions().setHost(host).setPort(wsPort)
                    .setURI("/mqtt").addSubProtocol("mqtt")
                val socket = vertx.createWebSocketClient().connect(options).awaitResult()
                val frames = LinkedBlockingQueue<Buffer>()
                socket.binaryMessageHandler { frames.add(it) }
                // MQTT 3.1.1 CONNECT, clean session, client ID "test".
                val connect = Buffer.buffer(byteArrayOf(0x10, 16, 0, 4)).appendString("MQTT")
                    .appendBytes(byteArrayOf(4, 2, 0, 30, 0, 4)).appendString("test")
                socket.writeBinaryMessage(connect).awaitResult()
                assertArrayEquals(byteArrayOf(0x20, 2, 0, 0), frames.poll(10, SECONDS)?.bytes)
                socket.close().awaitResult()
            }
        } finally {
            vertx.close().awaitResult()
        }
    }

    private fun checkGraphQLSubscription(vertx: Vertx, port: Int, token: String) {
        val options = WebSocketConnectOptions().setHost(host).setPort(port)
            .setURI("/graphql").addSubProtocol("graphql-transport-ws")
        val client = vertx.createWebSocketClient()
        val rejected = assertThrows(ExecutionException::class.java) {
            client.connect(options.putHeader("Authorization", "Bearer invalid")).awaitResult()
        }
        assertEquals(401, (rejected.cause as UpgradeRejectedException).status)

        val socket = client.connect(options.putHeader("Authorization", "Bearer $token")).awaitResult()
        try {
            val messages = LinkedBlockingQueue<String>()
            socket.textMessageHandler { messages.add(it) }
            fun receive() = JsonObject(messages.poll(10, SECONDS) ?: error("No GraphQL WebSocket response"))
            socket.writeTextMessage("""{"type":"connection_init"}""").awaitResult()
            assertEquals("connection_ack", receive().getString("type"))

            val query = """subscription { NodeValue(System: "demo", NodeId: "i=2261") { Value StatusCode } }"""
            val request = JsonObject().put("id", "1").put("type", "subscribe")
                .put("payload", JsonObject().put("query", query))
            socket.writeTextMessage(request.encode()).awaitResult()
            val response = receive()
            assertEquals("next", response.getString("type"), response.encode())
            val value = response.getJsonObject("payload").getJsonObject("data").getJsonObject("NodeValue")
            assertEquals("Automation Gateway OPC UA Server", value.getString("Value"))
            assertEquals("Good", value.getString("StatusCode"))
            socket.writeTextMessage("""{"id":"1","type":"complete"}""").awaitResult()
        } finally {
            socket.close().awaitResult()
        }
    }

    @Test
    fun forwardsModbusToOpenSearchAndImply() {
        createKeystore()
        val store = File(workDir, "security/rocworks-gateway.pfx")
        LoggerTestEndpoints(host, store).use { endpoints ->
            withGateway(
                executable("app-plc4x"),
                extraConfig = endpoints.config(),
                options = listOf("-Djavax.net.ssl.trustStore=${store.absolutePath}", "-Djavax.net.ssl.trustStorePassword=password")
            ) { _, _ -> endpoints.verifyDelivery() }
        }
    }

    private fun withGateway(
        executable: File,
        brokerPort: Int? = null,
        opcPort: Int? = null,
        kafkaPort: Int? = null,
        simulatedPlc: Boolean = false,
        extraConfig: String = "",
        options: List<String> = emptyList(),
        test: (Int, String) -> Unit
    ) {
        val config = File(workDir, "config-test.yaml")
        config.writeText("""
            Servers:
              Mqtt:
                - Id: local
                  Host: "$host"
                  Port: 0
                  MaxMessageSizeKb: 8192
        """.trimIndent())
        if (opcPort != null) config.appendText("\n" + """
                - Id: ws
                  Host: "$host"
                  Port: 0
                  Websocket: true
              GraphQL:
                - Id: api
                  Host: "$host"
                  Port: 0
                  AuthEnabled: true
              OpcUa:
                - Id: server
                  Port: $opcPort
                  BindAddresses: ["$host"]
                  EndpointAddresses: ["$host"]
                  Topics:
                    - Topic: Opc/demo/Node/i=2261
            Drivers:
              OpcUa:
                - Id: demo
                  EndpointUrl: "opc.tcp://$host:$opcPort/server"
                  SecurityPolicyUri: http://opcfoundation.org/UA/SecurityPolicy#None
        """.trimIndent())
        if (simulatedPlc) config.appendText("\n" + """
              Plc4x:
                - Id: sim
                  Url: "simulated:local"
                  ReadTimeout: 5000
        """.trimIndent().prependIndent("  "))
        if (brokerPort != null) config.appendText("\n" + """
            Drivers:
              Mqtt:
                - Id: plant
                  Host: "$host"
                  Port: $brokerPort
                  Format: Json
                  CustomJson:
                    Value: reading.temperature
                    TimestampMs: time
        """.trimIndent())
        if (kafkaPort != null) config.appendText("\n" + """
            Loggers:
              Kafka:
                - Id: Kafka1
                  Servers: "$host:$kafkaPort"
                  TopicName: gateway
                  Format: Json
                  LogLevel: FINE
                  Logging:
                    - Topic: mqtt/plant/path/room/one
        """.trimIndent())
        if (extraConfig.isNotEmpty()) config.appendText("\n$extraConfig")
        val log = StringBuffer()
        val process = ProcessBuilder(listOf(executable.absolutePath) + options + config.name)
            .directory(workDir)
            .redirectErrorStream(true)
            .apply {
                environment().keys.removeIf { it.startsWith("GATEWAY_", ignoreCase = true) }
                environment()["ADMIN_PASSWORD"] = password
                environment()["JWT_SECRET"] = UUID.randomUUID().toString() + UUID.randomUUID()
            }
            .start()
        val reader = Thread.startVirtualThread {
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { log.appendLine(it) }
            }
        }
        try {
            val portPattern = Regex("MQTT server started and listening on port ([0-9]+) +MaxMessageSize")
            val deadline = System.nanoTime() + SECONDS.toNanos(60)
            while (process.isAlive && System.nanoTime() < deadline) {
                val output = log.toString()
                val port = portPattern.find(output)?.groupValues?.get(1)?.toInt()
                val driverReady = brokerPort == null || "MqttDriver/plant started successfully" in output
                val servicesReady = opcPort == null || ("GraphQL server started on port" in output &&
                    "OpcUaDriver/demo started successfully" in output && "MqttServer/ws started successfully" in output)
                val kafkaReady = kafkaPort == null || "KafkaLogger/Kafka1 started successfully" in output
                val plcReady = !simulatedPlc || "Plc4xDriver/sim started successfully" in output
                if (port != null && driverReady && servicesReady && kafkaReady && plcReady) {
                    test(port, output)
                    check(process.isAlive) { "Gateway exited during the test" }
                    return
                }
                Thread.sleep(100)
            }
            if (!process.isAlive) error("Gateway exited with code ${process.exitValue()}")
            error("Gateway failed to start within 60 seconds")
        } catch (failure: Throwable) {
            System.err.println(log)
            throw failure
        } finally {
            process.destroy()
            if (!process.waitFor(5, SECONDS)) process.destroyForcibly().waitFor(5, SECONDS)
            reader.join(1000)
        }
    }
}
