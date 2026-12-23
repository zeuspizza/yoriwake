package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.capture.TestInputs.Verdict
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

/**
 * The test-input record: what a capture records of what the test task runs its tests with, and
 * whether a selecting run's is the same. A difference names the component and never its value; a
 * record that cannot be read is unrecorded.
 */
class TestInputsTest {

    @TempDir
    lateinit var dir: File

    private val mapDir by lazy { File(dir, "map").apply { mkdirs() } }

    private fun rules(root: String = "/work/checkout") = EnvironmentFingerprint.Rules(emptyList(), emptyList(), root, "/home/ci/.gradle", "/home/ci")

    private fun view(vararg changed: Pair<String, String>, root: String = "/work/checkout") = TestInputs.View(
        sortedMapOf(
            "gradle.version" to "9.5.1",
            "property:filter.includePatterns" to "[]",
            "setting:workingDir" to "app",
            "file:app/fixtures/a.txt" to "3f2a",
            "files-outside-root" to "[/home/ci/.gradle/caches/x/tool-1.0.jar]",
            "jvm-args" to "-ea\u0000-javaagent:$root/agents/probe.jar",
        ) + changed,
        plain = setOf("gradle.version"),
    )

    /** A map whose one JVM ran a test and was recorded under [recorded]. */
    private fun recordedUnder(recorded: TestInputs.View, rules: EnvironmentFingerprint.Rules = rules()) {
        File(mapDir, AgentContract.POSITIONS_FILE).writeText(Tsv.join("run/worker-1", "1", "[engine:junit-jupiter]/[class:A]") + "\n")
        TestInputs.writePending(mapDir, recorded, rules)
        TestInputs.write(mapDir, retained = emptyList(), decodedJvms = listOf("run/worker-1"), pending = TestInputs.readPending(mapDir))
    }

    private fun mapFiles() = mapDir.walk().filter(File::isFile).joinToString("\n") { it.name + ":\n" + it.readText() }

    @Test
    fun `the same inputs match`() {
        recordedUnder(view())
        assertEquals(Verdict.Matches, TestInputs.check(mapDir, view(), rules()))
    }

    @Test
    fun `a changed value, a new component, a file's content and the tool's version each name the component`() {
        recordedUnder(view())
        val cases = mapOf(
            "property:filter.includePatterns" to view("property:filter.includePatterns" to "[*Slow*]"),
            "property:maxRetries" to view("property:maxRetries" to "2"),
            "file:app/fixtures/a.txt" to view("file:app/fixtures/a.txt" to "77aa"),
            "gradle.version" to view("gradle.version" to "9.6.0"),
        )
        cases.forEach { (component, now) -> assertEquals(Verdict.Changed(component), TestInputs.check(mapDir, now, rules()), component) }
    }

    @Test
    fun `values are kept as digests, versions as they are`() {
        recordedUnder(view("env:SECRET" to "hunter2"))
        val files = mapFiles()
        assertFalse("hunter2" in files, files)
        assertFalse("tool-1.0.jar" in files, files)
        assertContains(files, "9.5.1")
    }

    @Test
    fun `a map without the record, or a JVM without a row, is unrecorded`() {
        File(mapDir, AgentContract.POSITIONS_FILE).writeText(Tsv.join("run/worker-1", "1", "A") + "\n")
        assertIs<Verdict.Unrecorded>(TestInputs.check(mapDir, view(), rules()))

        recordedUnder(view())
        File(mapDir, AgentContract.POSITIONS_FILE).appendText(Tsv.join("run/worker-2", "1", "B") + "\n")
        assertIs<Verdict.Unrecorded>(TestInputs.check(mapDir, view(), rules()))
    }

    @Test
    fun `a capture with no record leaves its JVMs without one`() {
        recordedUnder(view())
        TestInputs.write(mapDir, retained = emptyList(), decodedJvms = listOf("run/worker-1"), pending = null)
        assertIs<Verdict.Unrecorded>(TestInputs.check(mapDir, view(), rules()))
    }

