package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.change.BuildsAtOnce
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSetFile
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.change.SelectingStep
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import io.github.zeuspizza.yoriwake.gradle.makeReadable
import io.github.zeuspizza.yoriwake.gradle.makeUnreadable
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.DeselectedXml
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.SettingsTable
import io.github.zeuspizza.yoriwake.gradle.wiring.ranMarker
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A recording that could not be made into a map: what stays of the older one, and what the next run is told. */
class FailedRecordingTest {

    @TempDir
    lateinit var dir: File

    private val mapDir get() = File(dir, "map")
    private val reports get() = File(dir, "reports")
    private val said = mutableListOf<String>()
    private val text get() = said.joinToString("\n")

    private fun map(name: String) = File(mapDir, name)

    /** One test JVM's records, and its list of loaded classes. */
    private fun records(vararg tests: Pair<String, String>, schema: Int = AgentContract.RAW_SCHEMA_VERSION) {
        CoverageDecoder.recordsDir(mapDir).deleteRecursively()
        val worker = File(CoverageDecoder.recordsDir(mapDir), "worker-1").apply { mkdirs() }
        File(worker, AgentContract.INDEX_FILE).writeText(
            tests.withIndex().joinToString("") { (i, test) -> "${i + 1}\t1000000\t0\t${test.second}\t[class:dev.${test.first}]/[method:a()]\n" },
        )
        File(worker, AgentContract.RAW_SCHEMA_VERSION_FILE).writeText("$schema\n")
        File(worker, AgentContract.PLAN_COMPLETE_FILE).createNewFile()
        list.apply { parentFile.mkdirs() }.writeText("dev.ATest\n")
        File(list.path.removeSuffix(".txt") + ".complete").createNewFile()
    }

    private val list get() = File(CoverageDecoder.loadedDir(mapDir), "loaded-1.txt")

    /** A map in which both tests passed, with its digest. */
    private fun olderMap() {
        records("ATest" to "SUCCESSFUL", "BTest" to "SUCCESSFUL")
        CoverageDecoder.decode(mapDir, emptyList(), wholeTask = true, loadedScope = listOf("dev"), captureCommit = "abc", datesTheMap = true)
        // Recorded without coverage, both would run whatever they did.
        map(AgentContract.COVERAGE_FILE).run { writeText(readText().replace("UNKNOWN\t", "SUCCESSFUL\t")) }
        MapProvenance.writeDigest(mapDir)
    }

    private fun report(failed: String? = null, at: Long = STARTED + 1000) {
        reports.mkdirs()
        File(reports, "TEST-a.xml").apply { writeText(
            """<testsuite name="a"><testcase classname="dev.${failed ?: "ATest"}" name="a()">${if (failed == null) "" else "<failure/>"}</testcase></testsuite>""",
        ); setLastModified(at) }
    }

    /** [passed] is what the build tool says of the run, null where it cannot tell; [dated] whether the run may date the map. */
    private fun decode(scheduled: Boolean = false, passed: Boolean? = false, ended: Boolean = true, dated: Boolean = true, reading: () -> Unit = {}, host: Doctor.Host = Doctor.Host.GRADLE, noTestStarted: Boolean = false) {
        said.clear()
        BuildsAtOnce.begin(mapDir)
        if (ended) BuildsAtOnce.ended(mapDir, passed)
        ranMarker(CoverageDecoder.recordsDir(mapDir)).apply { writeText(ChangeSetFile.process); setLastModified(STARTED) }
        DecodeRun(
            taskPath = ":test", patterns = emptyList(), selecting = false, observing = false, asksSelection = false,
            complementing = false, wholeTask = true, loadedScope = listOf("dev"), datesTheMap = dated, undatedReason = "",
            effectiveScope = null, isolated = true, scheduleSet = scheduled, rootDir = dir, mapDir = mapDir, facts = NoClasspath(dir),
            // Asked as the decode begins, before it reads a record.
            taskArtifacts = { reading(); error("no classes here") }, junitXml = reports, unionDiscarded = "",
            logger = object : DecodeRun.Log {
                override fun lifecycle(message: String) { said += message }
                override fun warn(message: String) { said += message }
                override fun info(message: String) = Unit
            },
            savingsCommand = "the report", host = host, heapSetting = "the heap's setting", noTestStarted = { noTestStarted }, firstToAdvise = { false },
        ).run()
    }

