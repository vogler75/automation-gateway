package at.rocworks.gateway.core.dashboard

import at.rocworks.gateway.core.service.Component.ComponentType
import at.rocworks.gateway.core.service.ComponentHandler.ComponentRecord
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ComponentEndpointTest {
    private fun endpoint(type: ComponentType, config: String) = ComponentEndpoint.of(type, JsonObject(config))
    private fun jdbc(url: String) = ComponentEndpoint.of(ComponentType.JdbcLogger, JsonObject().put("Url", url))

    @Test
    fun `every type has an endpoint`() {
        assertEquals("opc.tcp://host:4840", endpoint(ComponentType.OpcUaDriver, """{"EndpointUrl": "opc.tcp://host:4840"}"""))
        assertEquals("mqtt://localhost:1883", endpoint(ComponentType.MqttDriver, "{}"))
        assertEquals("mqtts://b:8883", endpoint(ComponentType.MqttDriver, """{"Host": "b", "Port": 8883, "Ssl": true, "Password": "x"}"""))
        assertEquals("mqtt://b:1", endpoint(ComponentType.MqttLogger, """{"Mqtt": {"Host": "b", "Port": 1}}"""))
        assertEquals("mqtt://[::1]:1883", endpoint(ComponentType.MqttLogger, """{"Host": "::1"}"""))
        assertEquals("s7://10.0.0.1", endpoint(ComponentType.Plc4xDriver, """{"Url": "s7://10.0.0.1?remote-slot=1"}"""))
        assertEquals("http://db:8086", endpoint(ComponentType.InfluxDBLogger, """{"Url": "http://db:8086"}"""))
        assertEquals("a:9092,b:9092", endpoint(ComponentType.KafkaLogger, """{"Servers": "a:9092,b:9092", "Configs": {"sasl.password": "x"}}"""))
        assertEquals("localhost:6667", endpoint(ComponentType.IoTDBLogger, "{}"))
        assertEquals("bolt://localhost:7687", endpoint(ComponentType.Neo4jLogger, "{}"))
        assertEquals("https://os:9200", endpoint(ComponentType.OpenSearchLogger, """{"Host": "https://os"}"""))
        assertEquals("https://x.imply.io", endpoint(ComponentType.ImplyLogger, """{"Host": "x.imply.io"}"""))
        assertEquals("0.0.0.0:4000", endpoint(ComponentType.GraphQLServer, "{}"))
        assertEquals("127.0.0.1:1884", endpoint(ComponentType.MqttServer, """{"Host": "127.0.0.1", "Port": 1884}"""))
        assertEquals("opc.tcp://0.0.0.0:4841/server", endpoint(ComponentType.OpcUaServer, """{"Port": 4841}"""))
        assertEquals("opc.tcp://a:4840/x, opc.tcp://b:4840/x", endpoint(ComponentType.OpcUaServer, """{"BindAddresses": ["a", "b"], "Path": "x"}"""))
        assertEquals("0.0.0.0:47808", endpoint(ComponentType.BacNetServer, "{}"))
        assertNull(endpoint(ComponentType.OpcUaDriver, "{}"))
        assertNull(endpoint(ComponentType.MqttDriver, """{"Ssl": "maybe"}"""))
    }

    @Test
    fun `there are no user names, passwords and parameters`() {
        mapOf(
            "jdbc:postgresql://h:5432/db?user=scott&password=tiger" to "jdbc:postgresql://h:5432/db",
            "jdbc:postgresql://scott:tiger@h:5432/db" to "jdbc:postgresql://h:5432/db",
            "jdbc:postgresql://scott:ti@ger@h:5432/db?ssl=true" to "jdbc:postgresql://h:5432/db",
            "jdbc:postgresql://scott:ti/ger@h/db" to "jdbc:postgresql://h/db",
            "jdbc:sqlserver://h:1;user=scott;password={tiger;x}" to "jdbc:sqlserver://h:1",
            "jdbc:oracle:thin:scott/tiger@//h:1521/x" to "jdbc:oracle:thin://h:1521/x",
            "jdbc:oracle:thin:@h:1521:x" to "jdbc:oracle:thin:h:1521:x",
            "jdbc:h2:mem:x;PASSWORD=tiger" to "jdbc:h2:mem:x",
            // Not clear where the address is
            "jdbc:mysql://scott:ti?ger@h/db" to null,
            "jdbc:mysql://scott:t@i?ger@h/db" to null,
            "jdbc:mysql://h/db?user=scott@tiger" to null,
            "jdbc:db2://h:50000/db:user=scott;password=tiger;" to null,
            "jdbc:mysql://(host=h,user=scott,password=tiger)/db" to null,
            "scott:tiger@h:1" to "h:1"
        ).forEach { (url, expected) -> assertEquals(expected, jdbc(url), url) }
    }

    private fun sources(type: ComponentType, config: String) = ComponentSources.of(ComponentRecord("a", type, JsonObject(config), null))
        ?.map { "${it.type}/${it.id}" }

    @Test
    fun `the sources come from the topics`() {
        val topics = listOf(
            "opc/a/node/ns=2;s=x", "Opc/a/path/Objects/#", "opc/b/event/i=2253", "mqtt/c/path/x/#", "mqtt/c/path:json/y", "plc/d/node/x",
            "opc/e/node:value/x", "\$SYS/x", "wrong", "mqtt/A/path/x"
        ).map { JsonObject().put("Topic", it) }
        val list = JsonArray(topics).add(JsonObject()).add("x").encode()
        val expected = listOf("OpcUaDriver/a", "OpcUaDriver/b", "MqttDriver/c", "Plc4xDriver/d", "MqttDriver/A")
        ComponentType.entries.filter { it.name.endsWith("Logger") }.forEach { assertEquals(expected, sources(it, """{"Logging": $list}"""), it.name) }
        assertEquals(expected, sources(ComponentType.OpcUaServer, """{"Topics": $list}"""))
        assertEquals(expected, sources(ComponentType.BacNetServer, """{"Topics": $list}"""))
        assertEquals(emptyList<String>(), sources(ComponentType.MqttLogger, "{}"))
        assertEquals(emptyList<String>(), sources(ComponentType.OpcUaServer, """{"Topics": "x"}"""))
        listOf(ComponentType.MqttServer, ComponentType.GraphQLServer, ComponentType.OpcUaDriver, ComponentType.MqttDriver).forEach {
            assertNull(sources(it, """{"Topics": $list, "Logging": $list}"""))
        }
    }
}
