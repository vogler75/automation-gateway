package at.rocworks.gateway.core.config

import at.rocworks.gateway.core.dashboard.ComponentMessages
import at.rocworks.gateway.core.service.Component.ComponentGroup
import at.rocworks.gateway.core.service.Component.ComponentType
import at.rocworks.gateway.core.service.ComponentException
import at.rocworks.gateway.core.service.ComponentException.Error
import at.rocworks.gateway.core.service.ComponentHandler
import at.rocworks.gateway.core.service.ConnectionStatus
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.json.JsonObject
import java.util.logging.Logger

/**
 * Shows and changes the configuration of a running gateway. The caller must check the login. Secrets are masked in all
 * results, and a masked value in a new configuration keeps the stored one. The futures fail with a [ComponentException].
 */
class ConfigService(private val vertx: Vertx, private val handler: ComponentHandler, private val file: ConfigFile) {
    private val logger = Logger.getLogger(javaClass.simpleName)

    data class ComponentInfo(
        val id: String,
        val group: ComponentGroup,
        val type: ComponentType,
        val isEnabled: Boolean,
        val config: JsonObject,
        val connection: ConnectionStatus.Snapshot? // null for servers
    )

    fun getComponents(): List<ComponentInfo> {
        val secrets = ComponentHandler.getSecretFilter()
        return handler.getComponents().map {
            val connection = it.getConnection()?.let { status -> status.copy(lastError = status.lastError?.let(secrets::hide)) }
            ComponentInfo(it.id, it.group, it.type, it.isEnabled(), ConfigSecrets.mask(it.config), connection)
        }
    }

    /** The oldest first. All of them if last is 0. */
    fun getMessages(type: ComponentType, id: String, last: Int): Future<List<ComponentMessages.LogMessage>> =
        vertx.executeBlocking({ handler.getMessages(type, id, last) }, false).map { it!! } // there can be many

    /** The result is the id. */
    fun create(type: ComponentType, config: String): Future<String> = safely {
        handler.createComponent(type, ConfigSecrets.unmask(parse(config), null))
    }

    fun update(type: ComponentType, id: String, config: String): Future<Void> = safely {
        val parsed = parse(config)
        handler.updateComponent(type, id) { current -> ConfigSecrets.unmask(parsed, current, isClient = ComponentHandler.groupOf(type) != ComponentGroup.Server) }
    }

    fun delete(type: ComponentType, id: String): Future<Void> = safely { handler.deleteComponent(type, id) }
    fun enable(type: ComponentType, id: String): Future<Void> = safely { handler.deployComponent(type, id) }
    fun disable(type: ComponentType, id: String): Future<Void> = safely { handler.undeployComponent(type, id) }

    /** Writes the current configuration to the file that was loaded. The result is a message for the user. */
    fun save(): Future<String> = vertx.executeBlocking {
        file.write(handler.getConfig())
        logger.info("Configuration written to ${file.path}")
        "Written to ${file.path}, the previous file is ${file.backup}." + if (file.isJson) "" else " Comments are only in the previous file."
    }.recover { error ->
        logger.severe("The configuration can't be written to ${file.path}: $error")
        Future.failedFuture(ComponentException(Error.SaveFailed, "The configuration can't be written to ${file.path}: ${ConnectionStatus.textOf(error)}"))
    }.map { it!! }

    private fun parse(config: String) = try {
        JsonObject(config)
    } catch (e: Exception) { // its text can contain a part of the configuration
        throw ComponentException(Error.InvalidConfig, "The configuration is no valid JSON object")
    }

    private fun <T> safely(operation: () -> Future<T>): Future<T> = try {
        operation()
    } catch (e: Exception) {
        Future.failedFuture(e)
    }.recover { error ->
        if (error is ComponentException) return@recover Future.failedFuture(error)
        logger.severe("Unexpected error: ${ComponentHandler.getSecretFilter().remove("$error")}")
        Future.failedFuture(ComponentException(Error.Internal, "Unexpected error, see the log of the gateway"))
    }
}