    /** As a heap too small for it: the step before the first write fails. */
    private fun decodeWithAnUnreadableList(scheduled: Boolean = false, passed: Boolean? = false) {
        assumeTrue(makeUnreadable(list), "this user reads every file")
        try {
            decode(scheduled, passed)
        } finally {
            if (list.exists()) makeReadable(list)
        }
    }

    private fun outcomes(): Map<String, String> = map(AgentContract.COVERAGE_FILE).readLines()
        .associate { it.substringAfter("[class:dev.").substringBefore(']') to it.substringBefore('\t') }

    /** Every file of the map but the run's own facts and records, by name. */
    private fun files(): Map<String, String> = mapDir.listFiles()!!
        .filter { it.isFile && it.name !in listOf(Audit.TaskFacts.FILE, AgentContract.LAST_RUN_FILE) }.associate { it.name to it.readText() }

    private fun assertEveryTestRunsNext() {
        assertFalse(map(AgentContract.MAP_SCHEMA_VERSION_FILE).exists(), text)
        assertFalse(map(AgentContract.MAP_DIGEST_FILE).exists(), text)
        assertContains(text, "so the next selecting run runs every test")
    }

    @Test
    fun `a recording that fails before it writes leaves the older map, with the test it saw fail marked`() {
        olderMap()
        val before = files()
        records("ATest" to "FAILED", "BTest" to "SUCCESSFUL")
        report()

        decodeWithAnUnreadableList()

        assertContains(text, "could not update the map")
        assertContains(text, "the older map stays, with the 1 test(s) this run saw fail or skip marked to run")
        assertEquals(mapOf("ATest" to "FAILED", "BTest" to "SUCCESSFUL"), outcomes())
        val changed = setOf(AgentContract.COVERAGE_FILE, AgentContract.MAP_DIGEST_FILE)
        assertEquals(before - changed, files() - changed)
        assertEquals("sha256 ${MapProvenance.digest(mapDir)}\n", map(AgentContract.MAP_DIGEST_FILE).readText())
        assertTrue(SettingsTable.hasMap(mapDir))
    }

    @Test
    fun `a failure only the host's report holds is marked in the older map too`() {
        olderMap()
        records("ATest" to "SUCCESSFUL", "BTest" to "SUCCESSFUL")
        report(failed = "BTest")

        decodeWithAnUnreadableList()

        assertEquals(mapOf("ATest" to "SUCCESSFUL", "BTest" to "FAILED"), outcomes())
    }

    @Test
    fun `an older map no test of the failed recording speaks against keeps its digest`() {
        olderMap()
        val before = files()
        records("ATest" to "SUCCESSFUL", "BTest" to "SUCCESSFUL")

        decodeWithAnUnreadableList(passed = true)

        assertEquals(before, files())
        assertContains(text, "so the older map stays as it was")
        assertContains(Audit.TaskFacts.read(mapDir).decodeRefused.orEmpty(), "loaded-1.txt")
    }

    @Test
    fun `without the host's report nobody knows which classes failed, so the older map is not kept`() {
        olderMap()
        records("ATest" to "FAILED", "BTest" to "SUCCESSFUL")

        decodeWithAnUnreadableList()

        assertEveryTestRunsNext()
    }

    /** What `reportDeselected` writes for a class that ran nothing. */
    private fun addedReport() {
        reports.mkdirs()
        File(reports, "TEST-added.xml").writeText(
            """<testsuite name="added"><properties><property name="${DeselectedXml.MARKER}" value="true"/></properties><testcase classname="dev.BTest" name="b()"><skipped/></testcase></testsuite>""",
        )
    }

    @Test
    fun `a report yoriwake added for left-out tests is no account of a red run`() {
        olderMap()
        records("ATest" to "SUCCESSFUL", "BTest" to "SUCCESSFUL")
        addedReport()

        decodeWithAnUnreadableList()

        assertEveryTestRunsNext()
    }

