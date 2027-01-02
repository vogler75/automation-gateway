package at.rocworks.gateway.core.config

import at.rocworks.gateway.core.service.ComponentException
import at.rocworks.gateway.core.service.SecretFilter
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject

/** Replaces the secrets of a configuration by [SecretFilter.HIDDEN], and this by the secrets again. */
object ConfigSecrets {
    private val MASKED_PASSWORD = Regex("://[^\\s/:@]*:\\*\\*\\*@") // entered like this, the mask also hides the user

    /** Where a driver or logger sends its secrets, and how they are protected on the way. */
    private val TARGETS = setOf(
        "Host", "Port", "Url", "EndpointUrl", "UpdateEndpointUrl", "Servers", "Ssl", "TrustAll", "SecurityPolicy", "SecurityPolicyUri",
        "bootstrap.servers", "security.protocol", "sasl.mechanism", "sasl.oauthbearer.token.endpoint.url", "ssl.endpoint.identification.algorithm" // Kafka
    )

    fun mask(config: JsonObject): JsonObject = maskValue("", config) as JsonObject

    private fun maskValue(name: String, value: Any?): Any? = when (value) {
        is JsonObject -> JsonObject().also { result -> value.forEach { result.put(it.key, maskValue(nameOf(name, it.key), it.value)) } }
        is JsonArray -> JsonArray(value.map { maskValue(name, it) })
        null, is Boolean -> value
        else -> SecretFilter.mask(name, value)
    }

    // Everything in an object with the name of a secret is secret
    private fun nameOf(parent: String, name: String) = if (SecretFilter.isSecret(parent)) parent else name

    /**
     * Takes the values that are still masked from the stored configuration. Throws a [ComponentException] if there are none.
     * With [isClient] also if the address has changed. Otherwise the secrets could be sent to a server that shows them.
     */
    fun unmask(config: JsonObject, stored: JsonObject?, isClient: Boolean = false): JsonObject {
        val kept = ArrayList<String>()
        val result = unmaskValue("", "", config, stored, kept) as JsonObject
        if (isClient && stored != null && kept.isNotEmpty()) {
            val old = targets("", stored)
            val new = targets("", result)
            (old.keys + new.keys).firstOrNull { old[it] != new[it] }?.let {
                throw ComponentException(ComponentException.Error.InvalidConfig, "Enter ${kept.first()} again, because $it has changed")
            }
        }
        return result
    }

    private fun targets(path: String, config: JsonObject): Map<String, Any?> = config.flatMap { (key, value) ->
        when {
            key in TARGETS -> listOf("$path$key" to value)
            value is JsonObject -> targets("$path$key.", value).toList()
            else -> emptyList()
        }
    }.toMap()

    private fun unmaskValue(path: String, name: String, value: Any?, stored: Any?, kept: MutableList<String>): Any? = when (value) {
        is JsonObject -> JsonObject().also { result ->
            value.forEach {
                val childPath = if (path.isEmpty()) it.key else "$path.${it.key}"
                result.put(it.key, unmaskValue(childPath, nameOf(name, it.key), it.value, (stored as? JsonObject)?.getValue(it.key), kept))
            }
        }
        is JsonArray -> JsonArray(value.mapIndexed { index, item -> unmaskValue("$path[$index]", name, item, storedItem(name, item, index, stored as? JsonArray), kept) })
        is String -> when {
            SecretFilter.HIDDEN !in value -> value
            stored != null && stored !is JsonObject && stored !is JsonArray && maskValue(name, stored) == value -> stored.also { if (it != value) kept.add(path) }
            isMasked(name, value) -> throw ComponentException(ComponentException.Error.InvalidConfig, "$path has only the placeholder ${SecretFilter.HIDDEN} of a secret, enter the value again")
            else -> value
        }
        else -> value
    }

    /** Items can be moved, added and removed. A secret must not get to another item, so only an unchanged one keeps it. */
    private fun storedItem(name: String, item: Any?, index: Int, stored: JsonArray?): Any? {
        val items = stored?.toList().orEmpty()
        val same = items.filter { maskValue(name, it) == item }.distinct()
        return items.getOrNull(index)?.takeIf { it in same } ?: same.singleOrNull()
    }

    private fun isMasked(name: String, text: String): Boolean {
        val value = text.replace(MASKED_PASSWORD, "://${SecretFilter.HIDDEN}@")
        if ("://${SecretFilter.HIDDEN}" in value) return SecretFilter.mask(name, value) == value
        val other = value.replace(SecretFilter.HIDDEN, "x")
        return SecretFilter.mask(name, value) == value && SecretFilter.mask(name, other) != other
    }
}
