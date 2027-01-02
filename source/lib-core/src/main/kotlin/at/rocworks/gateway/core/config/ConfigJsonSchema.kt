package at.rocworks.gateway.core.config

import at.rocworks.gateway.core.service.Component.ComponentType
import at.rocworks.gateway.core.service.ComponentHandler
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject

/** doc/yaml-json-schema.json, the description of the configuration file. The build adds it to the resources. */
object ConfigJsonSchema {
    private const val RESOURCE = "/at/rocworks/gateway/yaml-json-schema.json"
    private const val REFERENCE = "#/definitions/"

    /** Null if the build had only the folder source, for example in gradle-docker.sh. */
    val schema: JsonObject? by lazy {
        javaClass.getResourceAsStream(RESOURCE)?.use { JsonObject(it.readBytes().decodeToString()) }
    }

    /** The whole schema, and which of its definitions belongs to each of the given types. */
    fun describe(types: Set<ComponentType>): JsonObject? = schema?.let { schema ->
        val sections = schema.getJsonObject("definitions").getJsonObject(schema.getString("\$ref").removePrefix(REFERENCE)).getJsonObject("properties")
        JsonObject().put("types", JsonArray(types.sorted().map { type ->
            val group = ComponentHandler.groupOf(type)
            val key = type.name.removeSuffix(group.name)
            val definition = sections.getJsonObject("${group}s").getJsonObject("properties").getJsonObject(key)?.getJsonObject("items")?.getString("\$ref")
            JsonObject().put("type", type.name).put("group", group.name).put("key", key).put("definition", definition?.removePrefix(REFERENCE))
        })).put("schema", schema)
    }
}
