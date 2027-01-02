package at.rocworks.gateway.core.dashboard

import at.rocworks.gateway.core.service.Component.ComponentType
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject

/** Where a component connects to or listens, read from its configuration. Without user names, passwords and parameters. */
object ComponentEndpoint {
    private val ORACLE = Regex("""jdbc:oracle:\w+:""")

    fun of(type: ComponentType, config: JsonObject): String? = try {
        addressOf(type, config)?.let(::withoutSecrets)
    } catch (e: ClassCastException) {
        null // a wrong configuration
    }

    // The defaults are the ones of the components
    private fun addressOf(type: ComponentType, config: JsonObject): String? = when (type) {
        ComponentType.GraphQLServer -> hostAndPort(config, "0.0.0.0", 4000)
        ComponentType.MqttServer -> hostAndPort(config, "0.0.0.0", 1883)
        ComponentType.BacNetServer -> hostAndPort(config, "0.0.0.0", 47808, hostKey = "BindAddress")
        ComponentType.OpcUaServer -> (config.getValue("BindAddresses") as? JsonArray ?: JsonArray().add("0.0.0.0"))
            .joinToString(", ") { "opc.tcp://${hostAndPort(it.toString(), text(config, "Port", "4840"))}/${text(config, "Path", "server")}" }
        ComponentType.OpcUaDriver -> text(config, "EndpointUrl")
        ComponentType.Plc4xDriver, ComponentType.InfluxDBLogger -> text(config, "Url")
        ComponentType.MqttDriver -> mqtt(config)
        ComponentType.MqttLogger -> mqtt(config.getJsonObject("Mqtt", config))
        ComponentType.JdbcLogger, ComponentType.QuestDBLogger -> text(config, "Url", "jdbc:postgresql://localhost:5432/postgres")
        ComponentType.KafkaLogger -> text(config, "Servers", "localhost:9092")
        ComponentType.IoTDBLogger -> hostAndPort(config, "localhost", 6667)
        ComponentType.Neo4jLogger -> text(config, "Url", "bolt://localhost:7687")
        ComponentType.OpenSearchLogger -> hostAndPort(config, "http://localhost", 9200)
        ComponentType.ImplyLogger -> text(config, "Host")?.let { "https://$it" }
        ComponentType.None -> null
    }

    /** What a server listens on. The transport of BACnet is UDP, the others use TCP. */
    class Listener(val port: Int, private val hosts: List<String>, private val isUdp: Boolean) {
        fun overlaps(other: Listener) = port != 0 && port == other.port && isUdp == other.isUdp &&
            (hosts.any(::isAny) || other.hosts.any(::isAny) || hosts.any { host -> other.hosts.any { it.equals(host, ignoreCase = true) } })

        private fun isAny(host: String) = host == "0.0.0.0" || host == "::"
    }

    /** Null for components that are no servers, or if the configuration is wrong. */
    fun listenerOf(type: ComponentType, config: JsonObject): Listener? = try {
        when (type) {
            ComponentType.GraphQLServer -> Listener(config.getInteger("Port", 4000), listOf(text(config, "Host", "0.0.0.0")), false)
            ComponentType.MqttServer -> Listener(config.getInteger("Port", 1883), listOf(text(config, "Host", "0.0.0.0")), false)
            ComponentType.OpcUaServer -> Listener(config.getInteger("Port", 4840), (config.getJsonArray("BindAddresses") ?: JsonArray().add("0.0.0.0")).map { it.toString() }, false)
            ComponentType.BacNetServer -> Listener(config.getInteger("Port", 47808), listOf(text(config, "BindAddress", "0.0.0.0")), true)
            else -> null
        }
    } catch (e: ClassCastException) {
        null
    }

    private fun text(config: JsonObject, key: String): String? = config.getValue(key)?.toString()?.trim()?.ifEmpty { null }
    private fun text(config: JsonObject, key: String, default: String) = text(config, key) ?: default

    private fun mqtt(config: JsonObject) =
        (if (config.getBoolean("Ssl", false)) "mqtts://" else "mqtt://") + hostAndPort(config, "localhost", 1883)

    private fun hostAndPort(config: JsonObject, host: String, port: Int, hostKey: String = "Host") =
        hostAndPort(text(config, hostKey, host), text(config, "Port", "$port"))

    private fun hostAndPort(host: String, port: String): String {
        val isIpV6 = "://" !in host && host.count { it == ':' } > 1 && !host.startsWith("[")
        return if (isIpV6) "[$host]:$port" else "$host:$port"
    }

    private fun withoutSecrets(address: String): String? {
        val end = address.indexOfFirst { it in "?;#" }.let { if (it < 0) address.length else it }
        // Such an @ can belong to a parameter or follow a password with one of these characters
        if ('@' in address.substring(end)) return null
        val visible = address.substring(0, end)
        val userEnd = visible.lastIndexOf('@')
        if (userEnd < 0) return visible.takeIf { '=' !in it } // some JDBC URLs have parameters in other places
        val scheme = ORACLE.matchAt(visible, 0)?.value
            ?: visible.substring(0, userEnd).let { if ("://" in it) it.substringBefore("://") + "://" else "" }
        return (scheme + visible.substring(userEnd + 1)).takeIf { '=' !in it }
    }
}