    @Test
    fun `two checkouts of one commit match, the checkout and the homes replaced`() {
        recordedUnder(view(root = "/work/checkout"), rules("/work/checkout"))
        assertEquals(Verdict.Matches, TestInputs.check(mapDir, view(root = "/tmp/other"), rules("/tmp/other")))
    }

    @Test
    fun `system properties carrying the build JVM's OS version match on another kernel`() {
        fun onKernel(osVersion: String) =
            EnvironmentFingerprint.Rules(emptyList(), emptyList(), "/work/checkout", "/home/ci/.gradle", "/home/ci", osVersion)
        recordedUnder(view("system-properties" to "agent=Tool (Linux 7.0.0-1018-aws)"), onKernel("7.0.0-1018-aws"))
        val now = view("system-properties" to "agent=Tool (Linux 7.0.0-1020-azure)")
        assertEquals(Verdict.Matches, TestInputs.check(mapDir, now, onKernel("7.0.0-1020-azure")))
    }

    private val key = "0123456789abcdef0123456789abcdef"

    private fun secretRules(vararg listed: String) =
        EnvironmentFingerprint.Rules(emptyList(), emptyList(), "/work/checkout", "/home/ci/.gradle", "/home/ci", secretNames = listed.toList())

    private fun withProperties(vararg properties: String): TestInputs.View {
        val joined = NamedText.ofArguments(properties.map { "-D$it" })
        return view("system-properties" to joined.text).copy(named = mapOf("system-properties" to joined.spans))
    }

    private fun recordedUnderKey(recorded: TestInputs.View, rules: EnvironmentFingerprint.Rules, key: String?) {
        File(mapDir, AgentContract.POSITIONS_FILE).writeText(Tsv.join("run/worker-1", "1", "A") + "\n")
        TestInputs.writePending(mapDir, recorded, rules, rules.protection(key))
        TestInputs.write(mapDir, emptyList(), listOf("run/worker-1"), TestInputs.readPending(mapDir))
    }

    @Test
    fun `a secret among the joined properties is a component of its own, and both sides still compare`() {
        recordedUnderKey(withProperties("a=1", "db.password=x", "z=2"), secretRules(), key)
        assertContains(mapFiles(), "secret:system-properties/db.password\thmac:")

        fun check(vararg properties: String, reader: String? = key) = TestInputs.check(mapDir, withProperties(*properties), secretRules(), reader)
        assertEquals(Verdict.Matches, check("a=1", "db.password=x", "z=2"))
        assertEquals(Verdict.Changed("secret:system-properties/db.password"), check("a=1", "db.password=y", "z=2"))
        assertEquals(Verdict.Changed("system-properties"), check("a=9", "db.password=x", "z=2"))
        assertIs<Verdict.Changed>(check("a=1", "z=2"))
        assertIs<Verdict.Uncomparable>(check("a=1", "db.password=x", "z=2", reader = null))
        // A difference beside it is the answer, wherever it stands.
        assertEquals(Verdict.Changed("system-properties"), check("a=9", "db.password=x", "z=2", reader = null))
    }

    @Test
    fun `a map whose joined digest holds the secret is compared as it was written`() {
        recordedUnderKey(withProperties("a=1", "db.password=x"), secretRules(), null)
        for (rules in listOf(secretRules(), secretRules("db.password"))) for (reader in listOf(null, key)) {
            assertEquals(Verdict.Matches, TestInputs.check(mapDir, withProperties("a=1", "db.password=x"), rules, reader))
            assertEquals(Verdict.Changed("system-properties"), TestInputs.check(mapDir, withProperties("a=1", "db.password=y"), rules, reader))
        }
    }

    @Test
    fun `a withheld secret's change is no difference, and its removal is one`() {
        recordedUnderKey(withProperties("a=1", "db.password=x"), secretRules("db.password"), null)
        fun check(vararg properties: String) = TestInputs.check(mapDir, withProperties(*properties), secretRules("db.password"), null)
        assertEquals(Verdict.Matches, check("a=1", "db.password=y"))
        assertIs<Verdict.Changed>(check("a=1", "db.password="))
        assertIs<Verdict.Changed>(check("a=1"))
    }

