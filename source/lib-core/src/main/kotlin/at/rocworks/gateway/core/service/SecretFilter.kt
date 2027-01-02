package at.rocworks.gateway.core.service

import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import java.net.URLDecoder

/** Removes passwords and tokens from error texts. Some clients repeat the URL or the options of a connection in them. */
class SecretFilter(config: JsonObject) {
    companion object {
        private const val MAX_LENGTH = 300
        const val HIDDEN = "***"
        private const val NAMES = "password|passwd|pwd|passphrase|secret|token|(?:api|access|private|keystore)[-_.]?key|credential"
        private val SECRET_NAME = Regex("$NAMES|jaas|user[-_.]?info", RegexOption.IGNORE_CASE)
        private const val SHORT_LENGTH = 4
        private val ASSIGNMENT = Regex("""((?:$NAMES)["']?\s*[=:]\s*)("[^"]*"|'[^']*'|\{[^}]*+(?:}}[^}]*+)*+}?|[^\s&;,]+)""", RegexOption.IGNORE_CASE)
        // In a configuration only the next parameter ends a value: ; in URLs without ? as of SQL Server, otherwise &
        private val VALUE = Regex("""((?:$NAMES)["']?\s*[=:]\s*)("[^"]*"(?=\s*(?:;|$))|'[^']*'(?=\s*(?:;|$))|\{[^}]*+(?:}}[^}]*+)*+(?:}(?=\s*(?:;|$))|$)|[^;]+)""", RegexOption.IGNORE_CASE)
        private val QUERY_VALUE = Regex("""((?:$NAMES)["']?\s*[=:]\s*)([^&]+)""", RegexOption.IGNORE_CASE)
        private val USER_INFO_START = Regex("""://|jdbc:oracle:\w+:""")
        private val WORD = Regex("""\S+""")

        fun isSecret(name: String) = SECRET_NAME.containsMatchIn(name)

        /** A value of a configuration without its secrets, [HIDDEN] instead of them. */
        fun mask(name: String, value: Any): Any {
            val text = value.toString()
            if (isSecret(name)) return if (text.isBlank()) value else HIDDEN
            if (value !is String) return value
            return hiddenRanges(text).foldRight(text) { range, result -> result.replaceRange(range, HIDDEN) }
        }

        /** The secret parts of a URL, the first one first. A password can contain @ as well. Then user info and parameter overlap and are one part. */
        private fun hiddenRanges(text: String): List<IntRange> {
            val userInfo = userInfoOf(text)
            val values = findValues(text).filter { userInfo == null || it.range.first !in userInfo || '=' in it.groupValues[1] }.map { it.groups[2]!!.range }
            val result = ArrayList<IntRange>()
            (values + listOfNotNull(userInfo)).sortedBy { it.first }.forEach {
                val last = result.lastOrNull()
                if (last == null || it.first > last.last) result.add(it)
                else result[result.lastIndex] = last.first..maxOf(last.last, it.last)
            }
            return result
        }

        /** The secret parameters in the URL of a configuration. */
        private fun findValues(text: String): List<MatchResult> {
            if (!hasParameters(text)) return emptyList()
            val query = text.indexOf('?').let { if (it < 0) text.length else it }
            return VALUE.findAll(text).takeWhile { it.range.first < query }.toList() + QUERY_VALUE.findAll(text, query)
        }

        private fun hasParameters(text: String) = "://" in text || "jdbc:" in text

        private fun hideUserInfo(word: String) = userInfoOf(word)?.let { word.replaceRange(it, HIDDEN) } ?: word

        /** Up to the last @, passwords can contain / and @. No regular expression for all of it, a text could make it slow. */
        private fun userInfoOf(text: String): IntRange? {
            val end = text.lastIndexOf('@')
            val start = (if (end < 0) null else USER_INFO_START.find(text))?.let { it.range.last + 1 } ?: return null
            return if (start < end) start until end else null
        }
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
                if (isSecret(name)) result.add(text)
                (WORD.findAll(text).map { it.value } + text).forEach { part -> // user info can contain spaces
                    val range = userInfoOf(part) ?: return@forEach
                    val separator = if (part.startsWith("://", range.first - 3)) ':' else '/'
                    addEncoded(part.substring(range).substringAfter(separator), result)
                }
                // If a password is in two of them, it is only hidden completely by the whole part
                if (!isSecret(name)) hiddenRanges(text).forEach { addEncoded(text.substring(it), result) }
                val values = if (isSecret(name)) ASSIGNMENT.findAll(text).toList() else findValues(text)
                values.forEach { addEncoded(it.groupValues[2].trim('"', '\'').removeSurrounding("{", "}"), result) }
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
