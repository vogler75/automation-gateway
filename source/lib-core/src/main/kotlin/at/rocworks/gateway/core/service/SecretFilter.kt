package at.rocworks.gateway.core.service

import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import java.net.URLDecoder

/** Removes passwords and tokens from error texts. Some clients repeat the URL or the options of a connection in them. */
class SecretFilter(config: JsonObject) {
    companion object {
        private const val MAX_LENGTH = 300
        private const val HIDDEN = "***"
        private const val NAMES = "password|passwd|pwd|passphrase|secret|token|api[-_]?key|credential"
        private val SECRET_NAME = Regex("$NAMES|jaas", RegexOption.IGNORE_CASE)
        private const val SHORT_LENGTH = 4
        private val USER_INFO = Regex("""(://|jdbc:oracle:\w+:)(\S+)@""") // up to the last @, passwords can contain / and @
        private val ASSIGNMENT = Regex("""((?:$NAMES)["']?\s*[=:]\s*)("[^"]*"|'[^']*'|\{[^}]*+(?:}}[^}]*+)*+}?|[^\s&;,]+)""", RegexOption.IGNORE_CASE)
        private val USER_INFO_START = Regex("""://|jdbc:oracle:\w+:""")
        private val WORD = Regex("""\S+""")
    }

    private val secrets: List<String> = ArrayList<String>()
        .also { collect("", config, it) }
        .filter { it.isNotBlank() }
        .distinct()
        .sortedByDescending { it.length }

    // A short one is often a part of other words
    private val patterns = secrets.map {
        val text = Regex.escape(it)
        Regex(if (it.length < SHORT_LENGTH) "(?<![\\p{L}\\p{N}])$text(?![\\p{L}\\p{N}])" else text)
    }

    private fun collect(name: String, value: Any?, result: MutableList<String>) {
        when (value) {
            null -> {}
            is JsonObject -> value.forEach { collect(it.key, it.value, result) }
            is JsonArray -> value.forEach { collect(name, it, result) }
            else -> {
                val text = value.toString()
                if (SECRET_NAME.containsMatchIn(name)) result.add(text)
                USER_INFO.findAll(text).forEach {
                    val separator = if (it.groupValues[1] == "://") ':' else '/'
                    addEncoded(it.groupValues[2].substringAfter(separator), result)
                }
                if ("://" in text || "jdbc:" in text || SECRET_NAME.containsMatchIn(name)) {
                    ASSIGNMENT.findAll(text).forEach { addEncoded(it.groupValues[2].trim('"', '\'').removeSurrounding("{", "}"), result) }
                }
            }
        }
    }

    private fun addEncoded(text: String, result: MutableList<String>) {
        result.add(text)
        try {
            result.add(URLDecoder.decode(text, Charsets.UTF_8))
        } catch (e: IllegalArgumentException) {
            // not encoded
        }
    }

    /** The same result as with [USER_INFO], but fast for every text. Clients can send texts that are made to be slow. */
    private fun hideUserInfo(word: String): String {
        val end = word.lastIndexOf('@')
        val start = (if (end < 0) null else USER_INFO_START.find(word))?.let { it.range.last + 1 } ?: return word
        return if (start < end) word.take(start) + HIDDEN + word.substring(end) else word
    }

    /** Keeps the length and the line breaks of the text. */
    fun hide(text: String): String = patterns.fold(text) { result, secret -> result.replace(secret, HIDDEN) }
        .replace(WORD) { hideUserInfo(it.value) }
        .replace(ASSIGNMENT) { it.groupValues[1] + HIDDEN }

    /** For short error texts in one line. */
    fun remove(text: String): String {
        val visible = hide(text).replace(Regex("\\s+"), " ").trim()
        return if (visible.length <= MAX_LENGTH) visible else visible.take(MAX_LENGTH) + "..."
    }
}
