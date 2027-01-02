package at.rocworks.gateway.core.dashboard

import at.rocworks.gateway.core.service.Component.ComponentType
import at.rocworks.gateway.core.service.ComponentHandler
import at.rocworks.gateway.core.service.ComponentLogger
import at.rocworks.gateway.core.service.SecretFilter
import java.time.Instant
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.SimpleFormatter

/** The log messages that the components keep in memory. */
object ComponentMessages {
    private val LEVELS = listOf(Level.SEVERE, Level.WARNING, Level.INFO, Level.FINE)
    const val MAX = 1000

    data class Message(val time: Instant, val level: String, val type: String, val id: String, val message: String)

    /** The newest messages of all given components, the newest first. */
    fun get(records: List<ComponentHandler.ComponentRecord>, level: String?, last: Int, secrets: SecretFilter): List<Message> {
        val minimum = level?.let { name ->
            LEVELS.find { it.name == name } ?: throw IllegalArgumentException("Unknown level [$name], use one of ${LEVELS.joinToString { it.name }}")
        } ?: Level.ALL
        return records
            .flatMap { record -> getLog(record).filter { it.level.intValue() >= minimum.intValue() }.map { record to it } }
            .sortedWith(compareByDescending<Pair<ComponentHandler.ComponentRecord, LogRecord>> { it.second.instant }.thenByDescending { it.second.sequenceNumber })
            .take(last.coerceIn(1, MAX))
            .map { (record, log) -> Message(log.instant, log.level.name, record.type.name, record.id, secrets.hide(textOf(log))) }
    }

    // A component can use several classes that log on their own, for example InfluxDBLoggerV1 or OpcUaServerInstance
    private fun getLog(record: ComponentHandler.ComponentRecord): List<LogRecord> =
        ComponentLogger.getMessages(record.id) { className ->
            className.startsWith(record.type.name) || record.type == ComponentType.OpcUaServer && className == "OpcUaGatewayNodes"
        }

    private fun textOf(log: LogRecord): String {
        val text = SimpleFormatter().formatMessage(log) ?: ""
        return log.thrown?.let { "$text\n$it" } ?: text
    }
}
