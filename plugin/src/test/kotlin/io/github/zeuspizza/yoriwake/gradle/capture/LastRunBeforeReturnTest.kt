package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.change.BuildsAtOnce
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSetFile
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.LastRun
import io.github.zeuspizza.yoriwake.gradle.report.Outcomes
import io.github.zeuspizza.yoriwake.gradle.report.RunHistory
import io.github.zeuspizza.yoriwake.gradle.wiring.declinedLeftAloneMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.develocityRefusalMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.parallelRefusalMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.fullRunMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.ranMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.testWallMarker
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The decode leaves `last-run.json` for every run that executed, wherever it then stops. */
class LastRunBeforeReturnTest {

    @TempDir
    lateinit var dir: File

    private val said = mutableListOf<String>()

    private fun decode(mapDir: File, selecting: Boolean = false, complementing: Boolean = false, isolated: Boolean = false, observing: Boolean = false, unionFilter: String? = null) {
        said.clear()
        DecodeRun(
            taskPath = ":test", patterns = emptyList(), selecting = selecting, observing = observing, asksSelection = selecting,
            complementing = complementing, wholeTask = false, loadedScope = emptyList(), datesTheMap = !selecting, undatedReason = "",
            effectiveScope = null, isolated = isolated, scheduleSet = false, rootDir = dir, mapDir = mapDir, facts = NoClasspath(dir),
            taskArtifacts = { error("no classes here") }, junitXml = null, unionDiscarded = "",
            logger = object : DecodeRun.Log {
                override fun lifecycle(message: String) { said += message }
                override fun warn(message: String) { said += message }
                override fun info(message: String) { said += message }
            },
            mergesDecisions = true, savingsCommand = "the report", unionFilter = unionFilter, host = Doctor.Host.GRADLE, heapSetting = "", firstToAdvise = { false },
        ).run()
    }

    private fun executed(name: String): File = File(dir, "maps/$name").also { mapDir ->
        CoverageDecoder.recordsDir(mapDir).mkdirs()
        BuildsAtOnce.begin(mapDir)
        ranMarker(CoverageDecoder.recordsDir(mapDir)).writeText(ChangeSetFile.process)
    }

    /** [stopsWith] is what the decode says where it returns, so each case is known to stop there. */
    private fun assertLeft(mapDir: File, stopsWith: String, selecting: Boolean = false, complementing: Boolean = false) {
        decode(mapDir, selecting, complementing)
        assertContains(said.joinToString("\n"), stopsWith)
        assertContains(LastRun.fileIn(mapDir).readText(), "\"task\": \":test\"")
    }

    private fun worker(mapDir: File) = File(CoverageDecoder.recordsDir(mapDir), "worker-1").apply { mkdirs() }

    @Test
    fun `whatever makes the decode stop, the run it decodes has its file`() {
        executed("develocity").let { develocityRefusalMarker(CoverageDecoder.recordsDir(it)).writeText("on"); assertLeft(it, "Develocity declined this run") }
        executed("parallel").let { parallelRefusalMarker(CoverageDecoder.recordsDir(it)).writeText("on"); assertLeft(it, "in-JVM parallelism") }
        executed("unconfirmed").let { File(worker(it), AgentContract.PARALLEL_UNCONFIRMED_FILE).writeText("why\n"); assertLeft(it, "so nothing was captured") }
        executed("complement").let { ChangeSetFile.complementRecord(it).writeText("#!commit\tabc\n"); assertLeft(it, "complemented", complementing = true) }
        executed("left-alone").let { declinedLeftAloneMarker(CoverageDecoder.recordsDir(it)).writeText("recorded alone"); assertLeft(it, "recorded alone") }
        executed("narrowed").let { worker(it); assertLeft(it, "selected part of the suite", selecting = true) }
        executed("nothing").let { assertLeft(it, "selected no tests", selecting = true) }
    }

