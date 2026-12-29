package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import java.io.File
import kotlin.test.assertIs

/** A map as the decoder writes one, record by record, for the reports that read nothing else. */
internal class MapReportFixture(dir: File) {
    val mapDir = File(dir, "map").apply { mkdirs() }
    private val coverage = ArrayList<String>()
    private val positions = ArrayList<String>()
    private val touches = ArrayList<String>()

    init {
        File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("${AgentContract.MAP_SCHEMA_VERSION}\n")
        File(mapDir, CoverageDecoder.CAPTURE_COMMIT_FILE).writeText("0123456789abcdef\n")
    }

    /** A record of [id], its own test class among what it ran, as every real one has. */
    fun test(id: String, millis: Number, vararg classes: String, outcome: String = "SUCCESSFUL", jvm: String = "run1/worker-1"): MapReportFixture {
        val own = TestNames.of(id).type?.takeIf { classes.isNotEmpty() }
        coverage += Tsv.join(outcome, "${(millis.toDouble() * 1_000_000).toLong()}", (classes.toList() + listOfNotNull(own)).sorted().joinToString(","), id)
        // Each JVM counts its own records.
        positions += Tsv.join(jvm, "${positions.count { it.startsWith("$jvm\t") }}", id)
        return this
    }

    /** What ran between tests of [types]: of one class its set-up, of two what came between them. */
    fun setup(types: List<String>, vararg classes: String) = apply {
        coverage += Tsv.join("NONE", "0", classes.joinToString(","), "[yoriwake:class]" + types.joinToString("|") { "[engine:junit-jupiter]/[class:$it]" })
    }

    fun setup(type: String, vararg classes: String) = setup(listOf(type), *classes)

    fun outsideTests(vararg classes: String) = apply {
        coverage += Tsv.join("NONE", "0", classes.joinToString(","), AgentContract.UNATTRIBUTED_RECORD_ID)
    }

    fun raw(line: String) = apply { coverage += line }

    /** [name] was first loaded or read as the test at [sequence] ran. */
    fun touched(name: String, sequence: Int, jvm: String = "run1/worker-1") = apply { touches += Tsv.join(jvm, "$sequence", name) }

    fun lastRun(json: String) = apply {
        LastRun.fileIn(mapDir).apply { parentFile.mkdirs() }.writeText(json)
    }

    fun write(): MapReportFixture = apply {
        File(mapDir, AgentContract.COVERAGE_FILE).writeText(coverage.joinToString("") { "$it\n" })
        File(mapDir, AgentContract.POSITIONS_FILE).writeText(positions.joinToString("") { "$it\n" })
        File(mapDir, AgentContract.FIRST_TOUCH_FILE).writeText(touches.joinToString("") { "$it\n" })
    }

    fun asked(testClasses: List<File> = emptyList(), top: Int = MapReport.DEFAULT_TOP) =
        MapReport(mapDir, ":test", "./gradlew :test", "-P", testClasses = testClasses, top = top)

    fun map(): RecordedMap = assertIs<RecordedMap.Held>(RecordedMap.read(write().asked())).map

    fun survey(testClasses: List<File> = emptyList()): Survey = map().let { Survey.of(it, mapDir, testClasses) }

    fun rank(): Rank = map().let { Rank.of(it, mapDir) }

    companion object {
        fun jupiter(type: String, method: String) = "[engine:junit-jupiter]/[class:$type]/[method:$method()]"
    }
}
