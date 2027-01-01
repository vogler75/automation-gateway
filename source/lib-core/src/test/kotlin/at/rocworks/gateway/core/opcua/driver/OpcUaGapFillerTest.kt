package at.rocworks.gateway.core.opcua.driver

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import io.vertx.core.Future
import io.vertx.core.Vertx
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

class OpcUaGapFillerTest {
    private val vertx = Vertx.vertx()
    private val context = vertx.getOrCreateContext()

    /** The requests for the time of the server, they are answered by the test. */
    private val timeRequests = LinkedBlockingQueue<CompletableFuture<DateTime>>()

    private val connection = object : OpcUaGapFiller.Connection {
        override val isConnected = false // nothing is read
        override val isStopped = false
        override fun getLoggers(topic: Topic) = listOf("log")
        override fun send(logger: String, values: List<DataPoint>): Future<Int> = Future.succeededFuture(values.size)
        override fun convert(values: List<DataValue>) = CompletableFuture.completedFuture(emptyList<TopicValue>())
        override fun readServerTime() = CompletableFuture<DateTime>().also(timeRequests::add)
    }
    private val filler = OpcUaGapFiller(context, Logger.getAnonymousLogger(), OpcUaHistoryReader({ null }, 1000), 24, 1, 10, connection).also { it.lossDelay = 50 }
    private val node = filler.getNode(Topic.parseTopic("opc/demo/node/i=1")).also {
        it.received(DataValue(Variant(1), StatusCode.GOOD, DateTime(Instant.now().minusSeconds(60)), null), false)
    }

    @AfterEach
    fun close() {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)
    }

    private fun nextRequest() = timeRequests.poll(10, TimeUnit.SECONDS)!!

    private fun answer(request: CompletableFuture<DateTime>) {
        request.complete(DateTime.now())
        val handled = CompletableFuture<Unit>()
        context.runOnContext { handled.complete(Unit) }
        handled.get(10, TimeUnit.SECONDS)
    }

    @Test
    fun `lost notifications end the gap of an unchanged node`() {
        filler.notificationsLost()
        val request = nextRequest()
        assertFalse(node.closeGap())
        answer(request)
        assertTrue(node.closeGap())
    }

    @Test
    fun `the gap of an unchanged node stays open when the connection is lost again`() {
        filler.notificationsLost()
        val request = nextRequest()
        filler.disconnected()
        filler.connected()
        answer(request) // the values of the new connection can still arrive
        assertFalse(node.closeGap())
        answer(nextRequest())
        assertTrue(node.closeGap())
    }

    @Test
    fun `a new subscription ends the gap with its first value`() {
        filler.notificationsLost()
        val request = nextRequest()
        filler.subscriptionLost()
        answer(request)
        assertFalse(node.closeGap())
        filler.disconnected()
        filler.connected()
        assertNull(timeRequests.poll(300, TimeUnit.MILLISECONDS))
        assertEquals(false, node.closeGap())
    }
}
