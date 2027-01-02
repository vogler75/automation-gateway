package at.rocworks.gateway.core.config

import at.rocworks.gateway.core.dashboard.ComponentMessages
import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.Component.ComponentGroup
import at.rocworks.gateway.core.service.Component.ComponentType
import at.rocworks.gateway.core.service.ComponentException
import at.rocworks.gateway.core.service.ComponentException.Error
import at.rocworks.gateway.core.service.ComponentHandler
import at.rocworks.gateway.core.service.ComponentLogger
import at.rocworks.gateway.core.service.ConnectionStatus
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.json.JsonObject
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Shows and changes the configuration of a running gateway. The caller must check the login. Secrets are masked in all
 * results, and a masked value in a new configuration keeps the stored one. The futures fail with a [ComponentException].
 * There is one for each gateway, with the [types] of components that the application supports.
 */
class ConfigService(
    private val vertx: Vertx,
    private val handler: ComponentHandler,
    private val file: ConfigFile,
    val types: Set<ComponentType> = Component.DEFAULT_TYPES
) {
    private val logger = Logger.getLogger(javaClass.simpleName)

    /** The one of the file, as it was loaded or saved. With the generated ids, they are no change of a user. */
    @Volatile private var savedConfig = handler.getConfig()

    /** The [number] is higher after each update. The [error] is null if the new configuration is used. */
    data class ServerUpdate(val number: Int, val error: String?)
    private val serverUpdates = ConcurrentHashMap<String, ServerUpdate>()

    /** The result of the last update of a GraphQL server that could not tell it itself, because it was started again. */
    fun getServerUpdate(id: String): ServerUpdate? = serverUpdates[id]

    fun setServerUpdate(id: String, error: String?) {
        val text = error?.let(ComponentHandler.getSecretFilter()::hide)
        serverUpdates.compute(id) { _, last -> ServerUpdate((last?.number ?: 0) + 1, text) }
        if (text == null) return
        // The level of the component can be OFF
        val log = ComponentLogger.getLogger(ComponentType.GraphQLServer.name, id).takeIf { it.isLoggable(Level.SEVERE) } ?: logger
        log.severe("The new configuration of the server [$id] can't be used: $text")
    }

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

    /** The component is not stopped until the future of [beforeStop] has ended. It is only called if the configuration can be used. */
    fun update(type: ComponentType, id: String, config: String, beforeStop: () -> Future<Void> = { Future.succeededFuture() }): Future<Void> = safely {
        val parsed = parse(config)
        handler.updateComponent(type, id, beforeStop) { current -> ConfigSecrets.unmask(parsed, current, isClient = ComponentHandler.groupOf(type) != ComponentGroup.Server) }
    }

    fun delete(type: ComponentType, id: String): Future<Void> = safely { handler.deleteComponent(type, id) }
    fun enable(type: ComponentType, id: String): Future<Void> = safely { handler.deployComponent(type, id) }
    fun disable(type: ComponentType, id: String): Future<Void> = safely { handler.undeployComponent(type, id) }

    /** A change that is still running does not count. */
    fun hasUnsavedChanges(): Boolean = handler.getConfig() != savedConfig

    /** Writes the current configuration to the file that was loaded. The result is a message for the user. */
    fun save(): Future<String> = vertx.executeBlocking {
        synchronized(this) { // the last one must have the newest configuration
            val config = handler.getConfig()
            file.write(config)
            savedConfig = config
        }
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