    @Test
    fun `the run is kept for the savings report, not called clean where its start is not known, and a history that cannot be written costs nothing else`() {
        val mapDir = red("kept")
        decode(mapDir)
        val kept = RunHistory.read(RunHistory.dirFor(mapDir), emptyList(), RunHistory.ownerOf(mapDir, dir), since = 0).runs.single()
        assertEquals(null to LastRun.RECORD, kept.clean to kept.kind)
        assertEquals(1 to 2, kept.failed.size to kept.ran.size)

        val beside = beside("kept-beside")
        journal(beside, "ATest", "FAILED")
        decode(beside)
        val overlapped = RunHistory.read(RunHistory.dirFor(beside), emptyList(), RunHistory.ownerOf(beside, dir), since = 0).runs.single()
        assertTrue(overlapped.ran.isEmpty() && overlapped.failed.isEmpty() && !overlapped.whole && !overlapped.heard)

        val blocked = red("blocked")
        RunHistory.dirFor(blocked).apply { parentFile.mkdirs() }.writeText("no directory")
        decode(blocked)
        assertContains(said.joinToString("\n"), "could not keep what this run did")
        assertTrue(LastRun.fileIn(blocked).isFile)
    }

    private fun idOf(test: String) = "[engine:junit-jupiter]/[class:dev.$test]/[method:a()]"

    /** Selected `dev.ATest`, and left out what [leftOut] gives a verdict, each of which takes a second and a half. */
    private fun narrowed(name: String, vararg leftOut: Pair<String, String>, notes: List<String> = emptyList()): File = executed(name).also { mapDir ->
        worker(mapDir)
        journal(mapDir, "ATest", "SUCCESSFUL")
        val rows = leftOut.map { (test, verdict) -> "${idOf(test)}\texcluded\t$verdict" } + "${idOf("ATest")}\tincluded\tREACHES_CHANGE"
        val lines = listOf("${AgentContract.ROWS_NOTE}\t${rows.size}", "${AgentContract.OUTCOME_NOTE}\tnarrowed") + notes
        File(mapDir, "${AgentContract.DECISIONS_FILE}.ATest-1${AgentContract.DECISIONS_PART_SUFFIX}")
            .writeText((lines.map { AgentContract.NOTE_PREFIX + it } + rows).joinToString("") { "$it\n" })
        File(mapDir, AgentContract.COVERAGE_FILE).writeText((leftOut.map { it.first } + "ATest").joinToString("") { "SUCCESSFUL\t1500000000\tdev.A\t${idOf(it)}\n" })
    }

    @Test
    fun `a selecting run says how long the tests it left out take, where all of them are known to be the safe rule's`() {
        fun told(mapDir: File) = decode(mapDir, selecting = true).let { said.filter { "of test time" in it } }

        val line = told(narrowed("narrowed-timed", "BTest" to "SKIPPED", "CTest" to "SKIPPED")).single()
        assertContains(line, "[yoriwake] :test: the 2 tests left out would take about 3 s of test time: an estimate")
        assertContains(line, "The last 30 days: the report")

        val plain = listOf("${AgentContract.PLAIN_LEFT_OUT_NOTE}\t2")
        assertEquals(emptyList(), told(narrowed("narrowed-plain", "BTest" to "SKIPPED", notes = plain)))
        assertEquals(emptyList(), told(narrowed("narrowed-mode", "BTest" to "SKIPPED", "CTest" to "LOOSENED", notes = listOf("${AgentContract.MODE_NOTE}\toptimistic"))))
        assertEquals(emptyList(), told(narrowed("nothing-left-out")))
        val cutShort = narrowed("narrowed-cut-short", "BTest" to "SKIPPED").also { mapDir ->
            val journal = File(CoverageDecoder.recordsDir(mapDir), "${AgentContract.OUTCOMES_DIR}/ATest${AgentContract.JOURNAL_SUFFIX}")
            journal.writeText(journal.readText().lines().filterNot { it == "plan-end" }.joinToString("\n"))
        }
        assertEquals(emptyList(), told(cutShort))
        decode(narrowed("narrowed-filtered", "BTest" to "SKIPPED"), selecting = true, unionFilter = "digest")
        assertContains(said.single { "of test time" in it }, "The build's own filter may have dropped")
        assertEquals(emptyList(), told(narrowed("no-durations", "BTest" to "SKIPPED").also { File(it, AgentContract.COVERAGE_FILE).delete() }))
        val beside = narrowed("narrowed-beside", "BTest" to "SKIPPED").also { ChangeSetFile.overlapped(it).writeText("another-1") }
        assertEquals(emptyList(), told(beside))
    }

