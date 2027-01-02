package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.DoctorReplay
import io.github.zeuspizza.yoriwake.gradle.report.Json
import io.github.zeuspizza.yoriwake.gradle.tasks.ReplayTask
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The doctor's recommendation from a replay's settings table, over tables written as the replay writes them. */
class DoctorReplayTest {

    private val version = "0.9.0"
    private val last = "c".repeat(40)

    private fun row(
        name: String,
        missed: Int,
        atRisk: Int,
        testsRun: Int? = 100,
        share: Double? = 0.5,
        recordingCost: String = "no recording of its own",
    ) = """{"name":"$name","decision":"walk/$name","missed":$missed,"inducedAtRisk":$atRisk,"possibleMisses":0,""" +
        """"judgedCommits":10,"testsRunMedian":${testsRun ?: "null"},"shareMedian":${share ?: "null"},"forcedCommits":0,""" +
        """"recordingCost":"$recordingCost","notJudgedCommits":{},"notes":[]}"""

    private fun combined(name: String, settings: List<String>, row: String?, absent: String? = null): String {
        val names = settings.joinToString(",") { "\"$it\"" }
        if (row == null) return """{"name":"$name","settings":[$names],"absent":"$absent"}"""
        return row.dropLast(1).replaceFirst(Regex("\"name\":\"[^\"]*\""), "\"name\":\"$name\"") + ""","settings":[$names]}"""
    }

    private fun table(
        dir: File,
        rows: List<String>,
        combined: List<String>,
        pluginVersion: String = version,
        commits: Int = 10,
    ): File {
        val json = """{"version":1,"key":{"rootCommit":"r","chainFirst":"f","chainLast":"$last","commits":$commits,""" +
            """"pluginVersion":"$pluginVersion","settings":[]},"judgedCommits":$commits,""" +
            """"settings":{"rows":[${rows.joinToString(",")}],"combined":[${combined.joinToString(",")}],"notJudged":[],""" +
            """"statement":"A setting with 0 missed failures on these commits has not been shown safe."},"conditions":{}}"""
        File(dir, "replay.json").writeText(json)
        return dir
    }

    private val catalog = SettingsCatalog.replaySettings(
        SettingsCatalog.BuildFacts(plainJUnit4 = false, isolated = false, alreadyOn = emptySet()),
    )

    private fun read(dir: File, inHistory: Boolean = true, version: String = this.version) =
        DoctorReplay.read(dir, version, { inHistory }, catalog, defaultOutput = true)

    private fun DoctorReplay.Section.text() = DoctorReplay.lines(this, "java -jar yoriwake-mcp.jar doctor --interactive doctor.json").joinToString("\n")

    private val rowA = combined(
        "A", listOf("narrowDependencies", "narrowLineOnlyChanges"), row("x", 0, 3, testsRun = 40, share = 0.2),
    )

    @Test
    fun `row A's settings are recommended in the opt-ins block, each cost before its line, with 0 of m`(@TempDir dir: File) {
        table(
            dir,
            listOf(row("default", 0, 3, testsRun = 120, share = 0.6), row("narrowDependencies", 0, 3), row("narrowLineOnlyChanges", 0, 3)),
            listOf(rowA, combined("B", emptyList(), null, "no recording-time setting missed none of the failures at risk")),
        )

        val section = read(dir)

        assertEquals(DoctorReplay.State.RECOMMENDED, section.state)
        assertEquals(
            listOf("yoriwake { narrowDependencies = true }", "yoriwake { narrowLineOnlyChanges = true }"),
            section.recommended.map { it.line },
        )
        assertTrue(section.recommended.all { it.severity == Doctor.Severity.NARROWS && it.sentence.contains(" narrows: ") })
        val text = section.text()
        assertContains(text, "measured on 10 commits up to ${last.take(12)}")
        assertContains(text, "missed 0 of 3 failures")
        assertContains(text, "against the default's a median 120 tests per commit (60.0% of the suite)")
        val cost = text.indexOf("narrowDependencies narrows: ")
        assertTrue(cost in 0 until text.indexOf("if you accept that: yoriwake { narrowDependencies = true }"), text)
        assertTrue(section.questions.isEmpty())
        assertFalse("doctor --interactive" in text, "a wizard offered with no question")
    }

