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
}