    @Test
    fun `a build in which the task did not execute writes none`() {
        val mapDir = executed("up-to-date").also { ranMarker(CoverageDecoder.recordsDir(it)).delete() }
        decode(mapDir)
        assertContains(said.joinToString("\n"), "did no work")
        assertFalse(LastRun.fileIn(mapDir).exists())
        assertEquals(emptyList(), said.filter { "could not" in it })
    }

    /** As where an action of the build's own failed before the tests started: the task began, and marked no run. */
    @Test
    fun `a task that began and ran no test leaves the decision record of the run before`() {
        val mapDir = executed("began").also { ranMarker(CoverageDecoder.recordsDir(it)).delete() }
        val record = File(mapDir, AgentContract.DECISIONS_FILE).apply { writeText("the run before\n") }
        File(mapDir, "${AgentContract.DECISIONS_FILE}.1-a${AgentContract.DECISIONS_PART_SUFFIX}")
            .writeText("${AgentContract.NOTE_PREFIX}${AgentContract.ROWS_NOTE}\t1\ndev.ATest#a\trun\n")

        decode(mapDir)

        assertEquals("the run before\n", record.readText())
    }

    @Test
    fun `what a killed build left makes no file for a later one`() {
        val mapDir = executed("killed").also { ranMarker(CoverageDecoder.recordsDir(it)).writeText("another-1") }
        decode(mapDir, selecting = true)
        assertFalse(LastRun.fileIn(mapDir).exists())
    }

    private fun beside(name: String) = executed(name).also { mapDir ->
        worker(mapDir)
        ChangeSetFile.overlapped(mapDir).writeText("another-1")
        File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("${AgentContract.MAP_SCHEMA_VERSION}\n")
        BuildsAtOnce.ended(mapDir, passed = true)
        // As the other build's own decision to run everything leaves it.
        fullRunMarker(CoverageDecoder.recordsDir(mapDir)).writeText("full")
        File(mapDir, AgentContract.SELECTION_FILE).writeText("a record\n")
    }

