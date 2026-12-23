package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

/**
 * What `complementStampStrict` adds to a selection record: what the map's tests read by name or by
 * path, so a complement in a run that differs in it leaves nothing out.
 */
class ExtendedStampTest {

    @TempDir
    lateinit var dir: File

    private val root by lazy {
        File(dir, "root").apply {
            mkdirs()
            File(this, "tracked.txt").writeText("tracked")
            for (arguments in listOf(listOf("init", "-q"), listOf("add", "."))) ProcessBuilder(listOf("git") + arguments).directory(this).start().waitFor()
            File(this, "local.txt").writeText("planted-file")
            File(this, "build/classes/a.txt").apply { parentFile.mkdirs() }.writeText("on the classpath")
        }
    }
    private val mapDir by lazy { File(dir, "map").apply { mkdirs() } }
    private val key = "0123456789abcdef0123456789abcdef"

    /** A map of one JVM whose tests read [files] by path and [variables] by name; null records neither. */
    private fun map(files: List<String>?, variables: List<String>?) {
        fun write(name: String, vararg lines: String) = File(mapDir, name).writeText(lines.joinToString("") { "$it\n" })
        write(AgentContract.COVERAGE_FILE, "SUCCESSFUL\t1\tcom.acme.A\tA")
        write(AgentContract.POSITIONS_FILE, "w\t1\tA")
        write(AgentContract.FIRST_TOUCH_FILE)
        write(AgentContract.NAMED_TOUCH_FILE)
        write(AgentContract.MAP_SCHEMA_VERSION_FILE, "${AgentContract.MAP_SCHEMA_VERSION}")
        val rows = files?.map { Tsv.join("w", "1", AgentContract.RESOURCE_READ, it) }.orEmpty()
        val header = Tsv.join("w", "0", AgentContract.RESOURCE_RECORDED, AgentContract.RESOURCE_RECORDED_SOURCES)
        write(AgentContract.RESOURCE_TOUCH_FILE, *(if (files == null) emptyList() else listOf(header) + rows).toTypedArray())
        File(mapDir, AgentContract.ENV_READS_FILE).apply { if (variables == null) delete() else writeText(variables.joinToString("") { "$it\n" }) }
    }

    private fun source(
        environment: Map<String, String> = mapOf("DB_MODE" to "planted-mode"), workingDir: File = root, key: String? = null,
        listed: List<String> = emptyList(), maxFiles: Int = 100,
    ) = ExtendedStamp.Source(
        mapDir, root, workingDir, listOf(File(root, "build/classes")),
        EnvironmentFingerprint.View("21", "v", null, "Linux", "amd64", emptyList(), environment),
        EnvironmentFingerprint.Rules(emptyList(), emptyList(), root.path, "/g", "/home/ci", secretNames = listed),
        ValueDigests.Protection(listed, key), key, maxFiles,
    )

    @Test
    fun `an untracked file read by path is compared by content, a tracked one and one on the classpath are not`() {
        map(listOf("local.txt", "tracked.txt", "build/classes/a.txt", "gone.txt", "yoriwake-warm-up", "build/tmp/zip_1/jacocoagent.jar"), emptyList())
        val recorded = source().record()

        assertEquals(setOf("file:gone.txt", "file:local.txt"), recorded.components.keys.filter { it.startsWith("file:") }.toSet())
        assertEquals(null, source().mismatch(recorded))
        File(root, "tracked.txt").writeText("edited")
        File(root, "build/classes/a.txt").writeText("built again")
        assertEquals(null, source().mismatch(recorded))
        File(root, "gone.txt").writeText("here")
        assertEquals("`gone.txt`, which a test reads by its path", source().mismatch(recorded))
        File(root, "gone.txt").delete()
        File(root, "local.txt").writeText("other")
        assertEquals("`local.txt`, which a test reads by its path", source().mismatch(recorded))
    }

    @Test
    fun `a variable a test reads and the working directory are compared, and each record has a salt of its own`() {
        map(emptyList(), listOf("DB_MODE", "DB_POOL", "*"))
        val notes = mutableListOf<String>()
        val recorded = source().record(notes)

        assertContains(notes.single(), "a test read the whole environment")
        assertEquals(null, source(mapOf("DB_MODE" to "planted-mode", "GITHUB_JOB" to "2")).mismatch(recorded))
        assertEquals("the environment variable `DB_MODE`, which a test reads", source(mapOf("DB_MODE" to "b")).mismatch(recorded))
        assertEquals("the environment variable `DB_MODE`, which a test reads", source(emptyMap()).mismatch(recorded))
        assertEquals(
            "the environment variable `DB_POOL`, which a test reads",
            source(mapOf("DB_MODE" to "planted-mode", "DB_POOL" to "1")).mismatch(recorded),
        )
        assertEquals("the test JVM's working directory", source(workingDir = File(root, "app")).mismatch(recorded))
        assertNotEquals(recorded.components["env:DB_MODE"], source().record().components["env:DB_MODE"])
        assertFalse("planted-" in recorded.toString())
    }

