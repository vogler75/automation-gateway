package at.rocworks.gateway.core.graphql

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.http.WebSocketConnectOptions
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Subscribes by WebSocket, the driver refuses the node i=2. */
class GraphQLSubscriptionTest {
    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val port = ServerSocket(0).use { it.localPort }
    private val client = vertx.createWebSocketClient() // closes its connections when it is garbage collected
    private val messages = LinkedBlockingQueue<JsonObject>()

    @AfterEach
    fun close() {
        vertx.close().get()
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)

    private fun subscribe(query: String): JsonObject {
        vertx.eventBus().consumer<JsonObject>("Opc/demo/Unsubscribe") { it.reply(JsonObject().put("Ok", true)) }
        vertx.eventBus().consumer<JsonObject>("Opc/demo/Subscribe") {
            val topic = Topic.decodeFromJson(it.body().getJsonObject("Topic"))
            if (topic.topicNode == "i=2") it.reply(JsonObject().put("Ok", false).put("Error", "unknown node"))
            else {
                it.reply(JsonObject().put("Ok", true))
                vertx.eventBus().publish(topic.topicName, DataPoint(topic, TopicValue(7)))
            }
        }
        val config = JsonObject().put("Id", "test").put("Host", "127.0.0.1").put("Port", port).put("AuthEnabled", false)
        vertx.deployVerticle(GraphQLServer(config)).get()
        val options = WebSocketConnectOptions().setHost("127.0.0.1").setPort(port).setURI("/graphql").addSubProtocol("graphql-transport-ws")
        val socket = client.connect(options).get()
        socket.textMessageHandler { messages.add(JsonObject(it)) }
        socket.writeTextMessage("""{"type":"connection_init"}""").get()
        assertEquals("connection_ack", next().getString("type"))
        socket.writeTextMessage(JsonObject().put("id", "1").put("type", "subscribe").put("payload", JsonObject().put("query", query)).encode()).get()
        return next()
    }

    private fun next() = messages.poll(10, TimeUnit.SECONDS) ?: error("Timeout")

    @Test
    fun `a node that can't be subscribed is an error`() {
        val message = subscribe("""subscription { NodeValue(System: "demo", NodeId: "i=2") { Value } }""")
        assertEquals("error", message.getString("type"))
        assertTrue(message.encode().contains("unknown node")) { message.encode() }
    }

    @Test
    fun `other nodes of a subscription still work`() {
        val message = subscribe("""subscription { NodeValues(System: "demo", NodeIds: ["i=1", "i=2"]) { NodeId Value } }""")
        assertEquals("next", message.getString("type"))
        assertTrue(message.encode().contains("i=1")) { message.encode() }
        assertEquals(null, messages.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `an error if no node works`() {
        val message = subscribe("""subscription { NodeValues(System: "demo", NodeIds: ["i=2"]) { NodeId Value } }""")
        assertEquals("error", message.getString("type"))
    }
}
