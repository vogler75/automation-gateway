package at.rocworks.gateway.core.config

import io.vertx.config.yaml.YamlProcessor
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.error.MarkedYAMLException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.util.logging.Logger

/** The configuration file of the gateway. Its name ends with .json, otherwise it is a YAML file. */
class ConfigFile(val path: Path) {
    val isJson = path.toString().endsWith(".json")
    val backup: Path get() = target().let { it.resolveSibling("${it.fileName}.bak") }

    /** A file that can't be used. The message is made for the user. */
    class InvalidException(message: String) : Exception(message)

    companion object {
        private val GROUP_PERMISSIONS = setOf(PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE)
        val SECTIONS = listOf("Drivers", "Servers", "Loggers")
        private val LOCK = Any() // the upload page and the configuration API can write the same file

        /** Only with the types of JSON and without common objects, for which YAML would use references. */
        @Suppress("UNCHECKED_CAST")
        fun plain(config: JsonObject) = JsonObject(plainValue(config) as Map<String, Any?>)

        private fun plainValue(value: Any?): Any? = when (value) {
            null, is String, is Number, is Boolean -> value
            is JsonObject -> plainValue(value.map)
            is JsonArray -> plainValue(value.list)
            is Map<*, *> -> LinkedHashMap<String, Any?>().also { map -> value.forEach { map[it.key.toString()] = plainValue(it.value) } }
            is List<*> -> value.mapTo(ArrayList()) { plainValue(it) }
            is java.util.Date -> value.toInstant().toString()
            else -> value.toString()
        }

        private fun encode(config: JsonObject, isJson: Boolean): String {
            if (isJson) return plain(config).encodePrettily()
            val options = DumperOptions().apply {
                defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
                splitLines = false
            }
            return Yaml(options).dump(plainValue(config))
        }

        private fun parse(vertx: Vertx, content: Buffer, isJson: Boolean): Future<JsonObject> {
            val result = if (isJson) Future.future { it.complete(content.toJsonObject()) } else YamlProcessor().process(vertx, null, content) // the same as at the start
            return result.recover { error ->
                val cause = error.cause ?: error
                val reason = if (cause is MarkedYAMLException) ": ${cause.problem}" + (cause.problemMark?.let { " in line ${it.line + 1}" } ?: "") else ""
                Future.failedFuture(InvalidException("The file is no valid ${if (isJson) "JSON" else "YAML"}$reason"))
            }
        }

        private fun check(config: JsonObject) {
            fun check(isValid: Boolean, message: String) {
                if (!isValid) throw InvalidException(message)
            }
            check(SECTIONS.any(config::containsKey), "The file has none of the sections ${SECTIONS.joinToString()}")
            SECTIONS.forEach { section ->
                val types = config.getValue(section) ?: return@forEach
                check(types is JsonObject, "$section must contain the types of the components")
                (types as JsonObject).forEach { (type, list) ->
                    check(list == null || list is JsonArray && list.all { it is JsonObject }, "$section.$type must be a list of components")
                }
            }
        }
    }

    /**
     * Replaces the file with an uploaded one, if this is a valid configuration. YAML and JSON are possible for both
     * types of files, the content is only converted if it does not fit to the name.
     */
    fun replace(vertx: Vertx, content: Buffer): Future<Void> =
        parse(vertx, content, isJson).map { it to content }.recover { error ->
            parse(vertx, content, !isJson).map { it to Buffer.buffer(encode(it, isJson)) }.recover { Future.failedFuture(error) }
        }.compose { (config, result) ->
            check(config)
            vertx.executeBlocking { write(result.bytes) }.mapEmpty()
        }

    fun write(config: JsonObject) = write(encode(config, isJson).toByteArray())

    // The name can be a link, then the file behind it is replaced
    private fun target(): Path = try {
        path.toRealPath()
    } catch (e: NoSuchFileException) {
        path.toAbsolutePath()
    }

    private fun write(content: ByteArray): Unit = synchronized(LOCK) {
        val target = target()
        val temporary = ArrayList<Path>()
        fun create(content: ByteArray): Path {
            val file = Files.createTempFile(target.parent, ".${target.fileName}", ".tmp") // only for the owner
            temporary.add(file)
            FileChannel.open(file, StandardOpenOption.WRITE).use {
                val buffer = ByteBuffer.wrap(content)
                while (buffer.hasRemaining()) it.write(buffer)
                it.force(true)
            }
            if (Files.exists(target)) copyPermissions(target, file)
            return file
        }
        try {
            val new = create(content)
            if (Files.exists(target)) move(create(Files.readAllBytes(target)), backup)
            move(new, target)
        } finally {
            temporary.forEach(Files::deleteIfExists)
        }
    }

    private fun move(from: Path, to: Path) {
        Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun copyPermissions(from: Path, to: Path) {
        val source = Files.getFileAttributeView(from, PosixFileAttributeView::class.java)?.readAttributes() ?: return // Windows uses those of the directory
        copyPermissions(source, Files.getFileAttributeView(to, PosixFileAttributeView::class.java))
    }

    internal fun copyPermissions(source: PosixFileAttributes, target: PosixFileAttributeView) {
        fun keep(name: String, set: () -> Unit): Boolean = try {
            set()
            true
        } catch (e: IOException) {
            Logger.getLogger(javaClass.simpleName).warning("The $name of $path can't be kept: $e")
            false
        }
        val current = target.readAttributes()
        // First the group, it can't be changed anymore if the file belongs to someone else
        val hasGroup = current.group() == source.group() || keep("group") { target.setGroup(source.group()) }
        if (current.owner() != source.owner()) keep("owner") { target.setOwner(source.owner()) }
        // Another group must not get the permissions
        target.setPermissions(if (hasGroup) source.permissions() else source.permissions() - GROUP_PERMISSIONS)
    }
}