    @Test
    fun `what the map or git cannot say leaves nothing out, and says why`() {
        fun reason(files: List<String>?, variables: List<String>?, maxFiles: Int = 100): String? {
            map(files, variables)
            return source(maxFiles = maxFiles).let { it.mismatch(it.record()) }
        }
        assertEquals("the files its tests read by path: the map does not list them", reason(null, emptyList()))
        assertEquals("the files its tests read by path: a test may have read every file", reason(listOf("*"), emptyList()))
        assertEquals("the files its tests read by path: they are more than 0, the most that are read", reason(listOf("local.txt"), emptyList(), maxFiles = 0))
        assertEquals("the environment variables its tests read: which variables the tests read was not observed", reason(emptyList(), null))
        assertEquals(null, reason(emptyList(), emptyList()))
    }

    @Test
    fun `a directory read by path is compared file by file, a secret one among them hidden`() {
        val config = File(root, "config").apply { mkdirs() }
        File(config, ".env").writeText("PASSWORD=planted")
        val open = File(config, "app.properties").apply { writeText("a=1") }
        map(listOf("config"), emptyList())
        val recorded = source().record()

        assertEquals(setOf("dir:config", "file:config/.env", "file:config/app.properties"), recorded.components.keys.filter { "config" in it }.toSet())
        assertEquals("set", recorded.components["file:config/.env"])
        assertEquals(null, source().mismatch(recorded))
        open.writeText("a=2")
        assertEquals("`config/app.properties`, which a test reads by its path", source().mismatch(recorded))
        open.writeText("a=1")
        File(config, "new.properties").writeText("")
        assertEquals("the files below `config`, which a test reads by its path", source().mismatch(recorded))
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `a link is judged by its target's name too, and a tracked one that leaves the project by its content`() {
        File(root, ".env").writeText("PASSWORD=planted")
        val outside = File(dir, "outside.yml").apply { writeText("a: 1") }
        fun link(name: String, target: String) = java.nio.file.Files.createSymbolicLink(File(root, name).toPath(), java.nio.file.Path.of(target))
        link("dotenv", ".env")
        link("local.yml", outside.path)
        // To a secret one on the way, to a file not there yet, and to one the commit tells.
        File(root, "plain").writeText("PASSWORD=planted")
        link(".env.local", "plain")
        link("settings", ".env.local")
        link("later.yml", "not-yet.yml")
        link("known.yml", "tracked.txt")
        ProcessBuilder("git", "add", "local.yml", "later.yml", "known.yml").directory(root).start().waitFor()
        map(listOf("dotenv", "local.yml", "settings", "later.yml", "known.yml"), emptyList())
        val recorded = source().record()

        assertEquals("set", recorded.components["file:dotenv"])
        assertEquals("set", recorded.components["file:settings"])
        assertFalse("file:known.yml" in recorded.components)
        assertEquals(null, source().mismatch(recorded))
        outside.writeText("a: 2")
        assertEquals("`local.yml`, which a test reads by its path", source().mismatch(recorded))
        outside.writeText("a: 1")
        File(root, "not-yet.yml").writeText("b: 1")
        assertEquals("`later.yml`, which a test reads by its path", source().mismatch(recorded))
    }

    @Test
    fun `a secret is withheld without a key, and with one compared only by a run that has it`() {
        File(root, ".env").writeText("TOKEN=planted")
        map(listOf(".env"), listOf("API_TOKEN", "URL", "MODE"))
        val environment = mapOf("API_TOKEN" to "planted-token", "URL" to "http://host?token=planted-part", "MODE" to "fast")
        val other = mapOf("API_TOKEN" to "planted-other", "URL" to "http://host?token=planted-part", "MODE" to "fast")

        val notes = mutableListOf<String>()
        val withheld = source(environment).record(notes)
        assertContains(notes.single(), "API_TOKEN")
        assertEquals("set", withheld.components["env:API_TOKEN"])
        assertEquals("set", withheld.components["file:.env"])
        assertEquals(null, source(other).mismatch(withheld))
        assertEquals("the environment variable `API_TOKEN`, which a test reads", source(environment - "API_TOKEN").mismatch(withheld))

        val keyed = source(environment, key = key).record()
        assertEquals(null, source(environment, key = key).mismatch(keyed))
        assertEquals("the environment variable `API_TOKEN`, which a test reads", source(other, key = key).mismatch(keyed))
        assertContains(source(environment).mismatch(keyed).orEmpty(), "is not set here")
        for (record in listOf(withheld, keyed)) assertFalse("planted" in record.toString())
        // Nobody who knows all but the secret can check a guess of it.
        val salt = withheld.salt.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        fun guess(name: String, value: String) = EnvironmentFingerprint.digest(salt, "env:$name", value)
        assertFalse(guess("URL", "http://host?token=planted-part") in withheld.components.values)
        // The same guess does find a value that is no secret.
        assertEquals(guess("MODE", "fast"), withheld.components["env:MODE"])
    }
}
