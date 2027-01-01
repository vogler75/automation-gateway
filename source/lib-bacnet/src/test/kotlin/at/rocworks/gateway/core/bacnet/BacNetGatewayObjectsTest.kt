package at.rocworks.gateway.core.bacnet

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.data.TopicValue
import com.serotonin.bacnet4j.LocalDevice
import com.serotonin.bacnet4j.npdu.ip.IpNetworkBuilder
import com.serotonin.bacnet4j.transport.DefaultTransport
import com.serotonin.bacnet4j.type.enumerated.ObjectType
import com.serotonin.bacnet4j.type.enumerated.PropertyIdentifier
import com.serotonin.bacnet4j.type.primitive.Real
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

class BacNetGatewayObjectsTest {
    private val warnings = CopyOnWriteArrayList<String>()
    private val logger = Logger.getAnonymousLogger().also {
        it.useParentHandlers = false
        it.addHandler(object : Handler() {
            override fun publish(record: LogRecord) { if (record.level.intValue() >= 900) warnings.add(record.message) }
            override fun flush() {}
            override fun close() {}
        })
    }
    private val topic = Topic.parseTopic("opc/demo/node/i=1")
    private val device = LocalDevice(1, DefaultTransport(IpNetworkBuilder().withLocalBindAddress("127.0.0.1").withBroadcast("127.0.0.255", 24).build()))
    private val objects = BacNetGatewayObjects(device, BacNetServer(JsonObject().put("Id", "test")), logger)

    private fun set(value: Any) = objects.setDataPoint(DataPoint(topic, TopicValue(value)))
    private fun gatewayObject() = device.localObjects.single { it.id.objectType != ObjectType.device }

    @Test
    fun `an array for a numeric object is logged once`() {
        objects.preRegisterTopics(listOf(topic to 5))
        set(JsonArray("[1,2]"))
        set(JsonArray("[3,4]"))
        assertEquals(Real(0f), gatewayObject().readProperty(PropertyIdentifier.presentValue))
        assertEquals(1, warnings.size) { "$warnings" }
    }

    @Test
    fun `a structure for a numeric object is logged once`() {
        objects.preRegisterTopics(listOf(topic to 5))
        repeat(2) { set(JsonObject().put("X", it)) }
        assertEquals(Real(0f), gatewayObject().readProperty(PropertyIdentifier.presentValue))
        assertEquals(1, warnings.size) { "$warnings" }
        assertTrue(warnings.single().contains("a structure")) { "$warnings" }
    }
}
