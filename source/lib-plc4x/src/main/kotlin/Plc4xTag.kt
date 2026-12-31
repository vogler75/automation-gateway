import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.driver.MonitoredItem

import org.apache.plc4x.java.api.PlcConnection
import org.apache.plc4x.java.api.model.PlcSubscriptionHandle

/**
 * A subscribed topic. It outlives the connection, so that values continue after a reconnect.
 * The mutable state is guarded by the lock of the poller or of the driver, depending on who reads the tag.
 */
class Plc4xTag(val topic: Topic) : MonitoredItem() {
    override val item: Any get() = topic
    val name: String get() = topic.topicName
    val address: String get() = topic.topicNode

    /** The reason while the tag can't be read or subscribed, null if everything is fine. */
    var error: String? = null

    // Polling
    var active = true
    var lastValue: String? = null

    // Subscription by PLC4X
    var subscribedOn: PlcConnection? = null
    var handle: PlcSubscriptionHandle? = null
}
