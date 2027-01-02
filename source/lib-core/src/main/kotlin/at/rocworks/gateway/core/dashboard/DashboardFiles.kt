package at.rocworks.gateway.core.dashboard

import io.vertx.core.buffer.Buffer
import java.security.MessageDigest

/** The files of the dashboard. Only the ones of this list are served, a new file must be added here. */
object DashboardFiles {
    const val RESOURCES = "at/rocworks/gateway/dashboard"
    const val INDEX = "index.html"

    class File(val content: Buffer, val contentType: String, val eTag: String)

    val names = listOf(
        INDEX, "logo.svg", "app.css",
        "app.js", "api.js", "store.js", "ui.js", "charts.js", "flow.js", "pages.js",
        "config.js", "editor.js"
    )

    private val files: Map<String, File> by lazy { names.mapNotNull { name -> load(name)?.let { name to it } }.toMap() }

    fun get(name: String): File? = files[name]

    private fun load(name: String): File? {
        val bytes = javaClass.getResourceAsStream("/$RESOURCES/$name")?.use { it.readBytes() } ?: return null
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).take(16).joinToString("") { "%02x".format(it) }
        return File(Buffer.buffer(bytes), contentTypeOf(name), "\"$hash\"")
    }

    private fun contentTypeOf(name: String) = when (name.substringAfterLast('.')) {
        "html" -> "text/html; charset=utf-8"
        "css" -> "text/css; charset=utf-8"
        "js" -> "text/javascript; charset=utf-8"
        "svg" -> "image/svg+xml"
        else -> throw IllegalArgumentException("Unknown type of the file [$name]")
    }
}
