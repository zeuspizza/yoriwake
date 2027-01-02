package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.gradle.symbolicLink
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// A map file read to decide what runs, but left out of the digest, is one a restored cache can
// change without the trusted-map list noticing.
class MapFilesReadTest {

    /** Named in a `File(mapDir, …)` in the plugin or agent and deliberately not digested, each with why. */
    private val excluded = mapOf(
        "RAW_DIR" to "the run's own records, cleared before it starts",
        "DECISIONS_FILE" to "written by the run, read by nothing that decides",
        "FAILURES_DIR" to "what failed in the test JVMs of one build's run, which a later one of that run repeats",
        "EXPLANATION_FILE" to "a report",
        "AUDIT_FILE" to "a report",
        "OBSERVATION_FILE" to "an observing run's report, read by nothing that decides",
        "FILE" to "the audit's task facts, a report",
        "TASK_FILE" to "the payback report",
        "PENDING_FILE" to "the run's own start reading of HEAD, or of its environment, folded in by the decode",
        "STATS_PENDING_FILE" to "the start reading of the tree, the run's own",
        "START_FILE" to "a selecting run's start reading, the run's own",
        "COMPLEMENT_RECORD_FILE" to "a complement run's copy of a selection record it validated, the run's own",
        "SELECTION_FILE" to "what a selecting run ran, stamped with its own commit and task; never part of a map",
        "\"loaded\"" to "the agent's per-worker raw lists, folded in by the decode",
        "MAP_DIGEST_FILE" to "the digest itself, never compared with the list",
        "MOVED_FILE" to "explains a forced run, read by nothing that decides",
        "PROPERTY_READS_FILE" to "the system properties the tests read, by name, per JVM; read by nothing that decides",
        "compared\"" to "the classpath files a run compared, handed to its own last look and deleted",
        "name" to "a name drawn from constants this scan sees elsewhere",
        "COUNT_FILE" to "the scheduled full run's count, rewritten by every decode; a changed one can only postpone " +
            "a full run, which selects as a build without the schedule does",
        "TIME_FILE" to "the scheduled full run's time, as COUNT_FILE",
        "STAMP_FILE" to "the classes a budgeted recording picked, read only by the next recording's pick and the " +
            "explain output; a selecting run never reads it",
        "TABLE_FILE" to "which lines a recording's tests ran, read by the changed-coverage report alone, and digested where present",
        "RECORDED_HERE_FILE" to "this clone's note of the map it recorded, which holds the map's digest itself",
        "DOCTOR_FILE" to "the doctor's report, read only by the trial's verdict",
        "RUN_FILE" to "a trial run's test counts, read only by the trial's verdict",
        "CLASSES_FILE" to "a trial run's test class count, read only by the trial's verdict",
        "TESTS_FILE" to "a trial run's result per test, read only by the replay's re-runs",
        "MAY_RUN_FILE" to "a note that this checkout's next run may run a test; with it a task runs where it might have come from the cache",
        "MODULES_FILE" to "the library jars a capturing run's test JVMs are told of, machine paths, deleted by the decode",
    )

    private val digestedByName = mapOf(
        "COVERAGE_FILE" to "coverage.tsv", "POSITIONS_FILE" to "positions.tsv",
        "FIRST_TOUCH_FILE" to "first-touch.tsv", "NAMED_TOUCH_FILE" to "named-touch.tsv",
        "RESOURCE_TOUCH_FILE" to "resource-touch.tsv",
        "JVM_MODE_FILE" to "jvm-mode.tsv", "SCOPE_FILE" to "scope",
        "EFFECTIVE_SCOPE_FILE" to "effective-scope", "LOADED_FILE" to "loaded.txt",
        "LOADED_PROVENANCE_FILE" to "loaded-provenance", "LOADED_SCOPE_FILE" to "loaded-scope",
        "CONSTANTS_FILE" to "constants", "CLASS_DIGESTS_FILE" to "class-digests",
        "CONSTANT_FIELDS_FILE" to "constant-fields", "MASKED_DIGESTS_FILE" to "class-digests-masked",
        "UNORDERED_DIGESTS_FILE" to "class-digests-unordered",
        "ANNOTATION_DIGESTS_FILE" to "annotation-digests", "CAPTURE_COMMIT_FILE" to "capture-commit",
        "METADATA_DIGESTS_FILE" to "metadata-digests", "METADATA_FIRST_TOUCH_FILE" to "metadata-first-touch.tsv",
        "METADATA_NAMED_TOUCH_FILE" to "metadata-named-touch.tsv",
        "RESOURCE_DIGESTS_FILE" to "resource-digests",
        "SNAPSHOT_FILE" to "worktree-snapshot", "MAP_SCHEMA_VERSION_FILE" to "schema-version",
        "ENVIRONMENT_FILE" to "environment.tsv", "ENVIRONMENT_FINGERPRINTS_FILE" to "environment-fingerprints.tsv",
        "SALT_FILE" to "fingerprint-salt",
        "JAR_TOUCH_FILE" to "jar-touch.tsv", "MISS_TOUCH_FILE" to "miss-touch.tsv",
        "LISTING_TOUCH_FILE" to "listing-touch.tsv", "ENV_READS_FILE" to "env-reads.tsv",
        "DEBUG_TOUCH_FILE" to "debug-touch.tsv", "LINE_DIGESTS_FILE" to "line-digests",
        "ClasspathRecord.FILE" to "classpath.tsv", "DIRS_FILE" to "classpath-dirs.tsv",
        "JACOCO_VERSION_FILE" to "jacoco-version",
        "TestInputs.FILE" to "test-inputs.tsv", "BLOCKS_FILE" to "test-inputs-blocks.tsv",
    )

    private val mapFileUse = Regex("""File\(\s*mapDir\s*,\s*([A-Za-z_.]+|"[^"]*")""")

    private fun sources(): List<File> =
        listOf(File("src/main/kotlin"), File("../agent/src/main/java"))
            .flatMap { root -> root.walkTopDown().filter { it.extension in setOf("kt", "java") }.toList() }

    @Test
    fun `every map file a source names is digested or named here as excluded`() {
        val sources = sources()
        assertTrue(sources.size > 50, "found only ${sources.size} sources; run from the plugin directory")
        // MapProvenance names its files through DIGESTED itself.
        val unnamed = sources.filter { it.name != "MapProvenance.kt" }.flatMap { file ->
            mapFileUse.findAll(file.readText()).map { it.groupValues[1].substringAfterLast('.') }
                .filter { it !in digestedByName && it !in excluded }
                .map { "${file.name}: $it" }
                .toList()
        }
        assertEquals(emptyList(), unnamed, "a map file neither digested nor excluded")
    }

    @Test
    fun `the digested list is exactly the files the decode writes`() {
        assertEquals(digestedByName.values.sorted(), MapProvenance.DIGESTED)
    }

    @Test
    fun `a map is copied without a file that was gone by then, as one a running test task had just replaced`(@TempDir dir: File) {
        val map = File(dir, "map").apply { mkdirs() }
        File(map, "coverage.tsv").writeText("rows")
        File(map, "raw").mkdirs()
        File(map, "raw/worker-1.exec").writeText("record")
        // Listed, and not there when it is opened.
        symbolicLink(File(map, "environment.pending.tmp"), File(dir, "gone"))
        val copy = File(dir, "copy")

        copyMap(map, copy)

        assertEquals("rows", File(copy, "coverage.tsv").readText())
        assertEquals("record", File(copy, "raw/worker-1.exec").readText())
        assertEquals(setOf("coverage.tsv", "raw"), copy.list()!!.toSet())
    }
}