    @Test
    fun `a table whose failures at risk are 0 recommends nothing, even with a row A`(@TempDir dir: File) {
        table(dir, listOf(row("default", 0, 0), row("narrowDependencies", 0, 0)), listOf(combined("A", listOf("narrowDependencies"), row("x", 0, 0))))

        val section = read(dir)

        assertEquals(DoctorReplay.State.CANNOT_TELL, section.state)
        assertTrue(section.recommended.isEmpty())
        assertTrue(section.questions.isEmpty())
        assertContains(section.text(), "no replayed commit broke a test, so the replay cannot tell whether a setting misses")
    }

    @Test
    fun `a row A whose own failures at risk are 0 recommends nothing, whatever the default row says`(@TempDir dir: File) {
        table(dir, listOf(row("default", 0, 2)), listOf(combined("A", listOf("narrowDependencies"), row("x", 0, 0))))

        assertEquals(DoctorReplay.State.CANNOT_TELL, read(dir).state)
    }

    @Test
    fun `a table from another plugin version, or off HEAD's history, is stale and recommends nothing`(@TempDir dir: File) {
        table(dir, listOf(row("default", 0, 3), row("narrowDependencies", 0, 3)), listOf(combined("A", listOf("narrowDependencies"), row("x", 0, 3))))

        val other = read(dir, version = "0.10.0")
        val offHistory = read(dir, inHistory = false)

        for (section in listOf(other, offHistory)) {
            assertEquals(DoctorReplay.State.STALE, section.state)
            assertTrue(section.recommended.isEmpty())
            assertContains(section.text(), DoctorReplay.COMMAND)
        }
        assertContains(other.text(), "it ran plugin 0.9.0, and this build applies 0.10.0")
        assertContains(offHistory.text(), "is not in HEAD's history")
    }

    @Test
    fun `without a row A the single rows that missed none are listed, and no set is recommended`(@TempDir dir: File) {
        table(
            dir,
            listOf(row("default", 0, 3), row("narrowDependencies", 1, 3), row("isolatedCapture", 0, 3, recordingCost = "1.8x the default's recording")),
            listOf(combined("A", emptyList(), null, "no selection-time setting missed none of the failures at risk")),
        )

        val section = read(dir)

        assertEquals(DoctorReplay.State.NO_SET, section.state)
        assertTrue(section.recommended.isEmpty())
        val text = section.text()
        assertContains(text, "no set of settings is recommended: no selection-time setting missed none")
        assertContains(text, "isolatedCapture alone missed 0 of 3")
        assertFalse("narrowDependencies alone" in text, text)
        assertFalse("if you accept that" in text, text)
    }

    @Test
    fun `a row A that missed a failure recommends nothing`(@TempDir dir: File) {
        table(dir, listOf(row("default", 0, 3), row("narrowDependencies", 0, 3)), listOf(combined("A", listOf("narrowDependencies"), row("x", 1, 3))))

        val section = read(dir)

        assertEquals(DoctorReplay.State.NO_SET, section.state)
        assertContains(section.text(), "together missed 1 of 3 failures")
        assertContains(section.text(), "narrowDependencies alone missed 0 of 3")
    }

    @Test
    fun `optimistic mode is only ever a question, with its count and both answers' lines`(@TempDir dir: File) {
        table(
            dir,
            listOf(row("default", 0, 3, testsRun = 90), row("optimistic", 1, 3, testsRun = 60), row("narrowDependencies", 0, 3), row("narrowLineOnlyChanges", 0, 3)),
            listOf(rowA),
        )

        val section = read(dir)

        val question = section.questions.single()
        assertContains(question.question, "would you accept 1 missed of 3 failures for 33.3% fewer tests?")
        assertEquals(listOf("-Pyoriwake.mode=optimistic  (beside -Pyoriwake.select, on the selecting job)"), question.yes)
        assertEquals(emptyList(), question.no)
        assertTrue(section.recommended.none { "mode" in it.line.orEmpty() })
        val text = section.text()
        assertEquals(1, Regex("mode=optimistic").findAll(text).count(), text)
        assertContains(text, "To answer them one at a time: java -jar yoriwake-mcp.jar doctor --interactive")
    }

