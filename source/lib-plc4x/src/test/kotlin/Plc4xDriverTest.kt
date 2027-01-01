import at.rocworks.gateway.core.service.ConnectionStatus.State
import at.rocworks.gateway.core.data.CodecDataPoint
import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.EventBus
import at.rocworks.gateway.core.data.LastValueFilter
import at.rocworks.gateway.core.data.Topic

import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.apache.plc4x.java.api.PlcDriverManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.logging.Logger
import kotlin.random.Random

/** Runs the driver with the real S7 and Modbus drivers of PLC4X against simulated devices. */
class Plc4xDriverTest {
    private val vertx = Vertx.vertx().also { it.eventBus().registerDefaultCodec(DataPoint::class.java, CodecDataPoint()) }
    private val modbus = FakeModbus()
    private val s7 = FakeS7()
    private var deployment = ""
    private lateinit var driver: Plc4xDriver

    @AfterEach
    fun close() {
        vertx.close().get()
        modbus.close()
        s7.close()
    }

    private companion object {
        const val NOT_A_NUMBER = -999
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)

    private fun start(url: String, pollingTime: Long, oldNew: Boolean = true) {
        val config = JsonObject().put("Id", "test").put("Url", url).put("RetryWaitTime", 300)
        if (pollingTime > 0) config.put("Polling", JsonObject().put("Time", pollingTime).put("OldNew", oldNew))
        driver = Plc4xDriver(config)
        deployment = vertx.deployVerticle(driver).get()
    }

    private fun startModbus(pollingTime: Long = 100, oldNew: Boolean = true, timeout: Int = 1000) =
        start("modbus-tcp://127.0.0.1:${modbus.port}?request-timeout-ms=$timeout", pollingTime, oldNew)

    /** Number of values which arrive in this time. */
    private fun rate(values: List<Int>, ms: Long): Int {
        val before = values.size
        Thread.sleep(ms)
        return values.size - before
    }

    private fun startS7(pollingTime: Long = 100) =
        start("s7://127.0.0.1:${s7.port}?controller-type=S7_1200&read-timeout-ms=1000", pollingTime)

    private fun request(operation: String, address: String, client: String): Boolean {
        val topic = Topic.parseTopic("plc/test/node/$address")
        val body = JsonObject().put("ClientId", client).put("Topic", topic.encodeToJson())
        return vertx.eventBus().request<JsonObject>("Plc/test/$operation", body).get().body().getBoolean("Ok")
    }

    private fun collectValues(address: String): List<Any?> {
        val values = CopyOnWriteArrayList<Any?>()
        vertx.eventBus().consumer<DataPoint>("plc/test/node/$address") { values.add(it.body().value.value) }
        assertTrue(request("Subscribe", address, "client")) { "Subscribe to $address was refused" }
        return values
    }

    private fun collect(address: String): List<Int> {
        val values = CopyOnWriteArrayList<Int>()
        vertx.eventBus().consumer<DataPoint>("plc/test/node/$address") { values.add((it.body().value.value as? Number)?.toInt() ?: NOT_A_NUMBER) }
        return values
    }

    private fun subscribe(address: String, client: String = "client"): List<Int> {
        val values = collect(address)
        assertTrue(request("Subscribe", address, client)) { "Subscribe to $address was refused" }
        return values
    }