    @Test
    fun `left-out tests added to the host's reports hide no failure`() {
        olderMap()
        records("ATest" to "SUCCESSFUL", "BTest" to "SUCCESSFUL")
        report(failed = "ATest")
        File(reports, "TEST-a.xml").run { writeText(readText().replace("</testsuite>", "<testcase classname=\"dev.ATest\" name=\"left()\"><skipped/></testcase></testsuite>")) }
        addedReport()

        decodeWithAnUnreadableList()

        assertEquals(mapOf("ATest" to "FAILED", "BTest" to "SUCCESSFUL"), outcomes())
    }

    @Test
    fun `an earlier run's report says nothing of the classes that failed in this one`() {
        olderMap()
        records("ATest" to "FAILED", "BTest" to "SUCCESSFUL")
        report(failed = "BTest", at = STARTED - 1000)

        decodeWithAnUnreadableList()

        assertEveryTestRunsNext()
    }

    @Test
    fun `a run that did not pass and shows no failure leaves no older map`() {
        olderMap()
        records("ATest" to "SUCCESSFUL", "BTest" to "SKIPPED")
        report()
        // A failure an earlier run's report holds is none of this run's.
        File(reports, "TEST-old.xml").apply {
            writeText("""<testsuite name="old"><testcase classname="dev.ATest" name="a()"><failure/></testcase></testsuite>""")
            setLastModified(STARTED - 1000)
        }

        decodeWithAnUnreadableList()

        assertEveryTestRunsNext()
    }

    @Test
    fun `where the build tool cannot tell whether tests failed, whole reports without a failure keep the older map`() {
        olderMap()
        val before = files()
        records("ATest" to "SUCCESSFUL", "BTest" to "SUCCESSFUL")
        report()
        decodeWithAnUnreadableList(passed = null)
        assertEquals(before, files())

        // Failsafe's own summary is no test's report.
        File(reports, "TEST-a.xml").delete()
        File(reports, "failsafe-summary.xml").apply { writeText("<failsafe-summary/>"); setLastModified(STARTED + 1000) }
        records("ATest" to "SUCCESSFUL", "BTest" to "SUCCESSFUL")
        decodeWithAnUnreadableList(passed = null)
        assertEveryTestRunsNext()
    }

    @Test
    fun `while the records are read the older map holds the failures already, and the facts say that it stopped`() {
        olderMap()
        records("ATest" to "FAILED", "BTest" to "SUCCESSFUL")
        report()
        Audit.TaskFacts.recordDecodeRefusal(mapDir, "an older error")
        var seen: Pair<String?, String?>? = null

        decode(reading = { seen = outcomes()["ATest"] to Audit.TaskFacts.read(mapDir).decodeRefused })

        assertEquals("FAILED" to Audit.TaskFacts.DECODE_STOPPED, seen)
        assertNull(Audit.TaskFacts.read(mapDir).decodeRefused)
    }

    @Test
    fun `while the records are read there is no older map where a red run left no report to tell its failures by`() {
        for (host in Doctor.Host.entries) {
            olderMap()
            records("ATest" to "SUCCESSFUL", "BTest" to "SUCCESSFUL")
            var seen: Boolean? = null

            decode(host = host, reading = { seen = SettingsTable.currentSchema(mapDir) })

            assertEquals(false, seen, "$host")
            assertTrue(SettingsTable.hasMap(mapDir), "the recording that finished is whole")
            assertNull(Audit.TaskFacts.read(mapDir).decodeRefused)
        }
    }

    @Test
    fun `a red run that started no test leaves the map`() {
        olderMap()
        val before = files()
        CoverageDecoder.recordsDir(mapDir).run { deleteRecursively(); mkdirs() }

        // As Maven tells it, where Surefire found no test to run or could not start its JVM.
        decode(noTestStarted = true)
        assertEquals(before, files())
        // As Gradle does, where an action of the build's own failed before the tests.
        CoverageDecoder.recordsDir(mapDir).run { deleteRecursively(); mkdirs() }
        decode(ended = false)
        assertEquals(before, files())
    }

