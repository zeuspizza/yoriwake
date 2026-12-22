package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.DoctorScan
import io.github.zeuspizza.yoriwake.gradle.report.lines
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** When `yoriwakeDoctor` offers `testWrittenPathsUnread`: where a selecting run would leave a file out, naming each. */
class DoctorUnreadWritesTest {

    private val none: (Collection<String>) -> Set<String> = { emptySet() }

    private fun git(root: File, vararg arguments: String) {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(root).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
    }

    /** A repository holding [logs] untracked, and beside it a map that saw each and read [reads]. */
    private fun mapped(dir: File, logs: List<String>, reads: List<String> = emptyList()): Pair<File, File> {
        val root = File(dir, "repo").apply { mkdirs() }
        File(root, "build.gradle.kts").writeText("")
        git(root, "init", "-q")
        git(root, "add", ".")
        git(root, "commit", "-q", "-m", "base")
        logs.forEach { File(root, it).apply { parentFile.mkdirs() }.writeText("x") }
        val mapDir = File(dir, "map").apply { mkdirs() }
        fun file(name: String, text: String) = File(mapDir, name).writeText(text)
        file(AgentContract.COVERAGE_FILE, "SUCCESSFUL\t1\tdev.T\tdev.T#t\n")
        file(AgentContract.POSITIONS_FILE, "run/w1\t1\tdev.T#t\n")
        file(AgentContract.FIRST_TOUCH_FILE, "")
        file(AgentContract.NAMED_TOUCH_FILE, "")
        file(AgentContract.MAP_SCHEMA_VERSION_FILE, "${AgentContract.MAP_SCHEMA_VERSION}")
        file(AgentContract.RESOURCE_TOUCH_FILE, "run/w1\t0\trecorded\tsources\n" + reads.joinToString("") { "run/w1\t1\tread\t$it\n" })
        file(AgentContract.CAPTURE_COMMIT_FILE, "HEAD\n")
        file(WorkingTree.SNAPSHOT_FILE, WorkingTree.render(WorkingTree.Snapshot(1, logs.associateWith { WorkingTree.Unknown })))
        return root to mapDir
    }

    private fun facts(root: File, on: Boolean = false, changed: List<String> = emptyList()) = Doctor.TaskFacts(
        taskPath = ":app:test", captureTask = "test", scopeRefusal = null, testJava = 21,
        framework = Audit.TaskFacts.PLATFORM, parallelism = null,
        settings = SettingSnapshot(mapOf(SettingsCatalog.testWrittenPathsUnread.name to on)),
        scan = DoctorScan.Result(emptyList(), emptyList(), emptyList()), scanFailure = null,
        forcing = null, trackedEdits = null, forcingFailure = null,
        pathIgnore = PathIgnore.Declaration(emptyList(), root, emptyList(), emptyList(), emptySet(), PathIgnore.DEFAULTS),
        handed = emptySet(), namedInClasses = none, change = "HEAD" to changed,
    )

    private fun offered(facts: Doctor.TaskFacts, mapDir: File) =
        Doctor.task(facts, mapDir).optIns.filter { "testWrittenPathsUnread" in "${it.line}" }

    @Test
    fun `the setting is offered with its cost and each file it would leave out`(@TempDir dir: File) {
        val (root, mapDir) = mapped(dir, listOf("logs/a.log", "logs/b.log"))

        val offer = offered(facts(root), mapDir).single()

        assertEquals(listOf("logs/a.log", "logs/b.log"), offer.details)
        assertContains(offer.sentence, "testWrittenPathsUnread narrows: an untracked file the recording saw")
        assertEquals("yoriwake { testWrittenPathsUnread = true }  (or -Pyoriwake.testWrittenPathsUnread)", offer.line)
    }

    @Test
    fun `the console names twenty files and counts the rest, and the report holds every one`(@TempDir dir: File) {
        val logs = (10..30).map { "logs/$it.log" }
        val (root, mapDir) = mapped(dir, logs)

        val report = Doctor.task(facts(root), mapDir)
        val console = Doctor.lines(report).joinToString("\n")

        assertEquals(logs, report.optIns.single { "testWrittenPathsUnread" in "${it.line}" }.details)
        assertContains(console, "logs/29.log")
        assertTrue("logs/30.log" !in console, console)
        assertContains(console, "and 1 more, all in doctor.json")
    }

    @Test
    fun `nothing is offered where a run would leave nothing out`(@TempDir dir: File) {
        val (root, mapDir) = mapped(dir, listOf("logs/a.log"))
        val offering = facts(root)
        val cases = mapOf(
            "the setting is on" to facts(root, on = true),
            "the task is declined" to offering.copy(scopeRefusal = ScopeOutcome.NotApplied("no java plugin", ScopeOutcome.NotApplied.Kind.NO_HOST_PLUGIN)),
            "a class names the file" to offering.copy(namedInClasses = { it.toSet() }),
            "the test task declares an input" to offering.copy(taskInputs = listOf("in.txt")),
            "the change set is unread" to offering.copy(change = null),
            "the declaration is unread" to offering.copy(pathIgnore = null, pathIgnoreUnread = "no"),
        )

        assertEquals(1, offered(offering, mapDir).size)
        cases.forEach { (case, of) -> assertEquals(emptyList(), offered(of, mapDir), case) }
        assertEquals(emptyList(), offered(offering, File(dir, "none")), "no map")
        val read = mapped(File(dir, "read"), listOf("logs/a.log"), reads = listOf("logs/a.log"))
        assertEquals(emptyList(), offered(facts(read.first), read.second), "read at capture")
        val clean = mapped(File(dir, "clean"), emptyList())
        assertEquals(emptyList(), offered(facts(clean.first), clean.second), "no such file")
    }
}
