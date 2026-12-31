package at.rocworks.gateway.logger.neo4j

import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.neo4j.driver.Values
import java.math.BigInteger
import java.util.Date
import java.util.UUID

class Neo4jLoggerTest {
    private val logger = Neo4jLogger(JsonObject().put("Id", "test"))

    /** The value as it is sent to the database */
    private fun sent(value: Any?): Any? = Values.value(logger.propertyOf(value)).asObject()

    @Test
    fun writesNestedValuesAsText() {
        assertEquals("""{"a":1,"b":{"c":[true]}}""", sent(JsonObject("""{"a":1,"b":{"c":[true]}}""")))
        assertEquals("""[{"a":1}]""", sent(JsonArray("""[{"a":1}]""")))
        assertEquals("""[1,"x",null]""", sent(JsonArray("""[1,"x",null]""")))
        assertEquals("""{"a":1}""", sent(linkedMapOf("a" to 1)))
        assertEquals("[[1],[2]]", sent(arrayOf(arrayOf(1), arrayOf(2))))
    }

    @Test
    fun keepsSimpleValues() {
        assertEquals(1.5, sent(1.5))
        assertEquals(7L, sent(7))
        assertEquals(true, sent(true))
        assertEquals("text", sent("text"))
        assertEquals("raw", sent(Buffer.buffer("raw")))
        assertEquals(listOf(1L, 2L), sent(JsonArray("[1,2]")))
        assertEquals(listOf("a", "b"), sent(arrayOf("a", "b")))
    }

    @Test
    fun writesTypesUnknownToTheDriverAsText() {
        val uuid = UUID(1, 2)
        assertEquals(uuid.toString(), sent(uuid))
        assertEquals("18446744073709551615", sent(BigInteger("18446744073709551615")))
        assertEquals(Date(0).toString(), sent(Date(0)))
    }
}
