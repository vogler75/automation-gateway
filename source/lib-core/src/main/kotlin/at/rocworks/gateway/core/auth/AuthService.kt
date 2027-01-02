package at.rocworks.gateway.core.auth

import io.jsonwebtoken.Claims
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.security.Keys
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.mindrot.jbcrypt.BCrypt
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger
import javax.crypto.SecretKey

/**
 * Authentication service responsible for user authentication and JWT token management.
 *
 * Features:
 * - BCrypt password hashing for secure credential storage
 * - JWT token generation with configurable expiration
 * - Token validation and claims extraction
 * - Role-based access control support
 * - In-memory user store (production should use external identity provider)
 */
class AuthService(
    private val vertx: Vertx,
    private val secretKey: String,
    private val tokenExpirationMinutes: Int = 15,
    private val clock: Clock = Clock.systemUTC(),
    adminPassword: String? = System.getenv("ADMIN_PASSWORD")
) {
    companion object {
        /** Used by the data API if there is no other one. It is public, so it must not protect anything that can change the gateway. */
        const val DEFAULT_PASSWORD = "changeme"

        /** After this time the password is needed again */
        val MAX_LOGIN_TIME: Duration = Duration.ofHours(12)
        private const val LOGIN_TIME = "auth_time"
    }

    private val logger = Logger.getLogger(javaClass.name)
    private val signingKey: SecretKey = Keys.hmacShaKeyFor(secretKey.toByteArray(StandardCharsets.UTF_8))

    // In-memory user store - In production, integrate with external identity provider
    private val users = ConcurrentHashMap<String, User>()

    /** The ids of the tokens that are not valid anymore, with the end of their time */
    private val revoked = ConcurrentHashMap<String, Instant>()

    data class User(
        val username: String,
        val passwordHash: String,
        val roles: Set<String>,
        val email: String? = null
    )

    data class AuthToken(
        val accessToken: String,
        val tokenType: String = "Bearer",
        val expiresIn: Long,
        val username: String,
        val roles: Set<String>
    )

    init {
        // Initialize with default admin user if no users exist
        // In production, this should be configured via environment variables
        val adminUser = User(
            username = "admin",
            passwordHash = BCrypt.hashpw(adminPassword ?: DEFAULT_PASSWORD, BCrypt.gensalt()),
            roles = setOf("admin", "operator", "viewer"),
            email = "admin@automation-gateway.local"
        )
        users[adminUser.username] = adminUser

        logger.info("AuthService initialized with ${users.size} user(s)")
        if (adminPassword == null) logger.warning("Default admin user created - change password immediately in production!")
    }

    private fun <T : Any> executeBlockingNonNull(block: () -> T): Future<T> {
        val promise = Promise.promise<T>()
        vertx.executeBlocking(java.util.concurrent.Callable { block() })
            .onSuccess { result ->
                if (result != null) promise.complete(result)
                else promise.fail(IllegalStateException("Blocking operation returned null"))
            }
            .onFailure { promise.fail(it) }
        return promise.future()
    }

    /**
     * Authenticate user with username and password.
     * Returns a JWT token on success.
     */
    fun authenticate(username: String, password: String): Future<AuthToken> {
        return executeBlockingNonNull {
            val user = users[username]
                ?: throw AuthenticationException("Invalid credentials")

            if (!BCrypt.checkpw(password, user.passwordHash)) {
                logger.warning("Failed login attempt for user: $username")
                throw AuthenticationException("Invalid credentials")
            }

            val token = generateToken(user)
            logger.info("Successful authentication for user: $username")
            token
        }
    }

    /**
     * Returns a new token for a user with a valid one. The time of the login stays the same,
     * the roles are the current ones of the user.
     */
    fun refresh(context: UserContext): Future<AuthToken> {
        return executeBlockingNonNull {
            val user = users[context.username]
                ?: throw AuthenticationException("User does not exist anymore")
            if (!clock.instant().isBefore(context.loginTime.plus(MAX_LOGIN_TIME)))
                throw AuthenticationException("The login is too old")
            generateToken(user, context.loginTime)
        }
    }

    /**
     * Generate JWT token for authenticated user.
     */
    private fun generateToken(user: User, loginTime: Instant = clock.instant()): AuthToken {
        val now = clock.instant()
        val expiration = now.plus(tokenExpirationMinutes.toLong(), ChronoUnit.MINUTES)

        val token = Jwts.builder()
            .id(UUID.randomUUID().toString())
            .subject(user.username)
            .claim("roles", user.roles.toList())
            .claim("email", user.email)
            .claim(LOGIN_TIME, loginTime.epochSecond)
            .issuedAt(Date.from(now))
            .expiration(Date.from(expiration))
            .signWith(signingKey)
            .compact()

        return AuthToken(
            accessToken = token,
            expiresIn = tokenExpirationMinutes * 60L,
            username = user.username,
            roles = user.roles
        )
    }

    /**
     * Validate JWT token and extract claims.
     */
    fun validateToken(token: String): Future<Claims> {
        return executeBlockingNonNull {
            try {
                Jwts.parser()
                    .verifyWith(signingKey)
                    .clock { Date.from(clock.instant()) }
                    .build()
                    .parseSignedClaims(token)
                    .payload
                    .also { if (it.id != null && revoked.containsKey(it.id)) throw AuthenticationException("The token was revoked") }
            } catch (e: Exception) {
                logger.warning("Token validation failed: ${e.javaClass.simpleName}") // the text can contain parts of the token
                throw AuthenticationException("Invalid or expired token", e)
            }
        }
    }

    /** The token is not valid anymore. Fails if it was not valid before. */
    fun revoke(token: String): Future<Void> = validateToken(token).map { claims ->
        revoked.values.removeIf { it < clock.instant() }
        revoked[claims.id] = claims.expiration.toInstant()
        null
    }

    /** The roles in a token can be old. True if the user still exists and has the role now. */
    fun hasRole(context: UserContext, role: String): Boolean = users[context.username]?.roles?.contains(role) == true

    /**
     * Extract user context from validated claims.
     */
    fun getUserContext(claims: Claims): UserContext {
        val username = claims.subject
        @Suppress("UNCHECKED_CAST")
        val roles = (claims["roles"] as? List<String>)?.toSet() ?: emptySet()
        val email = claims["email"] as? String

        return UserContext(
            username = username,
            roles = roles,
            email = email,
            loginTime = (claims[LOGIN_TIME] as? Number)?.let { Instant.ofEpochSecond(it.toLong()) }
                ?: claims.issuedAt?.toInstant() ?: Instant.EPOCH // a token of an older version
        )
    }

    /**
     * Add a new user to the system (admin only).
     * In production, this would integrate with external identity provider.
     */
    fun addUser(username: String, password: String, roles: Set<String>, email: String? = null): Future<User> {
        return executeBlockingNonNull {
            if (users.containsKey(username)) {
                throw AuthenticationException("User already exists")
            }

            val user = User(
                username = username,
                passwordHash = BCrypt.hashpw(password, BCrypt.gensalt()),
                roles = roles,
                email = email
            )

            users[username] = user
            logger.info("Created user: $username with roles: $roles")
            user
        }
    }

    /**
     * Remove a user from the system (admin only).
     */
    fun removeUser(username: String): Future<Boolean> {
        return executeBlockingNonNull {
            val removed = users.remove(username) != null
            if (removed) {
                logger.info("Removed user: $username")
            }
            removed
        }
    }

    /**
     * Load users from configuration.
     * Expected format:
     * {
     *   "users": [
     *     {
     *       "username": "admin",
     *       "password": "hashed_password",
     *       "roles": ["admin", "operator"],
     *       "email": "admin@example.com"
     *     }
     *   ]
     * }
     */
    fun loadUsersFromConfig(config: JsonObject): Future<Int> {
        return executeBlockingNonNull {
            val usersArray = config.getJsonArray("users") ?: JsonArray()
            var count = 0

            for (i in 0 until usersArray.size()) {
                val userJson = usersArray.getJsonObject(i)
                val username = userJson.getString("username")
                val passwordHash = userJson.getString("password")
                val rolesArray = userJson.getJsonArray("roles")
                val roles = (0 until rolesArray.size())
                    .map { rolesArray.getString(it) }
                    .toSet()
                val email = userJson.getString("email")

                val user = User(username, passwordHash, roles, email)
                users[username] = user
                count++
            }

            logger.info("Loaded $count users from configuration")
            count
        }
    }
}

/**
 * User context extracted from authenticated request.
 */
data class UserContext(
    val username: String,
    val roles: Set<String>,
    val email: String?,
    val loginTime: Instant
) {
    fun hasRole(role: String): Boolean = roles.contains(role)

    fun hasAnyRole(vararg requiredRoles: String): Boolean =
        requiredRoles.any { roles.contains(it) }
}

/**
 * Authentication exception for auth-related errors.
 */
class AuthenticationException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)