    @Test
    fun `optimistic mode that ran no fewer tests than the default is not asked`(@TempDir dir: File) {
        table(dir, listOf(row("default", 0, 3, testsRun = 90), row("optimistic", 0, 3, testsRun = 90)), listOf(rowA))

        assertTrue(read(dir).questions.isEmpty())
    }

    @Test
    fun `row B is asked with the recording setting's line for yes and nothing beyond row A's for no`(@TempDir dir: File) {
        val b = combined(
            "B", listOf("narrowDependencies", "narrowLineOnlyChanges", "isolatedCaptureBudget=2x"),
            row("x", 0, 3, testsRun = 25, recordingCost = "1.4x the default's recording"),
        )
        table(dir, listOf(row("default", 0, 3), row("narrowDependencies", 0, 3), row("narrowLineOnlyChanges", 0, 3)), listOf(rowA, b))

        val question = read(dir).questions.single()

        assertEquals(Doctor.Token.REPLAY_RECORDING.token, question.token)
        assertContains(question.question, "row B adds isolatedCaptureBudget=2x: a median 15 fewer tests per commit")
        assertContains(question.question, "recording at 1.4x the default's recording")
        assertContains(question.question, "lower bound")
        assertEquals(listOf("-Pyoriwake.isolatedCaptureBudget=2x  (on the recording job)"), question.yes)
        assertEquals(emptyList(), question.no)
    }

    @Test
    fun `where row B adds isolatedCapture, the question says how yoriwake-action records nightly`(@TempDir dir: File) {
        val ci = listOf(Doctor.CiFile(".github/workflows/ci.yml", github = true, runsBuild = false, cachesMap = true, viaAction = true))
        for ((setting, offered) in listOf("isolatedCapture" to true, "isolatedCaptureBudget=2x" to false)) {
            val b = combined("B", listOf("narrowDependencies", "narrowLineOnlyChanges", setting), row("x", 0, 3, testsRun = 20))
            table(dir, listOf(row("default", 0, 3), row("narrowDependencies", 0, 3), row("narrowLineOnlyChanges", 0, 3)), listOf(rowA, b))
            val lines = DoctorReplay.lines(read(dir), wizard = null, ci = ci).joinToString("\n")
            assertContains(lines, "yes: -Pyoriwake.$setting")
            assertEquals(offered, "isolated-capture: nightly" in lines, lines)
            assertFalse("yoriwake-action" in DoctorReplay.lines(read(dir), wizard = null).joinToString("\n"))
        }
    }

    @Test
    fun `a row B that missed a failure is not asked`(@TempDir dir: File) {
        val b = combined("B", listOf("narrowDependencies", "narrowLineOnlyChanges", "isolatedCapture"), row("x", 1, 3, testsRun = 20))
        table(dir, listOf(row("default", 0, 3), row("narrowDependencies", 0, 3), row("narrowLineOnlyChanges", 0, 3)), listOf(rowA, b))

        val section = read(dir)

        assertEquals(DoctorReplay.State.RECOMMENDED, section.state)
        assertTrue(section.questions.isEmpty(), section.questions.toString())
    }

    @Test
    fun `a row A naming a setting this plugin version does not know recommends nothing`(@TempDir dir: File) {
        table(dir, listOf(row("default", 0, 3)), listOf(combined("A", listOf("narrowSomethingNew"), row("x", 0, 3))))

        val section = read(dir)

        assertEquals(DoctorReplay.State.NOT_CHECKED, section.state)
        assertTrue(section.recommended.isEmpty())
        assertFalse("if you accept that" in section.text())
    }

    @Test
    fun `without a set, optimistic mode is still only a question`(@TempDir dir: File) {
        table(
            dir,
            listOf(row("default", 0, 3, testsRun = 90), row("optimistic", 1, 3, testsRun = 60)),
            listOf(combined("A", emptyList(), null, "no selection-time setting missed none of the failures at risk")),
        )

        val section = read(dir)

        assertEquals(DoctorReplay.State.NO_SET, section.state)
        assertTrue(section.recommended.isEmpty())
        assertEquals(Doctor.Token.REPLAY_OPTIMISTIC.token, section.questions.single().token)
    }

