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
