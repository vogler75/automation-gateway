package at.rocworks.gateway.core.data

import at.rocworks.gateway.core.data.Topic.SystemType
import at.rocworks.gateway.core.data.Topic.TopicType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TopicTest {
    private fun assertTopic(name: String, type: TopicType, node: String = "", path: String = "", format: Topic.Format = Topic.Format.Json, system: SystemType = SystemType.Opc) {
        val topic = Topic.parseTopic(name)
        assertEquals(listOf(name, system, type, node, path, format), topic.run { listOf(topicName, systemType, topicType, topicNode, topicPath, dataFormat) })
        assertEquals(topic, Topic.decodeFromJson(topic.encodeToJson()))
    }

    @Test
    fun `topics for events`() {
        assertTopic("opc/line1/event/i=2253", TopicType.Event, node = "i=2253")
        assertTopic("OPC/line1/EVENT:Value/ns=2;s=a/b", TopicType.Event, node = "ns=2;s=a/b", format = Topic.Format.Value)
        assertTopic("opc/line1/event:json/Objects/Tank/Alarms", TopicType.Event, path = "Objects/Tank/Alarms")
        assertTopic("opc/line1/event/Objects", TopicType.Event, node = "Objects")
        assertEquals("Opc/line1/Event/i=2253", Topic.parseTopic("opc/line1/event:value/i=2253").getFQN())
    }

    @Test
    fun `other topics keep their meaning`() {
        assertTopic("opc/line1/node/ns=2;s=x/event/y", TopicType.Node, node = "ns=2;s=x/event/y")
        assertTopic("opc/line1/path/Objects/event/y", TopicType.Path, path = "Objects/event/y")
        assertTopic("opc/event/node/i=1", TopicType.Node, node = "i=1")
        listOf("opc/line1/event", "opc/line1/event/", "opc/line1/events/i=1", "plant/opc/line1/event/i=1", "plc/line1/event/i=1", "event/i=1").forEach {
            assertTopic(it, TopicType.Unknown, path = it, system = SystemType.Unknown)
        }
    }
}