    @Test
    fun `a replay asked for that did not finish recommends nothing from an older table`(@TempDir dir: File) {
        table(dir, listOf(row("default", 0, 3), row("narrowDependencies", 0, 3)), listOf(combined("A", listOf("narrowDependencies"), row("x", 0, 3))))
        File(dir, "replay.json").setLastModified(1_000)

        val older = assertNotNull(DoctorReplay.unfinished(dir, started = 2_000, why = "it stopped with exit 3"))
        val fresh = DoctorReplay.unfinished(dir, started = 500, why = "it stopped with exit 3")

        assertTrue(older.recommended.isEmpty())
        assertContains(older.findings.single().sentence, "did not finish: it stopped with exit 3")
        assertContains(older.findings.single().remedy.orEmpty(), "--resume --yes")
        assertNull(fresh, "a table the stopped replay wrote is read as usual")
        val refused = assertNotNull(DoctorReplay.unfinished(dir, started = 2_000, why = "--commits takes 1 to 200, not 201", refused = true))
        assertNull(refused.findings.single().remedy, "a refused replay has nothing to resume")
    }

    @Test
    fun `without a table the doctor names what a replay would decide and what it costs`(@TempDir dir: File) {
        val onlyIsolated = DoctorReplay.catalog(
            listOf(
                "optimistic\tselection\ttrue\t",
                "isolatedCapture\trecording\ttrue\t",
                "isolatedCaptureBudget\trecording\tfalse\tthe build already records every test class in its own JVM",
                "narrowPlainRunners\tselection\tfalse\tno test task runs plain JUnit 4, so it cannot change which tests run",
            ),
        )

        val section = DoctorReplay.read(dir, version, { true }, onlyIsolated, defaultOutput = true)

        assertEquals(DoctorReplay.State.NO_TABLE, section.state)
        val text = section.text()
        assertContains(text, "a replay would decide optimistic, isolatedCapture for this build")
        assertContains(text, "11 full runs plus re-runs, and 1 recording;")
        assertContains(text, "narrowPlainRunners: no test task runs plain JUnit 4")
        assertContains(text, "clean deletes")
        assertContains(text, DoctorReplay.COMMAND)
    }

    @Test
    fun `on Maven the remedies name the Maven goal, its properties and its output directory`(@TempDir dir: File) {
        val catalog = DoctorReplay.catalog(listOf("optimistic\tselection\ttrue\t"))
        val none = DoctorReplay.read(dir, version, { true }, catalog, defaultOutput = true, host = Doctor.Host.MAVEN).text()
        assertContains(none, DoctorReplay.MAVEN_COMMAND)
        assertContains(none, "target/yoriwake-replay, which mvn clean deletes")
        assertFalse("yoriwakeDoctor" in none, none)

        File(dir, "replay.json").writeText("""{"version":1,"key":{"chainLast":"$last","commits":3,"pluginVersion":"$version"}}""")
        val plain = DoctorReplay.read(dir, version, { true }, catalog, defaultOutput = true, host = Doctor.Host.MAVEN).text()
        assertContains(plain, "-Dyoriwake.replay.perSetting")
        assertFalse("--per-setting" in plain, plain)

        File(dir, "replay.json").setLastModified(1_000)
        val stopped = assertNotNull(DoctorReplay.unfinished(dir, started = 2_000, why = "it stopped with exit 3", host = Doctor.Host.MAVEN))
        assertContains(
            stopped.findings.single().remedy.orEmpty(),
            "${DoctorReplay.MAVEN_COMMAND} -Dyoriwake.replay.resume -Dyoriwake.replay.yes, with the same -Dyoriwake.replay.commits",
        )
    }

    @Test
    fun `a replay without per-setting is not an error, and a malformed one could not be checked`(@TempDir dir: File) {
        File(dir, "replay.json").writeText("""{"version":1,"key":{"chainLast":"$last","commits":3,"pluginVersion":"$version"}}""")
        val plain = read(dir)
        assertEquals(DoctorReplay.State.NO_TABLE, plain.state)
        assertContains(plain.text(), "did not decide each setting (it ran without --per-setting)")

        File(dir, "replay.json").writeText("{\"version\": 1, \"key\": ")
        val malformed = read(dir)
        assertEquals(DoctorReplay.State.NOT_CHECKED, malformed.state)
        assertContains(malformed.text(), "could not be checked")
    }

