package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.change.LooseSources
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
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

/** When `yoriwakeDoctor` offers `looseSourcesUnread`: where a tracked file would be left out once it changes, naming each. */
class DoctorLooseSourcesTest {

    private fun git(root: File, vararg arguments: String) {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(root).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
    }

    /** A repository tracking [files], and beside it a map whose one JVM's reads were [recorded]. */
    private fun mapped(dir: File, files: List<String>, recorded: Boolean = true): Pair<File, File> {
        val root = File(dir, "repo").apply { mkdirs() }
        (files + listOf("settings.gradle.kts", "build.gradle.kts")).forEach { File(root, it).apply { parentFile.mkdirs() }.writeText("") }
        git(root, "init", "-q")
        git(root, "add", ".")
        git(root, "commit", "-q", "-m", "base")
        val mapDir = File(dir, "map").apply { mkdirs() }
        fun file(name: String, text: String) = File(mapDir, name).writeText(text)
        file(AgentContract.COVERAGE_FILE, "SUCCESSFUL\t1\tdev.T\tdev.T#t\n")
        file(AgentContract.POSITIONS_FILE, "run/w1\t1\tdev.T#t\n")
        file(AgentContract.FIRST_TOUCH_FILE, "")
        file(AgentContract.NAMED_TOUCH_FILE, "")
        file(AgentContract.MAP_SCHEMA_VERSION_FILE, "${AgentContract.MAP_SCHEMA_VERSION}")
        file(AgentContract.RESOURCE_TOUCH_FILE, if (recorded) "run/w1\t0\trecorded\tsources\n" else "")
        return root to mapDir
    }

    private fun facts(root: File, tracked: List<String>, on: Boolean = false) = Doctor.TaskFacts(
        taskPath = ":app:test", captureTask = "test", scopeRefusal = null, testJava = 21,
        framework = Audit.TaskFacts.PLATFORM, parallelism = null,
        settings = SettingSnapshot(mapOf(SettingsCatalog.looseSourcesUnread.name to on)),
        scan = DoctorScan.Result(emptyList(), emptyList(), emptyList()), scanFailure = null,
        forcing = null, trackedEdits = null, forcingFailure = null,
        pathIgnore = PathIgnore.Declaration(emptyList(), root, emptyList(), emptyList(), emptySet(), PathIgnore.DEFAULTS),
        handed = emptySet(), namedInClasses = { emptySet() },
        looseSources = LooseSources(emptyList(), mapOf("" to ":"), mapOf(":" to "build.gradle.kts")), trackedSources = tracked,
    )

    private fun offered(facts: Doctor.TaskFacts, mapDir: File) =
        Doctor.task(facts, mapDir).optIns.filter { "looseSourcesUnread" in "${it.line}" }

    @Test
    fun `the setting is offered with its cost and each tracked file it would leave out, changed or not`(@TempDir dir: File) {
        val scripts = listOf(".jbang/A.java", ".jbang/B.java")
        val (root, mapDir) = mapped(dir, scripts)

        val offer = offered(facts(root, scripts), mapDir).single()

        assertEquals(scripts, offer.details)
        assertContains(offer.sentence, "looseSourcesUnread narrows: a tracked source file in no source set")
        assertEquals("yoriwake { looseSourcesUnread = true }  (or -Pyoriwake.looseSourcesUnread)", offer.line)
    }

    @Test
    fun `the console names twenty files and counts the rest, and the report holds every one`(@TempDir dir: File) {
        val scripts = (10..30).map { ".jbang/S$it.java" }
        val (root, mapDir) = mapped(dir, scripts)

        val report = Doctor.task(facts(root, scripts), mapDir)
        val console = Doctor.lines(report).joinToString("\n")

        assertEquals(scripts, report.optIns.single { "looseSourcesUnread" in "${it.line}" }.details)
        assertContains(console, "S29.java")
        assertTrue("S30.java" !in console, console)
        assertContains(console, "and 1 more, all in doctor.json")
    }

    @Test
    fun `nothing is offered where a run would leave nothing out`(@TempDir dir: File) {
        val scripts = listOf(".jbang/A.java")
        val (root, mapDir) = mapped(dir, scripts)
        val offering = facts(root, scripts)
        val cases = mapOf(
            "the setting is on" to facts(root, scripts, on = true),
            "the task is declined" to offering.copy(scopeRefusal = ScopeOutcome.NotApplied("no java plugin", ScopeOutcome.NotApplied.Kind.NO_HOST_PLUGIN)),
            "a class names the file" to offering.copy(namedInClasses = { it.toSet() }),
            "the test task declares an input" to offering.copy(taskInputs = listOf("in.txt")),
            "the task runs JVMs the agent cannot see" to offering.copy(unobservedJvms = { true }),
            "the source directories are unknown" to offering.copy(looseSources = null),
            "no such file" to offering.copy(trackedSources = emptyList()),
            "the declaration is unread" to offering.copy(pathIgnore = null, pathIgnoreUnread = "no"),
        )

        assertEquals(1, offered(offering, mapDir).size)
        cases.forEach { (case, of) -> assertEquals(emptyList(), offered(of, mapDir), case) }
        assertEquals(emptyList(), offered(offering, File(dir, "none")), "no map")
        val unrecorded = mapped(File(dir, "unrecorded"), scripts, recorded = false)
        assertEquals(emptyList(), offered(facts(unrecorded.first, scripts), unrecorded.second), "a JVM's reads went unrecorded")
        File(root, "build.gradle.kts").writeText("file(\".jbang\")")
        assertEquals(emptyList(), offered(offering, mapDir), "a script names the directory")
    }
}