    @Test
    fun `an environment file a test read counts as moved without the key it was recorded under`() {
        val root = File(dir, "root").apply { mkdirs() }
        val file = File(root, ".env").apply { writeText("TOKEN=x") }
        File(mapDir, AgentContract.POSITIONS_FILE).writeText(Tsv.join("w", "1", "A") + "\n")
        ProcessBuilder("git", "init", "-q").directory(root).start().waitFor()
        val touches = listOf(Tsv.join("w", "1", AgentContract.RESOURCE_READ, ".env"))
        val salt = EnvironmentFingerprint.saltOf(mapDir)
        val pending = TestInputs.compute(view(), salt, secretRules(), secretRules().protection(key))
        TestInputs.write(
            mapDir, emptyList(), listOf("w"),
            TestInputs.withBuiltReads(mapDir, pending, touches, root, emptyList(), secretRules().protection(key)),
        )
        assertEquals(mapOf(".env" to false), TestInputs.builtReads(mapDir, root, key))
        assertEquals(mapOf(".env" to true), TestInputs.builtReads(mapDir, root, null))
        file.writeText("TOKEN=y")
        assertEquals(mapOf(".env" to true), TestInputs.builtReads(mapDir, root, key))
    }

    private fun git(root: File, vararg arguments: String) = assertEquals(
        0, ProcessBuilder(listOf("git", "-c", "user.email=t@example.com", "-c", "user.name=t") + arguments).directory(root)
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor(), arguments.joinToString(" "),
    )

    /** `docs/expected.txt` and `docs/größe.txt`, tracked, checked out with `\r\n` when [crlf]; `built.txt` is not tracked. */
    private fun checkout(name: String, crlf: Boolean): File = File(dir, name).apply {
        val ending = if (crlf) "\r\n" else "\n"
        File(this, "docs").mkdirs()
        git(this, "init", "-q")
        git(this, "config", "core.autocrlf", "$crlf")
        listOf("docs/expected.txt", "docs/größe.txt").forEach { File(this, it).writeText("one$ending") }
        git(this, "add", ".")
        File(this, "built.txt").writeText("built\n")
    }

    private fun touch(path: String, jvm: String = "w", kind: String = AgentContract.RESOURCE_READ) = Tsv.join(jvm, "1", kind, path)

    private val recordedReads = touch(AgentContract.RESOURCE_RECORDED_SOURCES, kind = AgentContract.RESOURCE_RECORDED)

    /** A map of JVM `w`, recorded in [root] with these [touches], under `lineEndingsStrict` unless [strict] is false. */
    private fun recordedIn(root: File?, vararg touches: String, strict: Boolean = true) {
        File(mapDir, AgentContract.POSITIONS_FILE).writeText(Tsv.join("w", "1", "A") + "\n")
        TestInputs.writePending(mapDir, view(), rules(), trackedReads = strict)
        val pending = checkNotNull(TestInputs.readPending(mapDir))
        TestInputs.write(
            mapDir, emptyList(), listOf("w"),
            TestInputs.withBuiltReads(mapDir, pending, touches.toList(), root, emptyList(), jvms = listOf("w")),
        )
    }

    @Test
    fun `a tracked file a test read differs in a checkout with other line endings, whatever its name`() {
        recordedIn(checkout("here", crlf = true), recordedReads, touch("docs/expected.txt"), touch("docs/größe.txt"), touch("built.txt"))

        val there = checkNotNull(TestInputs.trackedReads(mapDir, checkout("there", crlf = false)))
        assertEquals(setOf("docs/expected.txt", "docs/größe.txt"), there.read)
        assertEquals(emptySet(), there.converted)
        assertEquals(emptySet(), checkNotNull(TestInputs.trackedReads(mapDir, File(dir, "here"))).read)
        assertEquals(Verdict.Matches, TestInputs.check(mapDir, view(), rules()))
        assertEquals(setOf("built.txt"), TestInputs.builtReads(mapDir, File(dir, "here"))?.keys)
    }