    @Test
    fun `each replayed setting's line takes the catalog's form`() {
        assertEquals("yoriwake { narrowPlainRunners = true }", DoctorReplay.line("narrowPlainRunners"))
        assertEquals("-Pyoriwake.isolatedCapture  (on the recording job)", DoctorReplay.line("isolatedCapture"))
        assertEquals("-Pyoriwake.isolatedCaptureBudget=3x  (on the recording job)", DoctorReplay.line("isolatedCaptureBudget=3x"))
        assertNull(DoctorReplay.line("recordSequentially"), "a setting the replay only lists has no replay line")
        assertNull(DoctorReplay.line("noSuchSetting"))
    }

    @Test
    fun `on Maven a setting's line is a configuration element where the plugin reads one, else a -D property`() {
        val maven = Doctor.Host.MAVEN
        assertEquals("<narrowLineOnlyChanges>true</narrowLineOnlyChanges>  (in the yoriwake plugin's <configuration>)", DoctorReplay.line("narrowLineOnlyChanges", maven))
        assertEquals("-Dyoriwake.isolatedCapture  (on the recording job)", DoctorReplay.line("isolatedCapture", maven))
        assertEquals("-Dyoriwake.mode=optimistic  (beside -Dyoriwake.select, on the selecting job)", DoctorReplay.line("optimistic", maven))
        assertEquals(
            "-Dyoriwake.replay.commits takes 1 to 200, not 0; the replay did not start (200 is the doctor's limit; " +
                "mvn yoriwake:replay -Dyoriwake.replay.all replays the whole history)",
            DoctorReplay.refuseCommits("0", maven),
        )
    }

    @Test
    fun `the root doctor json carries the recommendation and each question with both answers' lines`(@TempDir dir: File) {
        table(
            dir,
            listOf(row("default", 0, 3, testsRun = 90), row("optimistic", 1, 3, testsRun = 60), row("narrowDependencies", 0, 3), row("narrowLineOnlyChanges", 0, 3)),
            listOf(rowA),
        )
        val file = File(dir, "doctor.json")

        DoctorReplay.write(file, read(dir))

        val json = Json.parse(file.readText()) as Map<*, *>
        val replay = json["replay"] as Map<*, *>
        assertEquals("recommended", replay["state"])
        assertEquals(
            listOf("yoriwake { narrowDependencies = true }", "yoriwake { narrowLineOnlyChanges = true }"),
            (replay["recommended"] as List<*>).map { (it as Map<*, *>)["line"] },
        )
        val question = (replay["questions"] as List<*>).single() as Map<*, *>
        assertEquals("replay-optimistic", question["token"])
        assertEquals(listOf("-Pyoriwake.mode=optimistic  (beside -Pyoriwake.select, on the selecting job)"), question["yes"])
        assertEquals(emptyList<Any>(), question["no"])
    }

    @Test
    fun `a commit count outside 1 to 200 is refused with the limit`() {
        assertNull(DoctorReplay.refuseCommits(null))
        assertNull(DoctorReplay.refuseCommits("1"))
        assertNull(DoctorReplay.refuseCommits("200"))
        for (bad in listOf("0", "201", "-3", "ten")) {
            val refusal = assertNotNull(DoctorReplay.refuseCommits(bad))
            assertContains(refusal, "1 to 200, not $bad")
        }
    }

    @Test
    fun `the doctor's replay passes resume, yes and the per-setting catalog to the replay's engine`(@TempDir dir: File) {
        val launch = ReplayTask.Launch(
            cacheDir = dir, rootDir = dir, output = File(dir, "out"), commits = "10", resume = true, yes = true, catalog = listOf("x"),
        )

        val arguments = ReplayTask.arguments(launch, File(dir, "catalog.tsv"))

        assertEquals("replay", arguments.first())
        assertTrue(arguments.containsAll(listOf("--resume", "--yes", "--per-setting")), arguments.toString())
        assertEquals("10", arguments[arguments.indexOf("--commits") + 1])
        assertFalse("--all" in arguments)
    }

    @Test
    fun `the JSON reader takes what the replay writes`() {
        val parsed = Json.parse("""{"a":[1,2.5,-3e2,true,false,null],"b":"q\"\\\né"}""") as Map<*, *>
        assertEquals(listOf(1.0, 2.5, -300.0, true, false, null), parsed["a"])
        assertEquals("q\"\\\né", parsed["b"])
    }
}
