package at.rocworks.gateway.core.config

import at.rocworks.gateway.core.service.Component.ComponentType
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.io.File

/** The description of the configuration file, from which the dashboard makes its forms. */
class ConfigJsonSchemaTest {
    private val schema = ConfigJsonSchema.schema!!
    private val definitions = schema.getJsonObject("definitions")
    private val types = ComponentType.entries.toSet() - ComponentType.None - ComponentType.QuestDBLogger // no application has it

    private fun resolve(schema: JsonObject): JsonObject = when {
        schema.containsKey("\$ref") -> definitions.getJsonObject(schema.getString("\$ref").removePrefix("#/definitions/"))!!
        schema.containsKey("anyOf") -> schema.getJsonArray("anyOf").getJsonObject(0)
        else -> schema
    }

    @Test
    fun `it is the one of the documentation`() {
        assertEquals(JsonObject(File("../../doc/yaml-json-schema.json").readText()), schema)
    }

    @Test
    fun `every type has a description`() {
        val result = ConfigJsonSchema.describe(types)!!
        assertEquals(types.map { it.name }, result.getJsonArray("types").map { (it as JsonObject).getString("type") })
        assertEquals(schema, result.getJsonObject("schema"))
        assertEquals("""{"type":"OpcUaDriver","group":"Driver","key":"OpcUa","definition":"OpcUaClient"}""", ConfigJsonSchema.describe(setOf(ComponentType.OpcUaDriver))!!.getJsonArray("types").getJsonObject(0).encode())
        result.getJsonArray("types").map { it as JsonObject }.forEach { type ->
            val properties = definitions.getJsonObject(type.getString("definition")).getJsonObject("properties")
            assertTrue(properties.fieldNames().containsAll(listOf("Id", "Enabled", "LogLevel"))) { type.encode() }
        }
    }

    @Test
    fun `a form can be made of every value`() {
        fun check(path: String, value: JsonObject) {
            val resolved = resolve(value)
            when (resolved.getString("type")) {
                "object" -> resolved.getJsonObject("properties").forEach { check("$path.${it.key}", it.value as JsonObject) }
                "array" -> check("$path[]", resolved.getJsonObject("items"))
                else -> assertTrue(resolved.getString("type") in setOf("string", "integer", "number", "boolean")) { path }
            }
            val isSecret = Regex("Password|Token|ApiKey|JWTSecret").matches(path.substringAfterLast('.'))
            assertEquals(isSecret, resolved.getString("format") == "password", path)
        }
        definitions.fieldNames().forEach { check(it, definitions.getJsonObject(it)) }
    }

    @Test
    fun `the Id of a driver must fit into a topic`() {
        listOf("MqttClient", "OpcUaClient", "Plc4xClient").forEach {
            val pattern = Regex(definitions.getJsonObject(it).getJsonObject("properties").getJsonObject("Id").getString("pattern"))
            assertEquals(listOf("plc1", "Plant_2"), listOf("plc1", "Plant_2", "a/b", "a b", "a ", "a-b", "1a", "").filter(pattern::matches), it)
        }
    }

    @Test
    fun `it knows all keys of the examples`() {
        fun check(path: String, value: Any?, schema: JsonObject) {
            val resolved = resolve(schema)
            resolved.getString("pattern")?.let { assertTrue(Regex(it).matches("$value")) { "$path $value" } }
            if (value is JsonObject) value.forEach { (key, child) ->
                val property = resolved.getJsonObject("properties")?.getJsonObject(key)
                if (property != null) check("$path.$key", child, property)
                else assertEquals(true, resolved.getValue("additionalProperties")) { "$path.$key" }
            }
            if (value is JsonArray) value.forEach { check("$path[]", it, resolved.getJsonObject("items")) }
        }
        val files = listOf("../app", "../app-plc4x").flatMap { app -> File(app).walk().onEnter { it.name != "build" && it.name != "src" }.filter { it.name.matches(Regex("config.*\\.yaml")) } }
        assertTrue(files.size > 20) { "$files" }
        files.forEach { file ->
            val config = Yaml().load<Map<String, Any?>>(file.readText())
            check(file.name, ConfigFile.plain(JsonObject(config)), schema)
        }
    }
}