    @Test
    fun `a tracked file whose name is secret is kept by its line endings alone, and still differs by them`() {
        fun environmentFile(name: String, crlf: Boolean) = checkout(name, crlf).also { root ->
            File(root, ".env.test").writeText("PASSWORD=hunter2" + if (crlf) "\r\n" else "\n")
            git(root, "add", ".env.test")
        }
        val here = environmentFile("here", crlf = true)
        recordedIn(here, recordedReads, touch(".env.test"))

        assertContains(mapFiles(), "tracked:.env.test\tendings:1/1")
        assertEquals(emptySet(), checkNotNull(TestInputs.trackedReads(mapDir, here)).read)
        assertEquals(setOf(".env.test"), checkNotNull(TestInputs.trackedReads(mapDir, environmentFile("there", crlf = false))).read)
    }

    @Test
    fun `a test JVM that may have read every file differs where the checkouts convert other files`() {
        // One read of every file, and one JVM whose reads were not recorded.
        for (touches in listOf(arrayOf(recordedReads, touch(AgentContract.FIRST_TOUCH_ANY)), emptyArray())) {
            recordedIn(checkout("here", crlf = true), *touches)

            val there = checkNotNull(TestInputs.trackedReads(mapDir, checkout("there", crlf = false)))
            assertEquals(setOf("docs/expected.txt", "docs/größe.txt"), there.converted)
            assertEquals(emptySet(), checkNotNull(TestInputs.trackedReads(mapDir, File(dir, "here"))).converted)
            listOf("here", "there").forEach { File(dir, it).deleteRecursively() }
        }
    }

    @Test
    fun `no part of a listing is longer than a command line may be, and none is left out`() {
        val paths = (1..2000).map { "services/billing/src/test/resources/golden/case-$it/expected.json" }
        val parts = TestInputs.commandLines(paths)
        assertEquals(paths, parts.flatten())
        assertEquals(emptyList(), parts.filter { part -> part.sumOf { it.length + 5 } > 32_000 })
        assertEquals(emptyList(), TestInputs.commandLines(emptyList()))
    }

    @Test
    fun `a map recorded without the setting, or where git or the root was unknown, holds no tracked read to compare`() {
        val root = checkout("here", crlf = false)
        recordedIn(root, recordedReads, touch("docs/expected.txt"), strict = false)
        assertEquals(null, TestInputs.trackedReads(mapDir, root))
        assertFalse(TestInputs.TRACKED_READ in mapFiles())

        recordedIn(null, recordedReads, touch("docs/expected.txt"))
        assertEquals(null, TestInputs.trackedReads(mapDir, root))
        recordedIn(File(dir, "no-checkout").apply { mkdirs() }, recordedReads, touch("docs/expected.txt"))
        assertEquals(null, TestInputs.trackedReads(mapDir, root))
        recordedIn(root, recordedReads)
        assertEquals(emptySet(), checkNotNull(TestInputs.trackedReads(mapDir, root)).read)
    }

    @Test
    fun `the files Surefire hands its test JVM, all system properties in one, are no file a test read`() {
        val root = File(dir, "root").apply { mkdirs() }
        ProcessBuilder("git", "init", "-q").directory(root).start().waitFor()
        val handed = listOf(
            "surefire_0-20261222100330818_2tmp", "surefire-20261222100330818_1tmp", "surefirebooter-20261222100330818_3.jar",
            "surefire_08153tmp", "surefire4711tmp", "surefirebooter4711.jar",
        ).map { "target/surefire/$it" }
        val own = listOf("target/surefire.properties", "target/surefire-data/1.json")
        (handed + own).forEach { File(root, it).apply { parentFile.mkdirs() }.writeText("gpg.passphrase=x") }

        val touches = (handed + own).map { Tsv.join("w", "1", AgentContract.RESOURCE_READ, it) }
        val recorded = TestInputs.withBuiltReads(mapDir, emptyMap(), touches, root, emptyList())
        assertEquals(own.toSet(), recorded.keys.filter { it.startsWith(TestInputs.BUILT_READ) }.map { it.removePrefix(TestInputs.BUILT_READ) }.toSet())
    }
}
