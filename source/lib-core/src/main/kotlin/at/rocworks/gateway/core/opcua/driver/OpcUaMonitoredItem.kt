package at.rocworks.gateway.core.opcua.driver

import at.rocworks.gateway.core.driver.MonitoredItem
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaMonitoredItem as MiloMonitoredItem

class OpcUaMonitoredItem(override val item: MiloMonitoredItem) : MonitoredItem() {
}