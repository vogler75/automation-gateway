package at.rocworks.gateway.core.bacnet

import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.service.ServiceHandler
import at.rocworks.gateway.core.service.SubscribeRetry
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger

class BacNetServerTest {
    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }

    @AfterEach
    fun close() {
        vertx.close().get()
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS)

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: $what" }
            Thread.sleep(5)
        }
    }

    @Test
    fun `a refused topic is tried again until it works`() {
        val requests = AtomicInteger()
        val unsubscribed = AtomicInteger()
        vertx.eventBus().consumer<JsonObject>("Opc/demo/Subscribe") {
            if (it.body().getBoolean("LastValues")) it.reply(JsonObject().put("Ok", requests.incrementAndGet() >= 5))
        }
        vertx.eventBus().consumer<JsonObject>("Opc/demo/Unsubscribe") {
            unsubscribed.incrementAndGet()
            it.reply(JsonObject().put("Ok", true))
        }
        ServiceHandler(vertx, Logger.getAnonymousLogger()).registerService("Opc", "demo", "Opc/demo").get()

        val port = DatagramSocket(0).use { it.localPort }
        val server = BacNetServer(
            JsonObject().put("Id", "test").put("Port", port).put("AnnounceInterval", 0)
                .put("BindAddress", "127.0.0.1").put("BroadcastAddress", "127.0.0.255")
                .put("Topics", JsonArray().add(JsonObject().put("Topic", "opc/demo/node/i=1")))
        )
        server.subscribeRetry = SubscribeRetry(20, 40)
        val deployment = vertx.deployVerticle(server).get()
        waitFor("retries") { requests.get() >= 5 }
        Thread.sleep(150)
        assertEquals(5, requests.get())
        vertx.undeploy(deployment).get()
        waitFor("unsubscribe") { unsubscribed.get() == 1 }
    }

    private fun config(port: Int) = JsonObject().put("Id", "test").put("Port", port).put("AnnounceInterval", 1)
        .put("BindAddress", "127.0.0.1").put("BroadcastAddress", "127.0.0.255")

    @Test
    fun `nothing is left after the stop`() {
        fun writers() = Thread.getAllStackTraces().values.count { stack -> stack.any { "writerThread" in it.methodName && "BacNetServer" in it.className } }
        val port = DatagramSocket(0).use { it.localPort }
        val errors = AtomicInteger()
        vertx.exceptionHandler { errors.incrementAndGet() }
        repeat(2) {
            val deployment = vertx.deployVerticle(BacNetServer(config(port))).get()
            waitFor("writer") { writers() == 1 }
            vertx.undeploy(deployment).get()
            DatagramSocket(port, InetAddress.getByName("127.0.0.1")).close()
            waitFor("end of the writer") { writers() == 0 }
        }
        Thread.sleep(1500) // the periodic broadcast would fail now
        assertEquals(0, errors.get())
    }
}
