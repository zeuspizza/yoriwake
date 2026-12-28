package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import java.io.File

/** What a report of the map is asked: which task's, and how the reader records one. */
internal class MapReport(
    val mapDir: File,
    /** The test task's path, or the Maven execution's name. */
    val task: String,
    /** The command that records the task. */
    val recordWith: String,
    /** How a property is given on the command line: `-P` or `-D`. */
    val flag: String,
    val declined: ScopeOutcome.NotApplied? = null,
    /** Where the task's own test classes are compiled to. */
    val testClasses: Collection<File> = emptyList(),
    /** How many rows of each list the Markdown holds; the JSON holds them all. */
    val top: Int = DEFAULT_TOP,
) {
    companion object {
        const val DEFAULT_TOP = 20

        /** The rows asked for, or null when [value] is no count of rows. */
        fun topOf(value: String?): Int? = if (value == null) DEFAULT_TOP else value.trim().toIntOrNull()?.takeIf { it > 0 }
    }
}

/** A task's map as its reports read it: the records, and where they come from. */
internal class RecordedMap private constructor(
    val records: CoverageRecords,
    val provenance: Audit.Provenance,
    /** `isolated`, `shared` or `mixed`, as [CoverageDecoder.captureMode] tells it. */
    val mode: String,
    /** The test JVMs that left a test's record, `<recording>/<jvm>` each. */
    val jvms: Set<String>,
) {
    sealed interface Read
    class Held(val map: RecordedMap) : Read

    /** Nothing to list: [token] for a script, [reason] for a person. */
    class None(val token: String, val reason: String) : Read

    /** How many recordings left records; 0 when the map places none. */
    val recordings: Int = jvms.mapTo(HashSet()) { it.substringBefore('/') }.size

    /** What every list of a report holds for, in sentences. */
    fun headerLines(): List<String> = buildList {
        val at = provenance.captureCommit?.let { "at commit `${it.take(COMMIT_LENGTH)}`" } ?: "at a commit it does not name"
        val age = provenance.ageDays?.let { if (it == 0L) ", written today" else ", written $it ${if (it == 1L) "day" else "days"} ago" }.orEmpty()
        val how = when (mode) {
            AgentContract.MODE_ISOLATED -> "each test class in a test JVM of its own"
            AgentContract.MODE_SHARED -> "test classes sharing test JVMs"
            else -> "some test classes sharing test JVMs, some in one of their own"
        }
        add("Recorded $at$age, $how.")
        if (recordings > 1) {
            add("Its records come from $recordings recordings, so they may differ in age and in the machine that made them.")
        }
        add("The lists describe the suite as it was recorded: a test that no longer exists counts until the next full recording.")
        if (records.duplicateTimedRecords > 0) {
            add(
                "Tests recorded several times under one name, as a retried test or the rows of a TestNG data provider are, have the " +
                    "duration of the longest: ${records.duplicateTimedRecords}.",
            )
        }
        if (records.counts.malformed > 0) {
            add("Unreadable lines of the map, in no figure here: ${records.counts.malformed}.")
        }
    }

    fun json(): String = "{ \"commit\": ${Json.string(provenance.captureCommit)}, \"ageDays\": ${provenance.ageDays}, " +
        "\"mode\": ${Json.string(mode)}, \"recordings\": $recordings, \"testJvms\": ${jvms.size}, " +
        "\"tests\": ${records.counts.testRecords}, \"malformedLines\": ${records.counts.malformed} }"

    companion object {
        const val COMMIT_LENGTH = 10

        /** Throws an [java.io.IOException] for a map that cannot be read. */
        fun read(asked: MapReport): Read {
            val mapDir = asked.mapDir
            asked.declined?.let { return None(it.kind.token, "yoriwake declined this task, so it records no map: ${it.detail}.") }
            val record = "Run `${asked.recordWith}` to record one."
            val coverage = File(mapDir, AgentContract.COVERAGE_FILE)
            if (Audit.TaskFacts.read(mapDir).noTests == true) return None("no-tests", "the last build found no tests to run here.")
            if (!coverage.isFile) return None("no-map", "there is no map yet. $record")
            val records = CoverageRecords.read(coverage)
            val jvms = HashSet<String>()
            File(mapDir, AgentContract.POSITIONS_FILE).takeIf(File::isFile)?.forEachLine { line ->
                if (line.isNotBlank()) jvms += line.substringBefore('\t')
            }
            val version = File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).takeIf(File::isFile)?.readText()?.trim()
            if (version != "${AgentContract.MAP_SCHEMA_VERSION}") {
                return None("map-not-current", "the map was not finished, or another version of yoriwake wrote it. $record")
            }
            if (records.counts.testRecords == 0) return None("no-tests-recorded", "the map holds no test. $record")
            return Held(RecordedMap(records, provenance(mapDir), CoverageDecoder.captureMode(mapDir), jvms))
        }

        /** Tells one state of the map from the next: a run that replaces it takes both files off first and writes them last. */
        fun stampOf(mapDir: File): List<String?> = listOf(AgentContract.MAP_SCHEMA_VERSION_FILE, AgentContract.MAP_DIGEST_FILE)
            .map { File(mapDir, it).takeIf(File::isFile)?.runCatching { readText() }?.getOrNull() }
    }
}
