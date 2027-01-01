package at.rocworks.gateway.core.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ComponentLoggerTest {
    @Test
    fun `long messages are shortened and keep their reason`() {
        val id = "log" + System.nanoTime()
        val logger = ComponentLogger.getLogger("Test", id)
        val short = "a".repeat(4000)
        logger.warning(short)
        logger.warning("Read of [" + "x".repeat(1_000_000) + "] failed: Invalid node id")
        logger.warning(null as String?)
        val messages = ComponentLogger.getMessages("Test", id, 0).map { it.message }
        assertEquals(short, messages[0])
        assertTrue(messages[1].length < 4100)
        assertTrue(messages[1].startsWith("Read of [xxx")) { messages[1] }
        assertTrue(messages[1].endsWith("xxx] failed: Invalid node id")) { messages[1] }
        assertEquals(3, messages.size)
    }
}
