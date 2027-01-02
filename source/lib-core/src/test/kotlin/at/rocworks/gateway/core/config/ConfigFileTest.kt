package at.rocworks.gateway.core.config

import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonObject
import io.vertx.config.yaml.YamlProcessor
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.GroupPrincipal
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

class ConfigFileTest {
    @TempDir
    lateinit var directory: Path
    private val vertx = Vertx.vertx()
    private val yaml by lazy { directory.resolve("config.yaml") }
    private val json by lazy { directory.resolve("config.json") }

    @AfterEach
    fun close() {
        vertx.close().get()
    }

    private fun <T> Future<T>.get(): T = toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)
    private fun files() = Files.list(directory).use { files -> files.map { it.fileName.toString() }.sorted().toList() }
    private fun permissions(path: Path) = PosixFilePermissions.toString(Files.getPosixFilePermissions(path))
    private fun load(path: Path) = YamlProcessor().process(vertx, null, Buffer.buffer(path.readText())).get()

    private val config = JsonObject("""{"Drivers": {"Mqtt": [{"Id": "a", "Port": 1883, "Ratio": 0.5, "Big": 1e30, "Long": 123456789012, "On": true, "Nothing": null, "Empty": {}, "None": [],
        "Texts": ["123", "0x1F", "1e3", "1_000", "012", "yes", "no", "null", "~", "", " a ", "#x", "a: b", "- x", "*a", "&a", "!a", "%a", "@a", "`a", "{a", "[a", "a #b", "2024-01-01", "12:30:45", "=", "<<", "äöü€😀", "line 1\nline 2\n", "tab\t", "'", "\"", "\\", "${"long ".repeat(50)}"]}]}}""")

    @Test
    fun `a YAML file has the same values after it is saved`() {
        yaml.writeText("# old\n")
        ConfigFile(yaml).write(config)
        assertFalse(yaml.readText().startsWith("{")) { yaml.readText() }
        assertEquals(config, load(yaml))
        assertEquals("# old\n", directory.resolve("config.yaml.bak").readText())
        assertEquals(listOf("config.yaml", "config.yaml.bak"), files())
    }

    @Test
    fun `a JSON file stays a JSON file`() {
        json.writeText("{}")
        ConfigFile(json).write(config)
        assertEquals(config, JsonObject(json.readText()))
        assertEquals(listOf("config.json", "config.json.bak"), files())
    }

    @Test
    fun `dates and keys of YAML become the types of JSON`() {
        yaml.writeText("Loggers:\n  X:\n    - Date: 2024-01-02\n      5: {7: a}\n")
        val plain = ConfigFile.plain(load(yaml))
        assertEquals("""{"Loggers":{"X":[{"Date":"2024-01-02T00:00:00Z","5":{"7":"a"}}]}}""", plain.copy().encode())
    }

    @Test
    fun `common parts are not written as references`() {
        val common = JsonObject().put("Topic", "a")
        ConfigFile(yaml).write(JsonObject().put("A", common).put("B", common))
        assertEquals("A:\n  Topic: a\nB:\n  Topic: a\n", yaml.readText())
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `permissions are kept and new files are private`() {
        ConfigFile(yaml).write(config)
        assertEquals("rw-------", permissions(yaml))
        assertFalse(directory.resolve("config.yaml.bak").exists())
        Files.setPosixFilePermissions(yaml, PosixFilePermissions.fromString("rw-r-----"))
        ConfigFile(yaml).write(config)
        assertEquals("rw-r-----", permissions(yaml))
        assertEquals("rw-r-----", permissions(directory.resolve("config.yaml.bak")))
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `a link stays a link`() {
        val target = Files.createDirectory(directory.resolve("data")).resolve("real.yaml").also { it.writeText("old") }
        Files.createSymbolicLink(yaml, target)
        ConfigFile(yaml).write(config)
        assertTrue(Files.isSymbolicLink(yaml))
        assertEquals(config, load(target))
    }

    @Test
    fun `a failed save leaves the old file and no others`() {
        yaml.writeText("old")
        val backup = Files.createDirectory(directory.resolve("config.yaml.bak")) // can't be replaced
        backup.resolve("x").writeText("x")
        assertThrows(java.io.IOException::class.java) { ConfigFile(yaml).write(config) }
        assertEquals("old", yaml.readText())
        assertEquals(listOf("config.yaml", "config.yaml.bak"), files())
    }

    private fun replace(path: Path, content: String) = ConfigFile(path).replace(vertx, Buffer.buffer(content)).get()

    @Test
    fun `an uploaded file is only converted if it has the other format`() {
        val text = "# comment\nDrivers: {Mqtt: [{Id: a}]}\n"
        replace(yaml, text)
        assertEquals(text, yaml.readText())
        replace(json, text)
        assertEquals("""{"Drivers":{"Mqtt":[{"Id":"a"}]}}""", JsonObject(json.readText()).encode())
        replace(yaml, "{\t\"Loggers\": {}}")
        assertEquals("""{"Loggers":{}}""", load(yaml).encode())
    }

    @Test
    fun `only a valid configuration replaces the file`() {
        yaml.writeText("old")
        fun fails(content: String, text: String) {
            val error = assertThrows(ExecutionException::class.java) { replace(yaml, content) }.cause!!
            assertTrue(error is ConfigFile.InvalidException && text in error.message!!) { "$error" }
        }
        fails("Drivers:\n  a: b: c", "line 2")
        fails("just a text", "no valid YAML")
        fails("", "none of the sections")
        fails("Driver: {}", "none of the sections")
        fails("Drivers: [a]", "Drivers must")
        fails("Drivers: {Mqtt: {Id: a}}", "Drivers.Mqtt must")
        fails("Drivers: {Mqtt: [a]}", "Drivers.Mqtt must")
        assertEquals("old", yaml.readText())
        assertEquals(listOf("config.yaml"), files())
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `another group does not get the permissions of the group`() {
        class User(private val name: String) : GroupPrincipal {
            override fun getName() = name
        }
        class View(val allowed: Set<String>) : PosixFileAttributeView {
            var user: UserPrincipal = User("gateway")
            var team: GroupPrincipal = User("users")
            var mode = "rw-------"
            override fun name() = "posix"
            override fun getOwner() = user
            override fun setOwner(owner: UserPrincipal) = if ("owner" in allowed) user = owner else throw IOException("not allowed")
            override fun setGroup(group: GroupPrincipal) = if ("group" in allowed) team = group else throw IOException("not allowed")
            override fun setPermissions(perms: Set<PosixFilePermission>) { mode = PosixFilePermissions.toString(perms) }
            override fun setTimes(modified: FileTime?, access: FileTime?, create: FileTime?) {}
            override fun readAttributes() = object : PosixFileAttributes by Files.readAttributes(directory, PosixFileAttributes::class.java) {
                override fun owner() = user
                override fun group() = team
                override fun permissions() = PosixFilePermissions.fromString(mode)
            }
        }
        val source = View(emptySet()).apply {
            user = User("alice")
            team = User("plant")
            mode = "rw-r--r--"
        }.readAttributes()
        fun copy(vararg allowed: String) = View(allowed.toSet()).let {
            ConfigFile(yaml).copyPermissions(source, it)
            listOf(it.user.name, it.team.name, it.mode)
        }
        assertEquals(listOf("alice", "plant", "rw-r--r--"), copy("owner", "group"))
        assertEquals(listOf("gateway", "plant", "rw-r--r--"), copy("group"))
        assertEquals(listOf("alice", "users", "rw----r--"), copy("owner"))
        assertEquals(listOf("gateway", "users", "rw----r--"), copy())
    }
}
