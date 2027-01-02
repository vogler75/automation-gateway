package at.rocworks.gateway.core.dashboard

import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.ComponentHandler
import java.time.Instant

/** The state of any component. The drivers and loggers have the first two and Stopped, the servers the others. */
enum class ComponentState {
    Connected, Disconnected, Running, Failed, Stopped;

    data class Snapshot(val state: ComponentState, val since: Instant, val lastError: String?, val lastErrorTime: Instant?)

    companion object {
        fun of(record: ComponentHandler.ComponentRecord): Snapshot {
            record.getConnection()?.let { return Snapshot(valueOf(it.state.name), it.since, it.lastError, it.lastErrorTime) }
            return synchronized(record) {
                val state = when {
                    record.deploymentId != null -> Running
                    record.isActive && !record.isDeploymentPending -> Failed
                    else -> Stopped
                }
                Snapshot(state, record.deploymentSince, record.startError, record.startErrorTime)
            }
        }

        /** In the order of the configuration: drivers, servers, loggers. Components that were added later are at the end of their group. */
        fun sort(records: List<ComponentHandler.ComponentRecord>) = records.sortedBy {
            when (it.group) {
                Component.ComponentGroup.Driver -> 0
                Component.ComponentGroup.Server -> 1
                else -> 2
            }
        }
    }
}
