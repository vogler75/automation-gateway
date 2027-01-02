package at.rocworks.gateway.core.dashboard

import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.Component.ComponentType
import at.rocworks.gateway.core.service.ComponentHandler
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject

/** The drivers whose topics a logger or server has in its configuration, also if there is no such driver. */
object ComponentSources {
    data class Source(val type: ComponentType, val id: String)

    /** Null for drivers, and for servers that offer the topics of all drivers on demand. */
    fun of(record: ComponentHandler.ComponentRecord): List<Source>? = when {
        record.group == Component.ComponentGroup.Logger -> read(record.config, "Logging")
        record.type == ComponentType.OpcUaServer || record.type == ComponentType.BacNetServer -> read(record.config, "Topics")
        else -> null
    }

    private fun read(config: JsonObject, key: String): List<Source> =
        (config.getValue(key) as? JsonArray ?: JsonArray())
            .filterIsInstance<JsonObject>()
            .mapNotNull { it.getString("Topic") }
            .map(Topic::parseTopic)
            .filter { it.dataFormat == Topic.Format.Json } // the others are ignored by the components
            .mapNotNull { topic -> driverOf(topic.systemType)?.let { Source(it, topic.systemName) } }
            .distinct()

    private fun driverOf(type: Topic.SystemType) = when (type) {
        Topic.SystemType.Opc -> ComponentType.OpcUaDriver
        Topic.SystemType.Mqtt -> ComponentType.MqttDriver
        Topic.SystemType.Plc -> ComponentType.Plc4xDriver
        Topic.SystemType.Sys, Topic.SystemType.Unknown -> null
    }
}