    @Test
    fun `a run beside another build's keeps no coverage, whatever the other's files say`() {
        for (selecting in listOf(false, true)) {
            val mapDir = beside("beside-$selecting")
            val start = File(mapDir, SelectionRecord.START_FILE).apply { writeText("a start\n") }
            decode(mapDir, selecting)
            assertEquals(!selecting, start.exists(), "a selecting run leaves no start")
            assertContains(LastRun.fileIn(mapDir).readText(), "\"taskPassed\": false")
            assertContains(said.joinToString("\n"), "another build ran this test task in this checkout at the same time (another-1)")
            assertTrue(File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).isFile, "the map is as it was")
            assertEquals(!selecting, File(mapDir, AgentContract.SELECTION_FILE).exists(), "a selecting run leaves no record")
            assertFalse(BuildsAtOnce.began(mapDir))
        }
    }

    @Test
    fun `a run beside another build's that did not pass leaves no map to select from`() {
        for (selecting in listOf(false, true)) {
            val mapDir = beside("beside-red-$selecting")
            BuildsAtOnce.ended(mapDir, passed = false)
            // The other build named its tests, and so left a map alone; that says nothing of this one's.
            declinedLeftAloneMarker(CoverageDecoder.recordsDir(mapDir)).writeText("recorded alone")
            decode(mapDir, selecting)
            assertContains(said.joinToString("\n"), "the next run runs every test")
            assertFalse(File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).exists())
        }
    }

    @Test
    fun `a run beside another build's says so where the other took its marker and its records`() {
        val mapDir = beside("beside-taken")
        ranMarker(CoverageDecoder.recordsDir(mapDir)).delete()
        worker(mapDir).delete()

        decode(mapDir)

        assertContains(said.joinToString("\n"), "another build ran this test task")
    }

    /** What the test JVM of [build] that ran `dev.<test>` left, whose one test ended [status]; [runner] is empty on the JUnit Platform. */
    private fun journal(mapDir: File, test: String, status: String, build: String = ChangeSetFile.process, runner: String = "") {
        val method = if (runner.isEmpty()) "a()" else "a"
        File(CoverageDecoder.recordsDir(mapDir), "${AgentContract.OUTCOMES_DIR}/$test${AgentContract.JOURNAL_SUFFIX}").apply { parentFile.mkdirs() }.writeText(
            listOf(
                listOf("jvm", "1", build), listOf("plan-start", runner).filter(String::isNotEmpty),
                listOf("start", "1", "test", "[engine:${runner.ifEmpty { "junit-jupiter" }}]/[class:dev.$test]/[method:$method]"),
                listOf("end", "1", status), listOf("plan-end"), listOf("exit", "2"),
            ).joinToString("") { Tsv.join(*it.toTypedArray()) + "\n" },
        )
    }

    /** One of the journals could not be deleted as this run began, as Windows keeps what a test JVM still writes. */
    @Test
    fun `a run beside another build's lists the tests that failed in its own test JVMs, and says that more may have`() {
        for (runner in listOf("", AgentContract.RUNNER_JUNIT4)) {
            val mapDir = beside("beside-journals-$runner")
            journal(mapDir, "LeftTest", "FAILED", runner = runner)
            Outcomes.noteLeft(CoverageDecoder.recordsDir(mapDir))
            journal(mapDir, "ATest", "FAILED", runner = runner)
            journal(mapDir, "BTest", "SUCCESSFUL", runner = runner)
            journal(mapDir, "OtherTest", "FAILED", build = "another-1", runner = runner)
            BuildsAtOnce.ended(mapDir, passed = false)

            decode(mapDir)

            assertContains(said.joinToString("\n"), "the next run runs every test")
            val written = LastRun.fileIn(mapDir).readText()
            assertEquals(listOf("dev.ATest"), Regex("""\[class:([^]]+)]""").findAll(written).map { it.groupValues[1] }.toList(), written)
            assertContains(written, "\"complete\": false")
            assertContains(written, "OtherTest${AgentContract.JOURNAL_SUFFIX} is of another build")
            assertContains(written, "LeftTest${AgentContract.JOURNAL_SUFFIX} is of an earlier run")
        }
    }

    @Test
    fun `an observing run beside another build's claims nothing of what selection would have done`() {
        val mapDir = beside("beside-observing")

        decode(mapDir, observing = true)

        val line = said.single { "observed" in it }
        assertContains(line, "observed nothing, because another build ran this test task in this checkout at the same time (another-1)")
        assertContains(File(mapDir, AgentContract.OBSERVATION_FILE).readText(), "\"outcomesRecorded\": false")
    }

    @Test
    fun `a budgeted recording beside another build's leaves the next pick what the map was recorded with`() {
        val stamp = IsolatedPick.Stamp(2.0, 1.0, 0.0, mapOf("dev.ATest" to 1L)).encode()
        for (passed in listOf(true, false)) {
            val mapDir = beside("beside-budget-$passed")
            BuildsAtOnce.ended(mapDir, passed)
            File(mapDir, IsolatedPick.STAMP_FILE).writeText(stamp)
            for (build in listOf(ChangeSetFile.process, "another-1")) {
                ChangeSetFile.isolatedPick(mapDir, build).writeText(IsolatedPick.Stamp(3.0, 1.0, 0.0, mapOf("dev.BTest" to 1L)).encode())
            }
            testWallMarker(mapDir).writeText("9.0")

            decode(mapDir)

            assertEquals(stamp, File(mapDir, IsolatedPick.STAMP_FILE).readText())
            assertFalse(File(mapDir, IsolatedPick.WALL_FILE).exists(), "the seconds of tests run beside another build")
            assertFalse(ChangeSetFile.isolatedPick(mapDir).exists())
            assertTrue(ChangeSetFile.isolatedPick(mapDir, "another-1").isFile, "the other build's isolated task still reads its own")
        }
    }

    @Test
    fun `a build whose task did not run takes nothing another one left`() {
        val mapDir = beside("up-to-date-beside")
        BuildsAtOnce.end(mapDir)
        val pending = File(mapDir, "environment.pending").apply { writeText("DB\tpg\n") }
        val loaded = File(CoverageDecoder.loadedDir(mapDir).apply { mkdirs() }, "worker-1.txt").apply { writeText("a.B\n") }

        decode(mapDir)

        assertContains(said.joinToString("\n"), "did no work")
        for (file in listOf(pending, loaded, ranMarker(CoverageDecoder.recordsDir(mapDir)), fullRunMarker(CoverageDecoder.recordsDir(mapDir)))) {
            assertTrue(file.exists(), "$file is gone")
        }
    }

    /** A run in which `dev.ATest` failed in the one JVM of its own, and `dev.BTest` passed in another. */
    private fun red(name: String): File = executed(name).also { mapDir ->
        journal(mapDir, "ATest", "FAILED")
        journal(mapDir, "BTest", "SUCCESSFUL")
    }

    @Test
    fun `only a recording that gave test classes a JVM of their own speaks of one that failed there`() {
        fun spoke() = said.any { "dev.ATest failed in a Java process (a test JVM) of its own, as the setting" in it }

        decode(red("isolated"), isolated = true)
        assertTrue(spoke(), said.joinToString("\n"))
        decode(red("picked").also { ChangeSetFile.isolatedPick(it).writeText(IsolatedPick.Stamp(2.0, 1.0, 0.0, mapOf("dev.ATest" to 1L)).encode()) })
        assertTrue(spoke(), said.joinToString("\n"))

        decode(red("shared"))
        assertFalse(spoke())
        decode(red("complement-that-records"), complementing = true, isolated = true)
        assertTrue(spoke(), said.joinToString("\n"))
        decode(red("complement").also { ChangeSetFile.complementRecord(it).writeText("#!commit\tabc\n") }, complementing = true, isolated = true)
        assertFalse(spoke())
        decode(red("selecting"), selecting = true, isolated = true)
        assertFalse(spoke())
        for (refusal in listOf(::parallelRefusalMarker, ::develocityRefusalMarker, ::declinedLeftAloneMarker)) {
            decode(red(refusal.name).also { refusal(CoverageDecoder.recordsDir(it)).writeText("on") }, isolated = true)
            assertFalse(spoke(), refusal.name)
        }
    }

    private class NoClasspath(override val rootDir: File) : ClasspathView {
        override val moduleDirs = emptyMap<String, String>()
        override val buildDirs = emptyMap<String, String>()
        override val dependencyHomes = emptyMap<String, File>()
        override val ownPath = ":"
        override fun classpathFiles() = emptySet<File>()
        override fun testOutputFiles() = emptySet<File>()
        override fun compileTimeFiles() = emptySet<File>()
        override fun declaredModules() = emptySet<String>()
        override fun jacocoVersion(): String? = null
        override fun jacocoSetting() = ""
        override fun testJvm(): Int? = null
        override fun agentCeiling(): String? = null
    }
}
