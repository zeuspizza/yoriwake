package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.DoctorScan
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** Which untracked files the doctor says make a selecting run run everything, in a real repository. */
class DoctorForcingTest {

    @TempDir
    lateinit var root: File

    private val log = "app/run.log"
    private lateinit var head: String

    private fun git(vararg arguments: String): String {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(root).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
        return output.trim()
    }

    private fun write(path: String, text: String = "x") = File(root, path).apply { parentFile.mkdirs() }.writeText(text)

    @BeforeEach
    fun repository() {
        write("app/build.gradle.kts")
        git("init", "-q")
        git("add", "app/build.gradle.kts")
        git("commit", "-q", "-m", "c")
        head = git("rev-parse", "HEAD")
        write(log)
    }

    /** A map recorded at [head] while the log was there, whose one test JVM read [reads]. */
    private fun map(reads: List<String> = emptyList()): File = File(root, ".gradle/map").apply {
        mkdirs()
        fun table(name: String, text: String) = File(this, name).writeText(text)
        table(AgentContract.COVERAGE_FILE, "SUCCESSFUL\t1\tdev.T\tdev.T#t\n")
        table(AgentContract.POSITIONS_FILE, "run/w1\t1\tdev.T#t\n")
        table(AgentContract.FIRST_TOUCH_FILE, "")
        table(AgentContract.NAMED_TOUCH_FILE, "")
        table(AgentContract.MAP_SCHEMA_VERSION_FILE, "${AgentContract.MAP_SCHEMA_VERSION}")
        table(AgentContract.RESOURCE_TOUCH_FILE, "run/w1\t0\trecorded\tsources\n" + reads.joinToString("") { "run/w1\t1\tread\t$it\n" })
        table(AgentContract.CAPTURE_COMMIT_FILE, head)
        table(WorkingTree.SNAPSHOT_FILE, WorkingTree.render(WorkingTree.Snapshot(1, mapOf(log to WorkingTree.Unknown))))
    }

    /** The paths the doctor says force a run, of the untracked [changed]. */
    private fun forcing(
        changed: List<String>,
        settings: Map<String, Any?> = emptyMap(),
        pathIgnore: List<String> = emptyList(),
        unread: String? = null,
        mapDir: File = File(root, "none"),
        compiled: Boolean = true,
    ): List<String> {
        val forced = said(changed, settings, pathIgnore, unread, mapDir, compiled).filter { it.severity == Doctor.Severity.WIDENS }.joinToString { it.sentence }
        // A directory git tracks nothing in is named whole.
        return changed.filter { it in forced || "${it.substringBeforeLast('/')}/**" in forced }
    }

    /** What the doctor says of the untracked [changed], for a task that runs with the modules [present]. */
    private fun said(
        changed: List<String>,
        settings: Map<String, Any?> = emptyMap(),
        pathIgnore: List<String> = emptyList(),
        unread: String? = null,
        mapDir: File = File(root, "none"),
        compiled: Boolean = true,
        host: Doctor.Host = Doctor.Host.GRADLE,
        present: Set<String> = emptySet(),
    ): List<Doctor.Finding> {
        val facts = Doctor.TaskFacts(
            taskPath = ":app:test", captureTask = "test", scopeRefusal = null, testJava = 21,
            framework = Audit.TaskFacts.PLATFORM, parallelism = null, settings = SettingSnapshot(settings),
            scan = DoctorScan.Result(emptyList(), emptyList(), emptyList()), scanFailure = null,
            forcing = Doctor.forcing(root, mapDir, changed, emptyList(), head).first, trackedEdits = 0, forcingFailure = null,
            pathIgnore = PathIgnore.Declaration(pathIgnore, root, emptyList(), emptyList(), emptySet()), pathIgnoreUnread = unread,
            handed = emptySet(), namedInClasses = { emptySet() }, change = head to changed, testsCompiled = compiled,
            host = host, moduleDirs = mapOf("app" to ":app", "lib" to ":lib", "other" to ":other"), presentModules = present,
        )
        return Doctor.task(facts, mapDir).findings.filter { it.token == Doctor.Token.FORCING_PATH.token }
    }

