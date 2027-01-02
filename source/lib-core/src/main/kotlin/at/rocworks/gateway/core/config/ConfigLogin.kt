package at.rocworks.gateway.core.config

import at.rocworks.gateway.core.auth.AuthService
import at.rocworks.gateway.core.service.ComponentException
import at.rocworks.gateway.core.service.ComponentException.Error
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.Vertx
import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.util.Base64
import java.util.logging.Logger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The login of the configuration API and of the upload page. Throws an IllegalArgumentException if there is no safe
 * password. The tokens are not valid for the data API and vice versa, because its administrators can be other users.
 */
class ConfigLogin(private val vertx: Vertx, password: String?, jwtSecret: String?, private val clock: Clock = Clock.systemUTC()) {
    companion object {
        private const val TOKEN_MINUTES = 30
        private const val MAX_FAILURES = 5
        private const val WAIT_SECONDS = 60L
        private const val MAX_WAITING = 20 // logins of one address at the same time
        private const val MAX_ADDRESSES = 1000
        private const val MIN_SECRET_LENGTH = 32 // bytes, needed by the signature

        private fun randomSecret() = Base64.getEncoder().encodeToString(ByteArray(64).also { SecureRandom().nextBytes(it) })

        /** Throws an IllegalArgumentException if the password is not safe enough for changes of the configuration. */
        fun checkPassword(password: String?) {
            require(!password.isNullOrBlank()) { "ADMIN_PASSWORD is not set" }
            require(password != AuthService.DEFAULT_PASSWORD) { "ADMIN_PASSWORD is the public default password" }
        }

        /**
         * The key for the tokens of one login. They are not valid for another [purpose] with the same secret, and with a
         * new password the old ones are not valid anymore.
         */
        internal fun signingKey(secret: String, purpose: String, password: String): String {
            require(secret.toByteArray().size >= MIN_SECRET_LENGTH) { "JWT_SECRET has less than $MIN_SECRET_LENGTH characters" }
            val mac = Mac.getInstance("HmacSHA256").also { it.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }
            return Base64.getEncoder().encodeToString(mac.doFinal("$purpose/$password".toByteArray()))
        }
    }

    init {
        checkPassword(password)
    }

    private val logger = Logger.getLogger(javaClass.simpleName)
    internal val users = AuthService(vertx, signingKey(jwtSecret ?: randomSecret(), "config", password!!), TOKEN_MINUTES, clock, password)

    private class Address {
        var failures = 0
        var end: Instant = Instant.MIN // of the time in which the failures count
        var waiting = 0
        var last: Future<*> = Future.succeededFuture<Void>()
    }
    private val addresses = HashMap<String, Address>()

    private fun isBlocked(entry: Address): Boolean {
        if (entry.end <= clock.instant()) entry.failures = 0
        return entry.failures >= MAX_FAILURES
    }

    /**
     * The result is a token. Fails with a [ComponentException]. The logins of an address are checked one after the other.
     * So the wrong ones are also limited if there are many at the same time, and right ones are not refused.
     */
    fun login(address: String, username: String, password: String): Future<String> {
        val context = vertx.getOrCreateContext()
        val promise = Promise.promise<String>()
        synchronized(addresses) {
            val now = clock.instant()
            addresses.values.removeIf { it.waiting == 0 && it.end <= now }
            val entry = addresses[address] ?: if (addresses.size < MAX_ADDRESSES) Address().also { addresses[address] = it } else return tooManyLogins()
            if (entry.waiting >= MAX_WAITING || isBlocked(entry)) return tooManyLogins()
            entry.waiting++
            val result = entry.last.transform { _ -> check(address, entry, username, password) }
            entry.last = result
            result
        }.onComplete { result -> context.runOnContext { promise.handle(result) } } // the one before can be of another listener
        return promise.future()
    }

    private fun tooManyLogins() = Future.failedFuture<String>(ComponentException(Error.TooManyLogins, "Too many logins, try again in $WAIT_SECONDS seconds"))

    private fun check(address: String, entry: Address, username: String, password: String): Future<String> {
        val isBlocked = synchronized(addresses) { isBlocked(entry).also { if (it) entry.waiting-- } }
        if (isBlocked) return tooManyLogins()
        return users.authenticate(username, password).compose { token ->
            if ("admin" in token.roles) Future.succeededFuture(token.accessToken) else Future.failedFuture(IllegalStateException())
        }.transform { result ->
            synchronized(addresses) {
                entry.waiting--
                entry.failures = if (result.succeeded()) 0 else entry.failures + 1
                entry.end = if (result.succeeded()) Instant.MIN else clock.instant().plusSeconds(WAIT_SECONDS)
            }
            if (result.succeeded()) return@transform Future.succeededFuture(result.result())
            logger.warning("Wrong login from [$address]")
            Future.failedFuture(ComponentException(Error.LoginFailed, "Wrong user name or password"))
        }
    }

    /** True for a valid token of an administrator */
    fun isAdmin(token: String): Future<Boolean> = users.validateToken(token).map { users.getUserContext(it).hasRole("admin") }.otherwise(false)

    /** False if the token was not valid */
    fun logout(token: String): Future<Boolean> = users.revoke(token).map(true).otherwise(false)
}