    @Test
    fun `a run that recorded nothing marks the failures its report holds, or gives the older map up`() {
        olderMap()
        CoverageDecoder.recordsDir(mapDir).run { deleteRecursively(); mkdirs() }
        report(failed = "BTest")
        decode()
        assertContains(text, "stays, with the 1 test(s) this run saw fail or skip marked to run")
        assertEquals("FAILED", outcomes()["BTest"])

        File(reports, "TEST-a.xml").delete()
        decode()
        assertContains(text, "was given up")
        assertFalse(SettingsTable.hasMap(mapDir))
        assertContains(select(), "the map was given up (not every test that failed in a later run could be marked in it)")
    }

    @Test
    fun `a run whose coverage is not kept gives the map up where its failures cannot be marked`() {
        olderMap()
        records("ATest" to "FAILED", "BTest" to "SUCCESSFUL", schema = AgentContract.RAW_SCHEMA_VERSION + 1)
        report()

        decode(dated = false)

        assertContains(text, "could not mark this run's failures")
        assertFalse(SettingsTable.hasMap(mapDir))
    }

    @Test
    fun `a report that cannot be read costs the older map too`() {
        olderMap()
        records("ATest" to "FAILED", "BTest" to "SUCCESSFUL")
        reports.mkdirs()
        File(reports, "TEST-a.xml").apply { writeText("cut off"); setLastModified(STARTED + 1000) }

        decodeWithAnUnreadableList()

        assertEveryTestRunsNext()
    }

    @Test
    fun `failures that cannot be marked cost the older map`() {
        olderMap()
        records("ATest" to "FAILED", "BTest" to "SUCCESSFUL")
        report()
        File(mapDir, ChangeSetFile.overlapped(mapDir).name + ".tmp/in-the-way").mkdirs()

        decodeWithAnUnreadableList()

        assertContains(text, "could not mark this run's failures")
        assertEveryTestRunsNext()
    }

    @Test
    fun `records of another version say nothing of their failures, so the older map is not kept`() {
        olderMap()
        records("ATest" to "FAILED", schema = AgentContract.RAW_SCHEMA_VERSION + 1)
        report()

        decode()

        assertEveryTestRunsNext()
    }

    @Test
    fun `a recording that fails once it writes leaves no map to select with`() {
        olderMap()
        records("ATest" to "SUCCESSFUL", "BTest" to "SUCCESSFUL")
        report()
        File(mapDir, "${AgentContract.FIRST_TOUCH_FILE}.tmp/in-the-way").mkdirs()

        decode(passed = true)

        assertEveryTestRunsNext()
    }

    @Test
    fun `a failed recording does not put off the scheduled full run`() {
        olderMap()
        map(Schedule.COUNT_FILE).writeText("3\n")
        records("ATest" to "SUCCESSFUL", "BTest" to "SUCCESSFUL")

        decodeWithAnUnreadableList(scheduled = true, passed = true)
        assertEquals("4", map(Schedule.COUNT_FILE).readText().trim())

        records("ATest" to "SUCCESSFUL", "BTest" to "SUCCESSFUL")
        decode(scheduled = true, passed = true)
        assertEquals("0", map(Schedule.COUNT_FILE).readText().trim())
    }

    // What the next selecting run says.

    private val refused = mutableListOf<RefusalKind>()

    private fun host() = object : SelectingStep.Host {
        override val name = ":test"
        override val explain = "explain"
        override val fetchMaps = "fetch"
        override fun lifecycle(line: String) { said += line }
        override fun warn(line: String) { said += line }
        override fun refuse(kind: RefusalKind, reason: String) { refused += kind }
        override fun property(name: String, value: String) = Unit
        override fun handOver(compared: Map<String, String>, leftOutUnder: Map<String, String>) = true
        override fun captureNothing() = Unit
        override fun flag(name: String) = "-P$name"
    }

    private fun select(): String {
        said.clear()
        refused.clear()
        SelectingStep.run(
            SelectingStep.Inputs(
                mapDir, dir, paths = listOf("src/main/java/dev/A.java"), against = "HEAD", origin = "test", sourceDirs = listOf("src/main/java"),
                classpathFacts = NoClasspath(dir), notReadByTests = emptyList(), ignore = null, declared = emptyList(), observing = false,
                protections = { PathIgnore.Declaration(emptyList(), dir, emptyList(), emptyList(), emptySet()) },
            ),
            host(),
        )
        return text
    }