    private fun waitFor(what: String, seconds: Int = 8, condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds.toLong())
        while (!condition()) {
            assertTrue(System.nanoTime() < end) { "Timeout: $what" }
            Thread.sleep(10)
        }
    }

    @Test
    fun `an array is published when one of its elements changes`() {
        (1..3).forEach { modbus.registers[it] = it }
        startModbus()
        val values = collectValues("holding-register:1[0..2]:INT")
        waitFor("first value") { values.lastOrNull() == JsonArray("[1,2,3]") }
        modbus.registers[3] = 7
        waitFor("changed value") { values.lastOrNull() == JsonArray("[1,2,7]") }
        Thread.sleep(300)
        assertEquals(2, values.size) { "$values" }
    }

    // S7

    @Test
    fun `S7 values arrive and follow changes`() {
        s7.blocks[1] = intArrayOf(7)
        startS7()
        val values = subscribe("%DB1.DBW0:INT")
        waitFor("first value") { values.lastOrNull() == 7 }
        s7.blocks[1] = intArrayOf(8)
        waitFor("changed value") { values.lastOrNull() == 8 }
        assertEquals(listOf(7, 8), values)
    }

    @Test
    fun `many neighbouring S7 tags have correct values`() {
        // PLC4X 1.0.0 returns wrong values if all of them are in the same request
        s7.blocks[1] = IntArray(300) { it }
        startS7()
        val values = (0 until 300).associateWith { subscribe("%DB1.DBW${it * 2}:INT") }
        waitFor("all values") { values.values.none { it.isEmpty() } }
        s7.blocks[1] = IntArray(300) { it + 1000 }
        waitFor("all changes") { values.values.all { it.last() >= 1000 } }
        values.forEach { (index, received) -> assertTrue(received.all { it == index || it == index + 1000 }) { "Tag $index: $received" } }
    }

    @Test
    fun `an S7 array which exceeds a PDU is not published as raw bytes`() {
        s7.blocks[1] = IntArray(300) { it }
        startS7()
        val large = subscribe("%DB1.DBW10[0..199]:INT")
        val small = collectValues("%DB1.DBW10[0..9]:INT")
        waitFor("small array") { small.lastOrNull() == JsonArray((5..14).toList()) }
        Thread.sleep(500)
        assertTrue(large.isEmpty()) { "$large" }
    }

    @Test
    fun `a missing S7 data block doesn't stop the others and is read when it appears`() {
        s7.blocks[1] = intArrayOf(1, 2, 3)
        startS7()
        val missing = subscribe("%DB9.DBW0:INT")
        val good = listOf(0, 2, 4).map { subscribe("%DB1.DBW$it:INT") }
        waitFor("values of the good tags") { good.map { it.lastOrNull() } == listOf(1, 2, 3) }
        s7.blocks[1] = intArrayOf(11, 12, 13)
        waitFor("changes of the good tags") { good.map { it.last() } == listOf(11, 12, 13) }
        assertTrue(missing.isEmpty())
        s7.blocks[9] = intArrayOf(5)
        waitFor("value of the new data block") { missing.lastOrNull() == 5 }
    }

    @Test
    fun `S7 values continue after a connection loss`() {
        s7.blocks[1] = intArrayOf(1)
        startS7()
        val values = subscribe("%DB1.DBW0:INT")
        waitFor("first value") { values.lastOrNull() == 1 }
        s7.switchOff()
        s7.blocks[1] = intArrayOf(2)
        s7.switchOn()
        waitFor("value after the reconnect") { values.last() == 2 }
    }

    @Test
    fun `an S7 subscription without polling is refused`() {
        s7.blocks[1] = intArrayOf(1)
        startS7(pollingTime = 0)
        assertFalse(request("Subscribe", "%DB1.DBW0:INT", "client"))
    }

    // Modbus with polling

    @Test
    fun `the polling time and OldNew are used`() {
        modbus.registers[1] = 42
        startModbus(oldNew = false)
        val values = subscribe("holding-register:1:INT")
        waitFor("first value") { values.isNotEmpty() }
        val count = values.size
        Thread.sleep(2000)
        assertTrue(values.size - count in 15..21) { "${values.size - count} values in 2 seconds" }
        assertEquals(setOf(42), values.toSet())
    }

    @Test
    fun `an invalid address is refused`() {
        startModbus()
        assertFalse(request("Subscribe", "nonsense", "client"))
    }

    @Test
    fun `an unreadable register doesn't stop its neighbours`() {
        listOf(1, 3, 10).forEach { modbus.registers[it] = it }
        startModbus(oldNew = false)
        val bad = subscribe("holding-register:2:INT")
        val good = listOf(1, 3, 10).associateWith { subscribe("holding-register:$it:INT") }
        waitFor("values of all good tags") { good.values.all { it.size > 5 } }
        assertTrue(bad.isEmpty())
        good.forEach { (register, values) -> assertEquals(setOf(register), values.toSet()) }
        (1..10).forEach { modbus.registers[it] = it }
        waitFor("value of the register that became readable") { bad.lastOrNull() == 2 }
    }

    @Test
    fun `an unreadable gap costs at most two additional requests`() {
        val registers = (1..16) + (18..80)
        registers.forEach { modbus.registers[it] = it }
        startModbus(oldNew = false)
        val values = registers.associateWith { register ->
            if (register % 20 == 0) Thread.sleep(150) // some polls run in between
            subscribe("holding-register:$register:INT")
        }
        waitFor("values of all tags") { values.values.all { it.size > 3 } }
        Thread.sleep(500)
        val before = modbus.reads.get()
        val polls = rate(values.getValue(1), 2000)
        assertTrue(modbus.reads.get() - before <= polls * 3 + 6) { "${modbus.reads.get() - before} requests in $polls polls" }
        values.forEach { (register, received) -> assertEquals(setOf(register), received.toSet()) }
    }

    @Test
    fun `all readable tags are found among many unreadable ones`() {
        val random = Random(12)
        val registers = (1..300).shuffled(random)
        val good = registers.filter { random.nextInt(8) > 0 }.toSet()
        good.forEach { modbus.registers[it] = it }
        startModbus()
        val values = registers.associateWith { subscribe("holding-register:$it:INT") }
        waitFor("values of the good tags") { good.all { values.getValue(it).isNotEmpty() } }
        registers.filter { it !in good }.forEach { assertTrue(values.getValue(it).isEmpty()) }
        registers.forEach { modbus.registers[it] = it + 1000 }
        waitFor("values of all tags", 15) { registers.all { values.getValue(it).lastOrNull() == it + 1000 } }
    }

    @Test
    fun `divided batches are joined again when everything is readable`() {
        (1..20).filter { it != 7 }.forEach { modbus.registers[it] = it }
        val connection = PlcDriverManager.getDefault().connectionFactory.getConnection("modbus-tcp://127.0.0.1:${modbus.port}")
        val poller = Plc4xPoller(Logger.getLogger("test"), Plc4xProtocol("modbus-tcp:"), 50, 50, false, 100, 500, { _, _ -> }, { })
        (1..20).filter { it % 2 == 0 }.forEach {
            poller.add(Plc4xTag(Topic.parseTopic("plc/test/node/holding-register:$it:INT")))
        }
        fun requestsPerPoll(): Double {
            val before = modbus.reads.get()
            repeat(20) {
                poller.poll(connection)
                Thread.sleep(20)
            }
            return (modbus.reads.get() - before) / 20.0
        }
        requestsPerPoll()
        assertEquals(2.0, requestsPerPoll(), 0.8)
        modbus.registers[7] = 7
        repeat(8) { requestsPerPoll() }
        assertEquals(1.0, requestsPerPoll(), 0.1)
        connection.close()
    }

    @Test
    fun `a unit which comes back is read although another one is dead now`() {
        modbus.registers[1] = 1
        startModbus(oldNew = false)
        val first = subscribe("holding-register:1:INT{unit-id: 1}")
        val second = subscribe("holding-register:1:INT{unit-id: 5}")
        waitFor("first values") { first.isNotEmpty() && second.isNotEmpty() }
        modbus.muteUnits.add(5)
        Thread.sleep(1500)
        modbus.muteUnits.add(1)
        Thread.sleep(1500)
        modbus.muteUnits.remove(5)
        val count = second.size
        waitFor("values of the unit which is back", 12) { second.size > count + 10 }
    }

    @Test
    fun `a temporary error is repaired at once although another unit is dead`() {
        (1..20).forEach { modbus.registers[it] = it }
        modbus.muteUnits.add(5)
        startModbus(oldNew = false)
        val good = (1..20).map { subscribe("holding-register:$it:INT{unit-id: 1}") }
        subscribe("holding-register:1:INT{unit-id: 5}")
        Thread.sleep(3000)
        modbus.busyAnswers.set(1)
        waitFor("busy answer") { modbus.busyAnswers.get() == 0 }
        val count = good.first().size
        waitFor("values after the busy answer", 3) { good.first().size > count + 5 }
    }

    @Test
    fun `many dead units don't stop the live one`() {
        modbus.registers[1] = 1
        modbus.muteUnits.addAll(2..21)
        startModbus(oldNew = false, timeout = 200)
        (2..21).forEach { subscribe("holding-register:1:INT{unit-id: $it}") }
        val live = subscribe("holding-register:1:INT{unit-id: 1}")
        Thread.sleep(12000)
        val connections = modbus.connections.get()
        val count = rate(live, 5000)
        assertTrue(count >= 30) { "$count values in 5 seconds" }
        assertEquals(connections, modbus.connections.get())
    }

    @Test
    fun `a unit with many gaps doesn't stop the others when it dies`() {
        (1..41 step 2).forEach { modbus.registers[it] = it }
        startModbus(oldNew = false, timeout = 200)
        val live = subscribe("holding-register:1:INT{unit-id: 1}")
        val divided = (1..41 step 2).map { subscribe("holding-register:$it:INT{unit-id: 5}") }
        waitFor("values of all tags") { divided.all { it.isNotEmpty() } }
        modbus.muteUnits.add(5)
        Thread.sleep(4000)
        val count = rate(live, 4000)
        assertTrue(count >= 24) { "$count values in 4 seconds" }
        modbus.muteUnits.remove(5)
        val before = divided.map { it.size }
        waitFor("values of the unit which is back") { divided.indices.all { divided[it].size > before[it] } }
    }

    @Test
    fun `one live unit is found among several dead ones`() {
        modbus.registers[1] = 1
        modbus.muteUnits.addAll(listOf(2, 3, 4))
        startModbus(oldNew = false)
        (2..4).forEach { subscribe("holding-register:1:INT{unit-id: $it}") }
        val live = subscribe("holding-register:1:INT{unit-id: 1}")
        waitFor("first values", 12) { live.size > 5 }
        modbus.busyAnswers.set(1)
        waitFor("busy answer") { modbus.busyAnswers.get() == 0 }
        val count = live.size
        waitFor("values after the busy answer", 20) { live.size > count + 5 }
    }

    @Test
    fun `a temporary error doesn't increase the number of requests`() {
        (1..100).forEach { modbus.registers[it] = it }
        startModbus(oldNew = false)
        val values = (1..100).map { subscribe("holding-register:$it:INT") }
        waitFor("values of all tags") { values.all { it.isNotEmpty() } }
        modbus.busyAnswers.set(1)
        waitFor("busy answer") { modbus.busyAnswers.get() == 0 }
        Thread.sleep(300)
        val before = modbus.reads.get()
        Thread.sleep(1000)
        assertTrue(modbus.reads.get() - before in 7..12) { "${modbus.reads.get() - before} requests in a second" }
    }

    @Test
    fun `strings with a length are refused because PLC4X can't read them`() {
        modbus.registers[1] = 1
        startModbus(oldNew = false)
        val values = subscribe("holding-register:1:INT")
        assertFalse(request("Subscribe", "holding-register:10:STRING(20)", "client"))
        waitFor("values of the good tag") { values.size > 5 }
    }

    @Test
    fun `a silent unit takes only a small part of the time`() {
        modbus.registers[1] = 1
        modbus.muteUnits.add(5)
        startModbus(oldNew = false)
        val good = subscribe("holding-register:1:INT{unit-id: 1}")
        repeat(20) { subscribe("holding-register:${it + 1}:INT{unit-id: 5}") }
        waitFor("first timeout") { (modbus.requestsByUnit[5]?.get() ?: 0) > 0 }
        Thread.sleep(1200)
        val count = rate(good, 6000) // 60 polls, but one or two timeouts of a second
        assertTrue(count >= 38) { "$count values in 6 seconds" }
        assertEquals(1, modbus.connections.get())
    }

    @Test
    fun `many tags with slow errors don't hold up the good ones and recover together`() {
        (1..30).forEach { modbus.registers[it] = it }
        modbus.brokenUnit = 5
        startModbus(oldNew = false)
        val good = subscribe("holding-register:1:INT{unit-id: 1}")
        val broken = (1..30).associateWith { subscribe("holding-register:$it:INT{unit-id: 5}") }
        Thread.sleep(1000)
        val count = rate(good, 5000)
        assertTrue(count >= 25) { "$count values in 5 seconds" }
        modbus.brokenUnit = -1
        waitFor("values of the repaired unit") { broken.values.all { it.isNotEmpty() } }
        broken.forEach { (register, values) -> assertEquals(setOf(register), values.toSet()) }
    }

    @Test
    fun `an unanswered register type doesn't stop the others`() {
        modbus.registers[1] = 1
        modbus.muteFunction = 4
        startModbus(oldNew = false)
        val good = subscribe("holding-register:1:INT")
        val silent = subscribe("input-register:1:INT")
        Thread.sleep(2500)
        assertTrue(rate(good, 2000) >= 8)
        assertTrue(silent.isEmpty())
        assertEquals(1, modbus.connections.get())
    }

    @Test
    fun `a device which doesn't answer behind a gateway doesn't stop the others`() {
        modbus.registers[1] = 1
        modbus.muteUnits.add(5)
        startModbus()
        val dead = subscribe("holding-register:1:INT{unit-id: 5}")
        val good = subscribe("holding-register:1:INT{unit-id: 1}")
        waitFor("first value") { good.lastOrNull() == 1 }
        modbus.registers[1] = 2
        waitFor("changed value") { good.last() == 2 }
        assertTrue(dead.isEmpty())
    }

    @Test
    fun `polling continues after a connection loss and ends with the last client`() {
        modbus.registers[1] = 1
        startModbus()
        val values = subscribe("holding-register:1:INT", "first")
        subscribe("holding-register:1:INT", "second")
        waitFor("first value") { values.lastOrNull() == 1 }
        modbus.switchOff()
        modbus.registers[1] = 2
        Thread.sleep(500)
        modbus.switchOn()
        waitFor("value after the reconnect") { values.last() == 2 }
        assertEquals(2, modbus.connections.get())

        assertTrue(request("Unsubscribe", "holding-register:1:INT", "first"))
        modbus.registers[1] = 3
        waitFor("value for the second client") { values.last() == 3 }
        assertTrue(request("Unsubscribe", "holding-register:1:INT", "second"))
        Thread.sleep(200)
        val reads = modbus.reads.get()
        Thread.sleep(500)
        assertEquals(reads, modbus.reads.get())
    }

    @Test
    fun `requests don't pile up while the device doesn't answer`() {
        modbus.registers[1] = 1
        startModbus(pollingTime = 50)
        val values = subscribe("holding-register:1:INT")
        waitFor("first value") { values.lastOrNull() == 1 }
        modbus.mute = true
        Thread.sleep(200)
        val reads = modbus.reads.get()
        Thread.sleep(2000)
        assertTrue(modbus.reads.get() - reads <= 3) { "${modbus.reads.get() - reads} requests while there was no answer" }
        modbus.registers[1] = 2
        modbus.mute = false
        waitFor("value after the device answers again", 3) { values.last() == 2 }
    }

    @Test
    fun `a dead connection which was never closed is replaced`() {
        modbus.registers[1] = 1
        startModbus()
        val values = subscribe("holding-register:1:INT")
        waitFor("first value") { values.lastOrNull() == 1 }
        modbus.muteOpenConnections()
        modbus.registers[1] = 2
        waitFor("value by a new connection") { values.last() == 2 }
        assertEquals(2, modbus.connections.get())
    }

    @Test
    fun `a dead S7 connection which was never closed is replaced`() {
        s7.blocks[1] = intArrayOf(1)
        startS7()
        val values = subscribe("%DB1.DBW0:INT")
        waitFor("first value") { values.lastOrNull() == 1 }
        s7.muteOpenConnections()
        s7.blocks[1] = intArrayOf(2)
        waitFor("value by a new connection", 12) { values.last() == 2 }
    }

    @Test
    fun `a dead S7 connection with many tags is replaced after a few timeouts`() {
        s7.blocks[1] = IntArray(200) { 1 }
        startS7()
        val values = (0 until 200).map { subscribe("%DB1.DBW${it * 2}:INT") }
        waitFor("first values") { values.all { it.lastOrNull() == 1 } }
        s7.muteOpenConnections()
        s7.blocks[1] = IntArray(200) { 2 }
        waitFor("values by a new connection", 20) { values.all { it.last() == 2 } }
    }

    @Test
    fun `starting again while the device is off leads to one connection`() {
        modbus.registers[1] = 1
        startModbus()
        val values = subscribe("holding-register:1:INT")
        waitFor("first value") { values.lastOrNull() == 1 }
        vertx.undeploy(deployment).get()
        modbus.switchOff()
        val restarted = vertx.deployVerticle(driver)
        Thread.sleep(2500)
        modbus.registers[1] = 2
        modbus.switchOn()
        restarted.get()
        waitFor("value after the restart") { values.last() == 2 }
        Thread.sleep(1500)
        assertEquals(2, modbus.connections.get())
    }

    @Test
    fun `a stopped driver doesn't connect again`() {
        startModbus()
        vertx.undeploy(deployment).get()
        val connections = modbus.connections.get()
        Thread.sleep(1500)
        assertEquals(connections, modbus.connections.get())
    }

    // Modbus with subscriptions by PLC4X

    @Test
    fun `PLC4X subscriptions are used without a polling time and restored after a connection loss`() {
        modbus.registers[1] = 1
        modbus.registers[2] = 100
        startModbus(pollingTime = 0)
        val first = subscribe("holding-register:1:INT")
        val second = subscribe("holding-register:2:INT")
        waitFor("first values") { first.lastOrNull() == 1 && second.lastOrNull() == 100 }
        modbus.switchOff()
        modbus.registers[1] = 2
        modbus.registers[2] = 200
        modbus.switchOn()
        waitFor("values after the reconnect") { first.last() == 2 && second.last() == 200 }

        assertTrue(request("Unsubscribe", "holding-register:1:INT", "client"))
        modbus.registers[1] = 3
        modbus.registers[2] = 300
        waitFor("value of the remaining subscription") { second.last() == 300 }
        Thread.sleep(1200)
        assertEquals(listOf(1, 2), first)
    }

    @Test
    fun `the connection state follows the device`() {
        modbus.registers[1] = 1
        startModbus()
        assertEquals(State.Connected, driver.connectionStatus.current.state)
        val values = subscribe("holding-register:1:INT")
        waitFor("value") { values.lastOrNull() == 1 }
        assertEquals(1, driver.metrics.valuesIn.get())
        assertEquals(1, driver.metrics.subscribedTopics!!())
        modbus.switchOff()
        waitFor("connection loss") { driver.connectionStatus.current.let { it.state == State.Disconnected && it.lastError != null } }
        modbus.switchOn()
        waitFor("connection") { driver.connectionStatus.isConnected }
        vertx.undeploy(deployment).get()
        assertEquals(State.Stopped, driver.connectionStatus.current.state)
    }


    @Test
    fun `a further client gets the last value of a tag that doesn't change`() {
        s7.blocks[1] = intArrayOf(7)
        startS7()
        val values = subscribe("%DB1.DBW0:INT", "first")
        waitFor("first value") { values == listOf(7) }
        val topic = Topic.parseTopic("plc/test/node/%DB1.DBW0:INT")
        val last = EventBus(Logger.getAnonymousLogger()).requestSubscribeTopic(vertx, "second", topic, LastValueFilter()).get()
        assertEquals(listOf(Pair(7, "")), last.map { Pair((it.value.value as Number).toInt(), it.value.statusCode) })
        driver.connectionStatus.disconnected("test")
        val uncertain = EventBus(Logger.getAnonymousLogger()).requestSubscribeTopic(vertx, "third", topic, LastValueFilter()).get()
        assertEquals("Uncertain_LastUsableValue", uncertain.single().value.statusCode)
        assertEquals(last.single().value.sourceTime, uncertain.single().value.sourceTime)
    }

    @Test
    fun `an uncertain value is good again after a reconnect also when it has not changed`() {
        s7.blocks[1] = intArrayOf(7)
        startS7()
        val first = subscribe("%DB1.DBW0:INT", "first")
        waitFor("first value") { first == listOf(7) }
        s7.switchOff()
        waitFor("connection loss") { !driver.connectionStatus.isConnected }
        val topic = Topic.parseTopic("plc/test/node/%DB1.DBW0:INT")
        val statuses = CopyOnWriteArrayList<String>()
        val filter = LastValueFilter()
        vertx.eventBus().consumer<DataPoint>(topic.topicName) { if (filter.received(it)) statuses.add(it.body().value.statusCode) }
        val last = EventBus(Logger.getAnonymousLogger()).requestSubscribeTopic(vertx, "second", topic, filter).get()
        assertEquals("Uncertain_LastUsableValue", last.single().value.statusCode)
        s7.switchOn()
        waitFor("restored value") { statuses == listOf("") }
    }
}