    @Test
    fun `an untracked file of a module the task does not run with is said to count only where the task reaches it`() {
        write("other/build.gradle.kts")
        write("lib/build.gradle.kts")
        git("add", "other/build.gradle.kts", "lib/build.gradle.kts")
        git("commit", "-q", "-m", "more")
        val changed = listOf(log, "lib/notes.txt", "other/data.txt", "other/src/main/data.txt").onEach { write(it) }
        val present = setOf(":app", ":lib")
        fun of(host: Doctor.Host, severity: Doctor.Severity, settings: Map<String, Any?> = emptyMap(), with: Set<String> = present) =
            said(changed, settings, host = host, present = with).filter { it.severity == severity }.joinToString { it.sentence }

        val forced = of(Doctor.Host.GRADLE, Doctor.Severity.WIDENS)
        assertEquals(listOf(true, true, false, false), listOf("run.log", "lib/notes.txt", "other/data.txt", "other/src/**").map { it in forced }, forced)
        val elsewhere = of(Doctor.Host.GRADLE, Doctor.Severity.INFO)
        assertContains(elsewhere, "are untracked or ignored and in modules :app:test does not run with: no change for it, unless")
        assertContains(elsewhere, ":app:yoriwakeExplainTest says what a run does")
        assertEquals(listOf(false, false, true, true), listOf("run.log", "lib/notes.txt", "other/data.txt", "other/src/**").map { it in elsewhere }, elsewhere)

        // Maven keeps a file outside the module's src for every module.
        assertContains(of(Doctor.Host.MAVEN, Doctor.Severity.WIDENS), "other/data.txt")
        val onMaven = of(Doctor.Host.MAVEN, Doctor.Severity.INFO)
        assertContains(onMaven, "other/src/** is untracked or ignored and in a module :app:test does not run with")
        assertContains(onMaven, "mvn package -DskipTests yoriwake:explain says")

        for (all in listOf(
            of(Doctor.Host.GRADLE, Doctor.Severity.WIDENS, mapOf(SettingsCatalog.otherModulesStrict.name to true)),
            of(Doctor.Host.GRADLE, Doctor.Severity.WIDENS, with = emptySet()),
        )) assertContains(all, "other/data.txt")
    }

    @Test
    fun `a file pathIgnore lists forces nothing, and one beside it still does`() {
        write("app/kept.txt")
        val changed = listOf(log, "app/kept.txt")

        assertEquals(changed, forcing(changed))
        assertEquals(listOf("app/kept.txt"), forcing(changed, pathIgnore = listOf("app/*.log")))
    }

    @Test
    fun `an IDE's own files force nothing, nor do those notReadByTests lists`() {
        write("app/.idea/workspace.xml")

        assertEquals(emptyList(), forcing(listOf("app/.idea/workspace.xml")))
        assertEquals(emptyList(), forcing(listOf(log), mapOf(SettingsCatalog.notReadByTests.name to listOf("*.log"))))
    }

    @Test
    fun `with testWrittenPathsUnread on, a file no test read forces nothing, and one a test read does`() {
        val on = mapOf(SettingsCatalog.testWrittenPathsUnread.name to true)

        assertEquals(listOf(log), forcing(listOf(log), mapDir = map()))
        assertEquals(emptyList(), forcing(listOf(log), on, mapDir = map()))
        assertEquals(listOf(log), forcing(listOf(log), on, mapDir = map(reads = listOf(log))))
        assertEquals(listOf(log), forcing(listOf(log), on), "with no map nothing is judged")
    }

    @Test
    fun `before the test classes are compiled a file they may name is still named`() {
        assertEquals(listOf(log), forcing(listOf(log), pathIgnore = listOf("app/*.log"), compiled = false))
    }

    @Test
    fun `where the build's pathIgnore could not be read, each file is still named`() {
        assertEquals(listOf(log), forcing(listOf(log), pathIgnore = listOf("app/*.log"), unread = "git could not list the tracked files"))
    }
}