    private fun killedDecode() = Audit.TaskFacts.recordDecodeRefusal(mapDir, Audit.TaskFacts.DECODE_STOPPED)

    @Test
    fun `the run after a recording that failed names its error and no reason that follows from it`() {
        records("ATest" to "SUCCESSFUL")
        report()
        File(mapDir, "${AgentContract.FIRST_TOUCH_FILE}.tmp/in-the-way").mkdirs()
        decode()
        val cause = Audit.TaskFacts.read(mapDir).decodeRefused!!

        val output = select()

        assertContains(output, "the last recording did not finish ($cause), so there is no map to select with and every test runs")
        assertContains(output, "The next run that records makes one with its own settings")
        assertFalse("annotations" in output || "digest" in output || "no map was found" in output, output)
        assertEquals(emptyList(), refused, "the test JVM refuses such a map itself")
    }

    @Test
    fun `a recording that failed before there was any map is named too`() {
        records("ATest" to "SUCCESSFUL")
        report()
        decodeWithAnUnreadableList()

        assertFalse(map(AgentContract.COVERAGE_FILE).exists())
        assertContains(select(), "the last recording did not finish (")
    }

    @Test
    fun `a recording that was killed is not explained by the error of one before it`() {
        records("ATest" to "SUCCESSFUL")
        Audit.TaskFacts.recordDecodeRefusal(mapDir, "an older error")
        map(AgentContract.COVERAGE_FILE).writeText("SUCCESSFUL\t1\tdev.A\tt\n")
        killedDecode()

        assertContains(select(), "the last recording did not finish, so there is no map")
    }

    @Test
    fun `with no recording at all the run says that there is no map`() {
        mapDir.mkdirs()

        val output = select()

        assertContains(output, "no map was found at")
        assertFalse("did not finish" in output, output)
    }

    @Test
    fun `a recording that finishes clears the error, and a run that records nothing does not`() {
        records("ATest" to "SUCCESSFUL")
        Audit.TaskFacts.recordDecodeRefusal(mapDir, "an older error")
        File(CoverageDecoder.recordsDir(mapDir), "worker-1").deleteRecursively()
        decode()
        assertEquals("an older error", Audit.TaskFacts.read(mapDir).decodeRefused)

        records("ATest" to "SUCCESSFUL")
        report()
        decode()
        assertNull(Audit.TaskFacts.read(mapDir).decodeRefused, text)
        assertFalse("did not finish" in select(), text)
    }

    @Test
    fun `a run that refuses before its change set is known says that the last recording did not finish`() {
        killedDecode()

        SelectingStep.withoutChangeSet(host(), mapDir, observing = false, against = "main")
        assertContains(said.first(), "the last recording did not finish")
        said.clear()
        SelectingStep.runEverything(host(), mapDir, observing = false, "a reason", "A cause", clears = true, undated = null)
        assertContains(said.first(), "the last recording did not finish")
    }

    @Test
    fun `a heap that ran out is answered with the setting of the build tool it ran in`() {
        val gradle = DecodeRun.heapAdvice(Doctor.Host.GRADLE, "the setting", 512)
        assertContains(gradle, "Gradle had 512 MB of heap: give it -Xmx1024m or more in the setting, then record again")
        assertContains(DecodeRun.heapAdvice(Doctor.Host.GRADLE, "", 989), "give it more than that", message = "-Xmx1g under a collector that leaves a survivor space out")
        val maven = DecodeRun.heapAdvice(Doctor.Host.MAVEN, "the setting", 4096)
        assertContains(maven, "Maven had 4096 MB of heap: give it more than that in the setting")
        assertEquals("", DecodeRun.heapAdvice(Doctor.Host.GRADLE, "the setting", OutOfMemoryError("Metaspace")))
        assertEquals("", DecodeRun.heapAdvice(Doctor.Host.GRADLE, "the setting", java.io.IOException("Java heap space")))
        assertContains(DecodeRun.heapAdvice(Doctor.Host.GRADLE, "the setting", OutOfMemoryError("Java heap space")), "in the setting")
    }

    private companion object {
        /** When the run began, to the second: some file systems keep no more. */
        const val STARTED = 1_700_000_000_000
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
