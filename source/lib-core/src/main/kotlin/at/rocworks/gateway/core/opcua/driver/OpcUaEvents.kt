package at.rocworks.gateway.core.opcua.driver

import at.rocworks.gateway.core.data.TopicStatus
import at.rocworks.gateway.core.data.TopicValue
import io.vertx.core.json.JsonObject
import org.eclipse.milo.opcua.stack.core.AttributeId
import org.eclipse.milo.opcua.stack.core.NodeIds
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilter
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilter
import org.eclipse.milo.opcua.stack.core.types.structured.SimpleAttributeOperand
import java.time.Instant

/** The fields of events that the driver asks the server for, and the JSON object that they become. */
object OpcUaEvents {
    class Event(val type: NodeId?, val value: TopicValue)

    /** A field with a [part] is an object in JSON. Without a [path] it is the node id of the condition. */
    private class Field(val name: String, type: NodeId, val part: String? = null, path: List<String> = listOf(name)) {
        val operand = SimpleAttributeOperand(
            type,
            path.map { QualifiedName(0, it) }.toTypedArray(),
            (if (path.isEmpty()) AttributeId.NodeId else AttributeId.Value).uid(),
            null
        )
    }

    private fun stateOf(name: String, type: NodeId) =
        listOf(Field(name, type, "Id", listOf(name, "Id")), Field(name, type, "Text"))

    private const val EVENT_TYPE = "EventType"
    private const val TIME = "Time"
    private const val RECEIVE_TIME = "ReceiveTime"
    private const val QUALITY = "Quality"

    private val baseFields = listOf("EventId", EVENT_TYPE, "SourceNode", "SourceName", TIME, RECEIVE_TIME, "Message", "Severity")
        .map { Field(it, NodeIds.BaseEventType) }

    private val allFields = baseFields +
        Field("ConditionId", NodeIds.ConditionType, path = emptyList()) +
        listOf("ConditionName", "BranchId", "Retain").map { Field(it, NodeIds.ConditionType) } +
        stateOf("EnabledState", NodeIds.ConditionType) +
        stateOf("ActiveState", NodeIds.AlarmConditionType) +
        stateOf("AckedState", NodeIds.AcknowledgeableConditionType) +
        stateOf("ConfirmedState", NodeIds.AcknowledgeableConditionType) +
        listOf("Comment", QUALITY).map { Field(it, NodeIds.ConditionType) }

    /** [withConditions] is false for servers that don't know the types of conditions. */
    fun createFilter(withConditions: Boolean) =
        EventFilter((if (withConditions) allFields else baseFields).map { it.operand }.toTypedArray(), ContentFilter(emptyArray()))

    /** The [fields] have the order of the filter. The ones without a value are left out. */
    fun read(fields: Array<Variant>): Event {
        val values = allFields.zip(fields.map { it.value }).filterNot { (field, value) -> isMissing(field, value) }
        val json = JsonObject()
        values.forEach { (field, value) ->
            val element = if (value is StatusCode) OpcUaVariableTypes.statusText(value) else OpcUaValueReader.toElement(value) { it.toString() }
            when {
                element == null -> return@forEach
                field.part == null -> json.put(field.name, element)
                else -> json.put(field.name, (json.getJsonObject(field.name) ?: JsonObject()).put(field.part, element))
            }
        }

        fun find(name: String) = values.find { it.first.name == name }?.second
        val receiveTime = (find(RECEIVE_TIME) as? DateTime)?.javaInstant ?: Instant.now()
        val time = (find(TIME) as? DateTime)?.javaInstant ?: receiveTime
        return Event(find(EVENT_TYPE) as? NodeId, TopicValue(json, TopicStatus.GOOD, sourceTime = time, serverTime = receiveTime))
    }

    /** A server can also send the reason why it has no value. */
    private fun isMissing(field: Field, value: Any?) = when (value) {
        null -> true
        is StatusCode -> field.name != QUALITY
        is NodeId -> value.isNull
        is DateTime -> value.isNull
        else -> false
    }
}
