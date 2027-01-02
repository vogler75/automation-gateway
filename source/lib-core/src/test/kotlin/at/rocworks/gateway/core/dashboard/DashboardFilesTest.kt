package at.rocworks.gateway.core.dashboard

import at.rocworks.gateway.core.service.GatewayVersion
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class DashboardFilesTest {
    @Test
    fun `every file is in the list and every file of the list exists`() {
        val directory = File(DashboardFiles::class.java.getResource("/${DashboardFiles.RESOURCES}")!!.toURI())
        val existing = directory.walk().filter { it.isFile }.map { it.relativeTo(directory).invariantSeparatorsPath }.toSet()
        assertEquals(existing, DashboardFiles.names.toSet())
        assertEquals(DashboardFiles.names.size, DashboardFiles.names.toSet().size)
        DashboardFiles.names.forEach { assertNotNull(DashboardFiles.get(it), it) }
        assertNull(DashboardFiles.get("../version.properties"))
    }

    @Test
    fun `the version comes from the build`() {
        assertEquals(File("../../docker/version.txt").readText().trim(), GatewayVersion.version)
        assertTrue(GatewayVersion.version!!.first().isDigit())
    }
}
