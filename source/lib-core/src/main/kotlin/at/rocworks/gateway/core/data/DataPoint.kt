package at.rocworks.gateway.core.data

import io.vertx.core.json.JsonObject
import java.io.Serializable

data class DataPoint (
    val topic: Topic,
    val value: TopicValue
) : Serializable {
    fun encodeToJson(): JsonObject = JsonObject()
        .put("topic", topic.encodeToJson())
        .put("value", value.encodeToJson())

    companion object {
        // The value of the released versions, disk queues of the loggers can contain serialized objects
        private const val serialVersionUID = 1613532363032646109L

        fun fromJsonObject(json: JsonObject): DataPoint = DataPoint(
            Topic.decodeFromJson(json.getJsonObject("topic")),
            TopicValue.decodeFromJson(json.getJsonObject("value"))
        )
    }
}
