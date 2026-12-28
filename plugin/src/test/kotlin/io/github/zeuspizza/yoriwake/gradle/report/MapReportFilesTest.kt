package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.report.MapReportFixture.Companion.jupiter
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MapReportFilesTest {

    @TempDir
    lateinit var dir: File

    private fun status(asked: MapReport): String? {
        val out = File(dir, "out")
        for (line in listOf(
            MapReportFiles.survey(asked, File(out, "survey.md"), File(out, "survey.json")),
            MapReportFiles.rank(asked, File(out, "rank.md"), File(out, "rank.json")),
        )) {
            assertTrue(line.startsWith(":test: "), line)
        }
        val statuses = listOf("survey", "rank").map { name ->
            val json = Json.parse(File(out, "$name.json").readText()) as Map<*, *>
            val refused = json["status"] != JsonReport.OK
            assertEquals(refused, File(out, "$name.md").readText().startsWith("# Nothing to list for `:test`"))
            assertEquals(refused, json["reason"] != null)
            json["status"] as String
        }
        return statuses.distinct().single()
    }

    @Test
    fun `a map that cannot be read lists nothing and says why`() {
        fun fixture(name: String) = MapReportFixture(File(dir, name)).test(jupiter("a.ATest", "a"), 5, "a.Adder").write()

        assertEquals("ok", status(fixture("whole").asked()))
        assertEquals("no-map", status(MapReport(File(dir, "none"), ":test", "./gradlew :test", "-P")))
        assertContains(File(dir, "out/survey.md").readText(), "Run `./gradlew :test` to record one.")
        assertEquals("map-not-current", status(fixture("torn").apply { File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).delete() }.asked()))
        assertEquals("map-not-current", status(fixture("older").apply { File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("1\n") }.asked()))
        assertEquals("no-tests-recorded", status(MapReportFixture(File(dir, "empty")).outsideTests("a.Boot").write().asked()))
        assertEquals("no-tests", status(fixture("gone").apply { File(mapDir, Audit.TaskFacts.FILE).writeText("noTests=true\n") }.asked()))
    }

    @Test
    fun `a declined task's report gives the decline, whatever map is left`() {
        val left = MapReportFixture(dir).test(jupiter("a.ATest", "a"), 5, "a.Adder").write()
        val declined = ScopeOutcome.NotApplied("no jacoco here", ScopeOutcome.NotApplied.Kind.NO_JACOCO_PLUGIN)

        assertEquals("no-jacoco-plugin", status(MapReport(left.mapDir, ":test", "./gradlew :test", "-P", declined)))
        assertContains(File(dir, "out/rank.md").readText(), "no jacoco here")
    }

    @Test
    fun `a report changes nothing in the map's directory`() {
        val fixture = MapReportFixture(dir).test(jupiter("a.ATest", "a"), 5, "a.Adder").lastRun("{").write()
        fun files() = fixture.mapDir.walkTopDown().filter(File::isFile).associate { it.name to it.readText() }
        val before = files()

        status(fixture.asked())

        assertEquals(before, files())
    }

    @Test
    fun `a map that is replaced while it is read is not reported on`() {
        val fixture = MapReportFixture(dir).test(jupiter("a.ATest", "a"), 5, "a.Adder").write()
        // The test classes are asked for once the records were read, which is when another build's decode ends.
        val replacing = object : AbstractCollection<File>() {
            override val size get() = 0
            override fun iterator(): Iterator<File> {
                File(fixture.mapDir, AgentContract.MAP_DIGEST_FILE).writeText("another")
                return emptyList<File>().iterator()
            }
        }
        val json = File(dir, "out.json")

        MapReportFiles.survey(MapReport(fixture.mapDir, ":test", "x", "-P", testClasses = replacing), File(dir, "out.md"), json)

        assertContains(json.readText(), "\"status\": \"map-replaced\"")
    }

    @Test
    fun `two names that are one file where letter case does not count are told apart`() {
        assertEquals("test", MapReportFiles.nameOf("test", listOf("test", "integrationTest")))
        assertEquals("it_1", MapReportFiles.nameOf("it 1", listOf("it 1")))
        val names = listOf("intTest", "inttest", "it 1", "it_1")
        assertEquals(4, names.map { MapReportFiles.nameOf(it, names).lowercase() }.distinct().size)
    }

    @Test
    fun `a skipped test's record is a record, not an unreadable line`() {
        val map = MapReportFixture(dir).test(jupiter("a.ATest", "a"), 0, "a.Adder", outcome = "SKIPPED").map()

        assertEquals(0, map.records.counts.malformed)
        assertEquals(1, map.records.counts.testRecords)
    }

    @Test
    fun `the rows asked for are a count of one or more`() {
        assertEquals(20, MapReport.topOf(null))
        assertEquals(5, MapReport.topOf(" 5 "))
        for (value in listOf("0", "-1", "all", "")) assertNull(MapReport.topOf(value), value)
    }

    @Test
    fun `durations are printed to two significant figures`() {
        for ((nanos, text) in listOf(
            999_999L to "under 1 ms", 1_000_000L to "1 ms", 1_260_000L to "1.3 ms", 994_000_000L to "990 ms", 996_000_000L to "1 s",
            1_234_000_000L to "1.2 s", 123_400_000_000L to "120 s",
        )) {
            assertEquals(text, Markdown.seconds(nanos), "$nanos")
        }
    }

    @Test
    fun `nothing that runs, selects or records tests reads these reports`() {
        val reports = setOf("Survey", "Rank", "MapReport", "MapReportFiles", "SurveyRender", "RankRender", "MapReportTask")
        val named = Regex("""\b(${reports.joinToString("|")})\b""")
        val allowed = setOf(
            "Survey.kt", "SurveyRender.kt", "Rank.kt", "RankRender.kt", "MapReportFiles.kt", "RecordedMap.kt", "MapReportTasks.kt", "MapReportMojos.kt",
        )
        val readers = listOf("src/main", "../core/src/main", "../maven/src/main", "../agent/src/main").flatMap { root ->
            File(root).walkTopDown().filter { it.extension in setOf("kt", "java") && it.name !in allowed }
                .filter { file -> file.readLines().any { line -> named.containsMatchIn(line) && !line.startsWith("import ") && "MapReportTask.registerAll(" !in line } }
                .map { it.name }.toList()
        }

        assertEquals(emptyList(), readers)
        assertFalse(File("../core/src/main").walkTopDown().none { it.name == "Survey.kt" })
    }
}
