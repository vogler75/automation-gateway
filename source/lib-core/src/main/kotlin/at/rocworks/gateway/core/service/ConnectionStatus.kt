package at.rocworks.gateway.core.service

import io.vertx.core.json.JsonObject
import java.time.Instant
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException

/** The connection state of a driver or logger. Thread safe, the clients report their events from different threads. */
class ConnectionStatus(config: JsonObject, private val onConnected: () -> Unit = {}) {
    enum class State { Connected, Disconnected, Stopped }

    /** The last error stays known after a reconnect. */
    data class Snapshot(val state: State, val since: Instant, val lastError: String? = null, val lastErrorTime: Instant? = null)

    private val secrets = SecretFilter(config)

    @Volatile var current = Snapshot(State.Stopped, Instant.now())
        private set

    val isConnected get() = current.state == State.Connected

    /** Events are ignored before the start and after the stop, a client can still report something while it is closed. */
    @Synchronized
    fun started() {
        if (current.state == State.Stopped) change(State.Disconnected)
    }

    @Synchronized
    fun stopped() = change(State.Stopped)

    fun connected() {
        if (isConnected) return // called for every written block
        synchronized(this) {
            if (current.state == State.Stopped) return
            change(State.Connected)
        }
        onConnected()
    }

    @Synchronized
    fun disconnected(error: String) {
        if (current.state == State.Stopped) return
        // One assignment, so that nobody sees the new state with the old error
        val now = Instant.now()
        val since = if (current.state == State.Disconnected) current.since else now
        current = Snapshot(State.Disconnected, since, secrets.remove(error), now)
    }

    fun disconnected(error: Throwable) = disconnected(textOf(error))

    /** An error that says nothing about the connection */
    @Synchronized
    fun error(error: String) {
        if (current.state != State.Stopped) current = current.copy(lastError = secrets.remove(error), lastErrorTime = Instant.now())
    }

    fun error(error: Throwable) = error(textOf(error))

    /** Keeps the last error, like after a reconnect. */
    @Synchronized
    internal fun continueFrom(previous: ConnectionStatus) {
        previous.current.let { current = current.copy(lastError = it.lastError, lastErrorTime = it.lastErrorTime) }
    }

    private fun change(state: State) {
        if (current.state != state) current = current.copy(state = state, since = Instant.now())
    }

    companion object {
        internal fun textOf(error: Throwable): String {
            val cause = if (error is CompletionException || error is ExecutionException) error.cause ?: error else error
            val name = cause.javaClass.simpleName
            val message = cause.message
            return when {
                message.isNullOrBlank() -> name
                name.startsWith("NoStackTrace") -> message // Vert.x futures that failed with a text
                else -> "$name: $message"
            }
        }
    }
}
