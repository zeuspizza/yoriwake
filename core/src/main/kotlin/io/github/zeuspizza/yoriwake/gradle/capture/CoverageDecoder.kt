package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.CLASS_SCOPED_RECORD_PREFIX
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.COMPLETE_SUFFIX
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.COVERAGE_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.DEBUG_RECORDED
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.DEBUG_TOUCH_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.DEBUG_TOUCH_STAMP
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.EFFECTIVE_SCOPE_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.EXEC_FILE_FORMAT
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.FIRST_TOUCH_ANY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.FIRST_TOUCH_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.INDEX_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.JVM_MODE_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.LOADED_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.LOADED_PROVENANCE_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.LOADED_SCOPE_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.LOADED_WORKER_PREFIX
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.LOADED_WORKER_SUFFIX
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.MAP_SCHEMA_VERSION
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.MAP_SCHEMA_VERSION_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.METADATA_FIRST_TOUCH_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.METADATA_NAMED_TOUCH_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.MODE_ISOLATED
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.MODE_SHARED
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.NAMED_TOUCH_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.NO_OTHER_TOUCH
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.OUTCOME_FLAKY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.OUTCOME_NOT_A_TEST
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.OUTCOME_SKIPPED
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.OUTCOME_SUCCESSFUL
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.OUTCOME_UNKNOWN
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.OPEN_TESTS_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.PLAN_COMPLETE_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.POSITIONS_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RAW_DIR
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RAW_SCHEMA_VERSION
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RAW_SCHEMA_VERSION_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.JARS_RECORDED
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.JAR_TOUCH_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.LISTINGS_RECORDED
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.LISTING_ARCHIVE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.LISTING_DIRECTORY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.LISTING_NAME
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.LISTING_TOUCH_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.MISS_TOUCH_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RESOURCE_LOADER
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RESOURCE_READ
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RESOURCE_RECORDED
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RESOURCE_RECORDED_SOURCES
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RESOURCE_TOUCH_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.SCOPE_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCHES_COMPLETE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCHES_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_ALL
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_DEFINED
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_JAR
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_JDK_INTERNALS
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_LISTED
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_LISTED_ARCHIVE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_LISTINGS_LOST
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_LISTINGS_RECORDED
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_LOADED
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_LOOKUP
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_LOADER_MANIFEST
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_PLAN_STARTED
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_READ
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_METADATA_READ
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_JARS_RECORDED
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_JAR_REACHED
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_MISSED
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_RESOURCE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_RESOURCE_NAME
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_RESOURCES_RECORDED
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_STACK
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_STACKS_RECORDED
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TOUCH_STACK_ALL
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.UNATTRIBUTED_RECORD_ID
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.PARALLEL_UNCONFIRMED_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.WORKER_DIR_PREFIX
import io.github.zeuspizza.yoriwake.agent.contract.TestClassIds
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.MapReader
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSetFile
import io.github.zeuspizza.yoriwake.gradle.bytecode.ClassFileSupport
import io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathRecord
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathFiles
import io.github.zeuspizza.yoriwake.gradle.change.SelectingStep
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import io.github.zeuspizza.yoriwake.gradle.report.SettingsTable
import org.jacoco.core.data.ExecutionData
import org.jacoco.core.data.ExecutionDataReader
import org.jacoco.core.data.ExecutionDataStore
import org.jacoco.core.data.SessionInfoStore
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** A map that could not be written. Caught by the caller; never allowed to fail the host build. */
internal class MapNotWritten(target: File) : Exception("[yoriwake] could not write $target")

/** Turns raw agent records into the text the selector reads, one line per record:
 * `outcome \t durationNanos \t class,class,class \t testId` (`testId` last: it may hold any text).
 * Decoded here, daemon side, because the agent must carry no unshaded `org.jacoco.core`.
 */
internal object CoverageDecoder {

    /** What a decode did to the map: what this run captured, and what the map now holds. */
    data class Outcome(
        val captured: Int,
        val total: Int,
        /**
         * Why this run, which would have replaced the loaded-class union, keeps none; null when it
         * kept one or left the map's as it was. A loss otherwise invisible.
         */
        val unionDropped: String? = null,
        /** Records rewritten to UNKNOWN for want of an in-scope class; they run on every build. */
        val unattributable: Int = 0,
        /** Classless test records in the merged map, which may be a restored cache. */
        val mapUnattributable: Int = 0,
        val mapTests: Int = 0,
        /** Worker directories read; durations are summed across them, so the audit needs this. */
        val workers: Int = 0,
        /** Whether records of JVMs this run did not start were dropped for want of its protection; see [JvmRecords.write]. */
        val unprotectedDropped: Boolean = false,
    )

    /** `className<TAB>digest` for classes declaring a compile-time constant. Absent forces. */
    const val CONSTANTS_FILE = "constants"

    /**
     * `<class>#<field>:<descriptor><TAB>digest of its value` for every compile-time constant of the
     * build's own classes, so a selecting run can name the constants whose value moved. Absent, a
     * run names their classes only, and masks nothing (`stampedConstants`). Stamped as
     * [LINE_DIGESTS_FILE] is: one an older yoriwake left beside a later capture reads as absent.
     */
    const val CONSTANT_FIELDS_FILE = "constant-fields"

    /**
     * `className<TAB>masked digest` (`Recordability.maskedDigest`) for every own class, recorded
     * while the build declares `stampedConstants`: what a class digests to with the values of
     * constants left out, which a selecting run compares only when every constant that moved is
     * declared. Absent, nothing is masked. Stamped as [LINE_DIGESTS_FILE] is: one an older
     * yoriwake left beside a later capture reads as absent.
     */
    const val MASKED_DIGESTS_FILE = "class-digests-masked"

    /**
     * `className<TAB>unordered digest` (`Recordability.unorderedDigest`) for every own class: what a
     * class digests to with no regard to where its synthetic methods sit, which a selecting run
     * compares for a class whose bytes changed with no source change. Absent, nothing is left out.
     * Stamped as [LINE_DIGESTS_FILE] is: one an older yoriwake left beside a later capture reads as
     * absent.
     */
    const val UNORDERED_DIGESTS_FILE = "class-digests-unordered"

    /**
     * `className<TAB>digest` for every class in this build's output: catches constants and Kotlin
     * `inline` bodies copied into a consumer whose source did not change. Only ever widens.
     *
     * No MAP_SCHEMA_VERSION bump: a missing table reads as unknown and an unbuildable one is
     * deleted, so neither passes for agreement. The match that retires a forcing is the line
     * digest's, whose table carries a stamp instead; see [LINE_DIGESTS_FILE].
     */
    const val CLASS_DIGESTS_FILE = "class-digests"

    /**
     * `className<TAB>line digest` for every class in this build's output (`Recordability.lineDigest`),
     * after a first line `#stamp<TAB>commit` naming the capture commit it was recorded at. A table
     * whose stamp is not the map's capture commit reads as absent, so one an older capture left
     * cannot agree with classes the change set no longer runs from; no MAP_SCHEMA_VERSION bump.
     */
    const val LINE_DIGESTS_FILE = "line-digests"

    /**
     * `className<TAB>annotation digest` for every class in this build's output, so a change to an
     * annotation forces even where no test executes the class. Plugin-private, like the tables
     * above: no MAP_SCHEMA_VERSION bump, because a missing or torn table forces rather than
     * passing for agreement.
     */
    const val ANNOTATION_DIGESTS_FILE = "annotation-digests"

    /**
     * `className<TAB>metadata digest` for every class in this build's output: what a metadata
     * reader can see of it (`Recordability.metadataDigest`). A metadata read of a class whose digest
     * is unchanged dates nothing. Plugin-private, like the tables above: a missing table counts every
     * class as changed.
     */
    const val METADATA_DIGESTS_FILE = "metadata-digests"

    /**
     * `path<TAB>sha256` for every non-class file the build produced on the test runtime classpath,
     * the path escaped as [Tsv] escapes a field; see `ClasspathFiles`. Absent or torn forces, so no
     * MAP_SCHEMA_VERSION bump, as for the tables above.
     */
    const val RESOURCE_DIGESTS_FILE = "resource-digests"

    /** The commit the map was last captured at; see [AgentContract.CAPTURE_COMMIT_FILE]. */
    const val CAPTURE_COMMIT_FILE = AgentContract.CAPTURE_COMMIT_FILE

    /**
     * The oldest JaCoCo version, by the Java it officially instruments, whose agent recorded any of
     * the map's records: a class above it was instrumented by a JaCoCo that could not be trusted
     * with it. Absent when unknown, which a run judges by the host's JaCoCo version. A second line
     * stamps the capture commit and the JVMs of the records it speaks for, as [DEBUG_TOUCH_FILE]'s
     * first line does: one an older yoriwake left beside other records reads as absent.
     */
    const val JACOCO_VERSION_FILE = "jacoco-version"

    /**
     * Why each worker whose tests may have run concurrently captured nothing, by its record
     * directory, sorted. Any one leaves the map exactly as it was: a map missing one JVM's tests
     * would keep their older records.
     */
    fun unconfirmedWorkers(mapDir: File): Map<String, String> =
        recordsDir(mapDir)
            .listFiles { f: File -> f.isDirectory && f.name.startsWith(WORKER_DIR_PREFIX) }
            .orEmpty()
            .mapNotNull { dir ->
                File(dir, PARALLEL_UNCONFIRMED_FILE).takeIf(File::isFile)?.let {
                    dir.name to runCatching { it.readText().trim() }.getOrDefault("")
                }
            }
            .sortedBy { it.first }
            .toMap()

    /**
     * Record directories of workers whose test JVM did not finish, sorted. Flushed or not, such a
     * worker leaves older records standing, so the map is not current and may not be dated.
     */
    fun unfinishedWorkers(mapDir: File): List<String> =
        recordsDir(mapDir)
            .listFiles { f: File -> f.isDirectory && f.name.startsWith(WORKER_DIR_PREFIX) }
            .orEmpty()
            .filterNot { File(it, PLAN_COMPLETE_FILE).isFile }
            .map(File::getName)
            .sorted()

    /**
     * The workers that did not finish, each with the tests its agent found still open when its JVM
     * ended, up to three and how many more; a worker with no such list (a halt writes none) is
     * named alone.
     */
    fun describeUnfinished(mapDir: File, workers: List<String>): String =
        workers.joinToString { worker ->
            val open = runCatching {
                File(recordsDir(mapDir), "$worker/$OPEN_TESTS_FILE").takeIf(File::isFile)
                    ?.readLines()?.filter(String::isNotBlank)?.map(Tsv::unescape)
            }.getOrNull().orEmpty()
            when {
                open.isEmpty() -> worker
                open.size <= 3 -> "$worker (open: ${open.joinToString()})"
                else -> "$worker (open: ${open.take(3).joinToString()} and ${open.size - 3} more)"
            }
        }

    /**
     * How the map's JVMs that ran a test were recorded: [MODE_ISOLATED] or [MODE_SHARED] when they
     * all agree, [MIXED_MODES] when they do not. A JVM with no row, or any other value, is shared.
     */
    fun captureMode(mapDir: File): String {
        val rows = { name: String ->
            File(mapDir, name).takeIf(File::isFile)?.readLines()?.filter(String::isNotBlank).orEmpty().map(Tsv::split)
        }
        val isolated = rows(JVM_MODE_FILE).filter { it.size == 2 && it[1] == MODE_ISOLATED }.mapTo(HashSet()) { it[0] }
        val modes = rows(POSITIONS_FILE).mapTo(HashSet()) { if (it.first() in isolated) MODE_ISOLATED else MODE_SHARED }
        return modes.singleOrNull() ?: if (modes.isEmpty()) MODE_SHARED else MIXED_MODES
    }

    /** [captureMode] of a map some of whose JVMs were isolated and some not. */
    const val MIXED_MODES = "mixed"

    /** Where the agent is told to write its per-worker loaded-class lists. */
    fun loadedDir(mapDir: File): File = File(mapDir, "loaded")

    /** Where the agent is told to write raw records for a given map. */
    fun recordsDir(mapDir: File): File = File(mapDir, RAW_DIR)

    /**
     * Decodes every worker's records and merges them into the coverage file, superseding only the
     * ids this run re-observed: a selected run would otherwise discard everything it skipped. A
     * run that dates the map ([datesTheMap]) keeps no test record it did not re-observe: the stamp
     * would make it read as current. Returns null when nothing was captured, which differs from
     * tests that covered nothing.
     */
    fun decode(
        mapDir: File,
        includePackages: List<String>,
        selecting: Boolean = false,
        wholeTask: Boolean = false,
        loadedScope: List<String> = emptyList(),
        captureCommit: String? = null,
        datesTheMap: Boolean = false,
        effectiveScope: String? = null,
        /** See [CONSTANTS_FILE]. Null when the classes could not be read; the file is then removed. */
        constants: Map<String, String>? = null,
        /** See [CLASS_DIGESTS_FILE]. Null when the walk did not finish; the file is then removed. */
        classDigests: Map<String, String>? = null,
        /** See [CONSTANT_FIELDS_FILE]. Null when the walk did not finish; the file is then removed. */
        constantFields: Map<String, String>? = null,
        /** See [MASKED_DIGESTS_FILE]. Null when not declared or the walk did not finish; the file is then removed. */
        maskedDigests: Map<String, String>? = null,
        /** See [UNORDERED_DIGESTS_FILE]. Null when the walk did not finish; the file is then removed. */
        unorderedDigests: Map<String, String>? = null,
        /** See [ANNOTATION_DIGESTS_FILE]. Null when the walk did not finish; the file is then removed. */
        annotationDigests: Map<String, String>? = null,
        /** See [METADATA_DIGESTS_FILE]. Null when the walk did not finish; the file is then removed. */
        metadataDigests: Map<String, String>? = null,
        /** See [RESOURCE_DIGESTS_FILE]. Null when the walk did not finish; the file is then removed. */
        classpathFiles: Map<String, String>? = null,
        /** See [LINE_DIGESTS_FILE]. Null when the walk did not finish; the file is then removed. */
        lineDigests: Map<String, String>? = null,
        /** See [WorkingTree]. Asked once records merge; a null answer removes the snapshot and its record. */
        worktreeSnapshot: (() -> WorkingTree.Reobserved?)? = null,
        /** Whether this capture forked a JVM per test class; see [JVM_MODE_FILE]. */
        isolated: Boolean = false,
        /** This capture's environment; see [EnvironmentFingerprint]. Null leaves its JVMs without one. */
        environment: Map<String, String>? = null,
        /** Under `environmentReadsStrict`, [environment] with the variables this capture's tests read, given their names, null when not observed. */
        withReads: ((Set<String>?) -> Map<String, String>?)? = null,
        /** What this capture's test task ran its tests with; see [TestInputs]. Null leaves its JVMs without a record. */
        testInputs: Map<String, String>? = null,
        /**
         * The root project's directory, which [RESOURCE_TOUCH_FILE] paths are relative to. Null
         * leaves every decoded JVM's reads unknown.
         */
        rootDir: File? = null,
        /**
         * The library module jars the test JVMs were told of, absolute path to identity; see
         * [ClasspathRecord.MODULES_FILE]. Null leaves every decoded JVM's jar touches unknown.
         */
        jarModules: Map<String, String>? = null,
        /**
         * The resolved classpath the test JVMs started with; see [ClasspathRecord]. Written only by a
         * capture that dates the map; null removes the map's.
         */
        classpathRecord: ClasspathRecord.Record? = null,
        /** Why the run was not the whole task, when [wholeTask] is false; said when the union is dropped. */
        notWholeTask: String = "it did not run the whole task",
        /**
         * The digest of the build-script filter the run ran under, or null when it was unfiltered.
         * A union is kept with it, and trusted only by a run under the same filter; see
         * [MapReader.read].
         */
        unionFilter: String? = null,
        /** The JaCoCo version whose agent captured these records; see [JACOCO_VERSION_FILE]. Null is unknown. */
        jacocoVersion: String? = null,
        /**
         * The prefixes one of which a test must cover a class of to be known by what it covered. Not
         * always [includePackages], which are none when the agent's scope is no list of prefixes: a
         * test that covered only a library's class then says no more than one that covered nothing.
         */
        ownPackages: List<String> = includePackages,
        /**
         * [classpathFiles] with what the tests read by path, once their reads are known; see
         * `ReadByPath.recorded`. Null when that cannot be told: the file is then removed.
         */
        withReadsByPath: (Map<String, String>?, List<String>) -> Map<String, String>? = { table, _ -> table },
        /** How the values this decode records are stored; see [ValueDigests]. */
        protection: ValueDigests.Protection = ValueDigests.Protection.NONE,
        /**
         * Throws [NotAlone] once another build runs the task, which clears the records read here. Asked
         * when the map is about to change, and again before it is marked complete: stopped there, it
         * stays without its version, which selects nothing.
         */
        requireAlone: () -> Unit = {},
        /** Every class of the build, for [LineTable]. Null, or a walk that did not finish, removes its file. */
        mainClasses: LineTable.MainClasses? = null,
        /** Whether the build tool left some of the task's test classes out by their files, which [unionFilter] does not say. */
        leavesClassesOut: Boolean = false,
        /** How the build forks its test JVMs, to keep each record's probes with; see [ProbeStore]. Null keeps none, and its file is removed. */
        keepsProbesUnder: String? = null,
        /** Told when the map's files are about to change: a decode that fails before leaves the older map as it was. */
        beforeWriting: () -> Unit = {},
        /** Whether the map lost its version only as this run could not mark its failures there: what it holds is merged all the same. */
        olderMapGivenUp: Boolean = false,
    ): Outcome? {
        val readable = olderMapGivenUp || SettingsTable.currentSchema(mapDir)
        val workers = recordsDir(mapDir)
            .listFiles { f: File -> f.isDirectory && f.name.startsWith(WORKER_DIR_PREFIX) }
            ?.sortedBy(File::getName)
            .orEmpty()
        if (workers.isEmpty()) return null

        refuseForeignWorkers(workers)

        // One id per JVM of this capture, so positions from two captures never mix in a merge.
        val run = UUID.randomUUID().toString().substring(0, 8)
        val jvms = workers.groupBy { jvmDirectory(it.name) }
            .map { (jvm, plans) -> "$run/$jvm" to plans.sortedBy { planNumber(it.name) } }
        val union = mainClasses?.takeIf { datesTheMap }?.let(LineTable::Capture)
        val probes = if (keepsProbesUnder != null && union != null) ProbeStore.Builder() else null
        val decoded = jvms.map { (jvm, plans) ->
            decodeJvm(plans, includePackages, ownPackages, jvm, isolated, rootDir, jarModules, union, probes)
        }
        val captured = markFlaky(decoded.flatMap(WorkerRecords::lines))
        if (captured.isEmpty()) return null

        // Keyed by id but not deduplicated by it: a class-scoped id appears once per coverage
        // window, and each window carries different classes.
        val recaptured = captured.mapTo(HashSet(), ::testIdOf)
        // A window no test owns whose blob could not be read has nothing to replace its older
        // records with, so they all stay: they only ever force or select.
        val unread = decoded.flatMapTo(HashSet(), WorkerRecords::unreadUnowned)
        // A selecting run does not supersede startup coverage: all its windows share one id, and
        // coverage no test owns is what forces a full run when touched.
        val superseded: (String) -> Boolean = { line ->
            val id = testIdOf(line)
            id in recaptured && !(selecting && id == UNATTRIBUTED_RECORD_ID) && id !in unread
        }
        // A test the dating run did not report (deleted, filtered out, under a class whose setup
        // failed) drops out of the map, and a test not in the map runs. Startup coverage a
        // selecting run did not replace stays: it only ever forces.
        val keptByDatingRun: (String) -> Boolean = { line ->
            val id = testIdOf(line)
            (selecting && id == UNATTRIBUTED_RECORD_ID) || id in unread
        }
        val retained = existingLines(mapDir, readable).filterNot(superseded).filter { !datesTheMap || keptByDatingRun(it) }
        val merged = (retained + captured).distinct()
        // Before the version marker goes, as it takes the longest.
        val lineTable = union?.let {
            val touched = decoded.flatMap(WorkerRecords::firstTouches).mapTo(HashSet()) { Tsv.split(it).last() }
            it.table(
                merged.flatMapTo(HashSet()) { line -> Tsv.split(line).getOrNull(2).orEmpty().split(',') },
                { name -> FIRST_TOUCH_ANY in touched || name in touched }, effectiveScope?.let(EffectiveScope::parse),
                partial = when (unionFilter) {
                    null -> if (leavesClassesOut) LineTable.FILTERED else null
                    SelectingStep.UNVETTED_UNION -> LineTable.INTEGRATION
                    else -> LineTable.FILTERED
                },
            )
        }
        val ordered = mergeOrder(mapDir, recaptured, decoded, datesTheMap, readable)
        val (positions, firstTouches, namedTouches, modes, resourceTouches) = ordered
        val (jarTouches, missTouches, debugTouches, metadataFirstTouches, metadataNamedTouches) = ordered.drop(5)
        val (discoveryTouches, unobservedCauses, listingTouches, internalsReached) = ordered.drop(10)

        // Read before any write: its stamp names the records this capture merges with.
        val recordedJacoco = readJacocoVersion(mapDir)
        val loaded = readUnion(mapDir, selecting, datesTheMap, wholeTask, jvmCount(workers), loadedScope, notWholeTask)
        requireAlone()
        beforeWriting()
        mapDir.mkdirs()
        // Version marker off first, back on last: each write is atomic but the set is not, and
        // MapReader refuses an unversioned map, so an interrupted decode forces a full run. The digest
        // goes with it: until the new one is written, these files must not pass for the old map.
        File(mapDir, AgentContract.MAP_DIGEST_FILE).delete()
        File(mapDir, MAP_SCHEMA_VERSION_FILE).delete()
        writeRows(File(mapDir, COVERAGE_FILE), merged)
        writeRows(File(mapDir, POSITIONS_FILE), positions)
        writeRows(File(mapDir, FIRST_TOUCH_FILE), firstTouches)
        writeRows(File(mapDir, NAMED_TOUCH_FILE), namedTouches)
        writeRows(File(mapDir, METADATA_FIRST_TOUCH_FILE), metadataFirstTouches)
        writeRows(File(mapDir, METADATA_NAMED_TOUCH_FILE), metadataNamedTouches)
        writeRows(File(mapDir, JVM_MODE_FILE), modes)
        writeRows(File(mapDir, DISCOVERY_TOUCH_FILE), discoveryTouches)
        writeRows(File(mapDir, UNOBSERVED_CAUSE_FILE), unobservedCauses)
        writeRows(File(mapDir, JDK_INTERNALS_FILE), internalsReached)
        writeRows(File(mapDir, RESOURCE_TOUCH_FILE), resourceTouches)
        writeRows(File(mapDir, JAR_TOUCH_FILE), jarTouches)
        writeRows(File(mapDir, MISS_TOUCH_FILE), missTouches)
        writeRows(File(mapDir, LISTING_TOUCH_FILE), listingTouches)
        val decodedJvms = jvms.map { it.first }
        val retainedJvms = positions.map { Tsv.split(it).first() }.filterNot { it in decodedJvms }.distinct()
        val variableReads = variableReads(workers)
        val environmentDropped = EnvironmentFingerprint.write(
            mapDir, retainedJvms, decodedJvms, if (withReads == null) environment else withReads(variableReads?.mapTo(HashSet(), Tsv::unescape)),
        )
        val inputsDropped = TestInputs.write(
            mapDir, retainedJvms, decodedJvms,
            testInputs?.let {
                TestInputs.withBuiltReads(mapDir, it, resourceTouches, rootDir, classpathRecord?.entries?.mapNotNull { entry -> entry.file }, protection,
                    jvms = positions.map { row -> Tsv.split(row).first() })
            },
        )
        writeEnvironmentReads(mapDir, variableReads)
        writePropertyReads(mapDir, jvms, retainedJvms.toSet())
        writeJvmSeconds(mapDir, jvms, retainedJvms.toSet())
        writeScope(mapDir, includePackages)
        writeEffectiveScope(
            mapDir,
            effectiveScope,
            carriesOlderRecords = retained.isNotEmpty(),
            fullCapture = datesTheMap,
        )
        val unionDropped = writeLoaded(mapDir, loaded, loadedScope, unionFilter)
        writeCaptureCommit(mapDir, captureCommit, datesTheMap)
        // Only a capture that keeps no older record speaks for the whole map, dating or not.
        writeJacocoVersion(mapDir, jacocoVersion, recordedJacoco, replaces = retained.isEmpty(), positions)
        // After the capture commit, which every stamp names.
        writeDebugTouches(mapDir, positions, debugTouches)
        val stamp = captureCommit?.takeIf(String::isNotBlank)?.trim()
        if (lineTable == null || stamp == null) File(mapDir, LineTable.TABLE_FILE).delete()
        else LineTable.write(mapDir, lineTable, debugStamp(stamp, positions))
        // Its classes are the table's: a test class is in no report of the build's code.
        if (probes == null || keepsProbesUnder == null || lineTable == null || stamp == null ||
            runCatching { probes.write(mapDir, debugStamp(stamp, positions), jacocoVersion, unionFilter, keepsProbesUnder, { it in lineTable.rows }) }.isFailure
        ) File(mapDir, ProbeStore.FILE).delete()
        writeDigestTable(File(mapDir, LINE_DIGESTS_FILE), stamp?.let { lineDigests?.plus(DEBUG_TOUCH_STAMP to it) }, datesTheMap)
        writeConstants(mapDir, constants, datesTheMap)
        writeDigestTable(File(mapDir, CLASS_DIGESTS_FILE), classDigests, datesTheMap)
        writeDigestTable(File(mapDir, CONSTANT_FIELDS_FILE), stamp?.let { constantFields?.plus(DEBUG_TOUCH_STAMP to it) }, datesTheMap)
        writeDigestTable(File(mapDir, MASKED_DIGESTS_FILE), stamp?.let { maskedDigests?.plus(DEBUG_TOUCH_STAMP to it) }, datesTheMap)
        writeDigestTable(File(mapDir, UNORDERED_DIGESTS_FILE), stamp?.let { unorderedDigests?.plus(DEBUG_TOUCH_STAMP to it) }, datesTheMap)
        writeDigestTable(File(mapDir, ANNOTATION_DIGESTS_FILE), annotationDigests, datesTheMap)
        writeDigestTable(File(mapDir, METADATA_DIGESTS_FILE), metadataDigests, datesTheMap)
        val withReads = if (datesTheMap) withReadsByPath(classpathFiles, resourceTouches) else null
        writeDigestTable(File(mapDir, RESOURCE_DIGESTS_FILE), withReads?.mapKeys { Tsv.escape(it.key) }, datesTheMap)
        // The same gate: a record newer than the retained touches would compare a bump against them.
        if (datesTheMap) {
            val entries = File(mapDir, ClasspathRecord.FILE)
            val dirs = File(mapDir, ClasspathRecord.DIRS_FILE)
            if (classpathRecord == null) {
                entries.delete()
                dirs.delete()
            } else {
                ClasspathRecord.write(entries, dirs, classpathRecord)
            }
        }
        // Asked only by a dating capture: no other merges records.
        worktreeSnapshot?.let { observe ->
            val snapshot = File(mapDir, WorkingTree.SNAPSHOT_FILE)
            val moved = File(mapDir, WorkingTree.MOVED_FILE)
            val reobserved = observe()
            if (reobserved != null) {
                writeAtomically(moved, reobserved.moved)
                writeAtomically(snapshot, reobserved.undated)
            } else {
                snapshot.delete()
                moved.delete()
            }
        }
        requireAlone()
        writeAtomically(File(mapDir, MAP_SCHEMA_VERSION_FILE), "$MAP_SCHEMA_VERSION\n")
        val unattributable = captured.count { line ->
            val parts = line.split('	')
            parts.size >= 4 && parts[0] == OUTCOME_UNKNOWN && parts[2].isBlank()
        }
        val mapTestRecords = merged.filter { line ->
            val id = testIdOf(line)
            !id.startsWith(CLASS_SCOPED_RECORD_PREFIX) && id != UNATTRIBUTED_RECORD_ID
        }
        return Outcome(
            captured.size,
            merged.size,
            unionDropped = unionDropped,
            unattributable = unattributable,
            unprotectedDropped = environmentDropped || inputsDropped,
            mapUnattributable = mapTestRecords.count { line ->
                val parts = line.split('	')
                parts.size >= 4 && parts[2].isBlank()
            },
            mapTests = mapTestRecords.size,
            workers = jvmCount(workers),
        )
    }

    /** Another build ran the test task while this one's records were read. */
    class NotAlone(message: String) : RuntimeException(message)

    /**
     * The JVMs behind these record directories: a JVM that ran several test plans has one
     * directory per plan, and one loaded-class list and completion marker for all of them.
     */
    internal fun jvmCount(workers: List<File>): Int =
        workers.map { jvmDirectory(it.name) }.distinct().size

    private val PLAN_SUFFIX = Regex("""${Regex.escape(AgentContract.PLAN_DIR_SUFFIX)}([0-9]+)$""")

    /** The name of the JVM's first record directory, given any of its plans'. */
    private fun jvmDirectory(name: String): String = name.replace(PLAN_SUFFIX, "")

    /** Which of its JVM's test plans a record directory holds, from 1. */
    private fun planNumber(name: String): Long = PLAN_SUFFIX.find(name)?.groupValues?.get(1)?.toLongOrNull() ?: 1L

    /**
     * What a capture that does not date the map keeps of its records: the outcome of every test it
     * saw end without succeeding (failed, aborted or skipped), so a failing test runs until a capture
     * sees it pass. Their coverage and every other record stay as they were, so nothing in the map
     * describes a newer commit than its stamp; an outcome only ever runs a test. Such a test the map
     * does not hold is added with no coverage, which runs it as surely. Returns how many were marked.
     *
     * [failedClasses] are the classes the host's own report saw fail ([JUnitXmlFailures]). A test JVM
     * stopped before it wrote its batch (--fail-fast on Windows, where no shutdown hook runs) leaves
     * no record of its failure, so every test the map holds of such a class that reads as passing is
     * marked failed: by class, since the report's names are not test ids, and a test marked failed
     * only runs.
     */
    fun carryFailures(mapDir: File, failedClasses: Set<String> = emptySet()): Int {
        val failed = notPassed(mapDir)
        if (failed.isEmpty() && failedClasses.isEmpty()) return 0
        val existing = existingLines(mapDir, SettingsTable.currentSchema(mapDir))
        // No map of this version: every test runs anyway.
        if (existing.isEmpty()) return 0
        // The map holds ids escaped, the records' index as Tsv.split returned them.
        val idOf = { line: String -> Tsv.unescape(testIdOf(line)) }
        val held = existing.mapTo(HashSet(), idOf)
        // A class name bounded on both sides, so `com.acme.A` names neither `com.acme.AB` nor the
        // package `com.acme.A.b`; a following `$` is its own nested class, and counts.
        // One pattern for them all, so a run with many failing classes reads each line once.
        val reported = failedClasses.takeIf { it.isNotEmpty() }?.let { classes ->
            Regex("(?<![\\w.$])(?:" + classes.joinToString("|") { Regex.escape(it) } + ")(?![\\w.])")
        }
        var reportedOnly = 0
        val marked = existing.map { line ->
            val id = idOf(line)
            failed[id]?.let { outcome -> outcome + line.substring(line.indexOf('\t')) }
                ?: if (line.startsWith(OUTCOME_SUCCESSFUL + "\t") && reported?.containsMatchIn(id) == true) {
                    reportedOnly++
                    REPORTED_FAILED + line.substring(line.indexOf('\t'))
                } else {
                    line
                }
        } + failed.filterKeys { it !in held }.map { (id, outcome) -> Tsv.join(outcome, "0", "", id) }
        if (failed.isEmpty() && reportedOnly == 0) return 0
        // A name of this build's: two that ran at once may both come here.
        writeAtomically(File(mapDir, COVERAGE_FILE), File(mapDir, ChangeSetFile.overlapped(mapDir).name + ".tmp")) {
            for (line in marked) {
                it.write(line)
                it.write("\n")
            }
        }
        return failed.size + reportedOnly
    }

    /** One line for each of [rows], never all of them as one text, which a large suite's tables are too long for. */
    private fun writeRows(target: File, rows: Collection<String>) = writeAtomically(target) { out ->
        for (row in rows) {
            out.write(row)
            out.write("\n")
        }
    }

    /** The outcome a test is marked with when only the host's report saw its class fail. */
    private const val REPORTED_FAILED = "FAILED"

    /** Whether [carryFailures] has nothing to mark. */
    fun carriesNothing(mapDir: File, failedClasses: Set<String>): Boolean = failedClasses.isEmpty() && notPassed(mapDir).isEmpty()

    /** Whether this run's records hold a test that failed, and was not only skipped. */
    fun sawFailure(mapDir: File): Boolean = OUTCOME_FAILED in notPassed(mapDir).values

    /** The tests this run's records say did not pass, each with how it ended. */
    private fun notPassed(mapDir: File): Map<String, String> {
        val failed = LinkedHashMap<String, String>()
        val workers = recordsDir(mapDir).listFiles { f: File -> f.isDirectory && f.name.startsWith(WORKER_DIR_PREFIX) }.orEmpty().sortedBy(File::getName)
        // Of another version's columns nothing says which is the outcome.
        refuseForeignWorkers(workers)
        workers.forEach { worker ->
                File(worker, INDEX_FILE).takeIf(File::isFile)?.readLines().orEmpty().forEach { line ->
                    // sequence, durationNanos, byteCount, outcome, testId
                    val parts = Tsv.split(line)
                    if (parts.size != 5) return@forEach
                    val (outcome, testId) = parts[3] to parts[4]
                    val attributable = !testId.startsWith(CLASS_SCOPED_RECORD_PREFIX) && testId != UNATTRIBUTED_RECORD_ID
                    if (attributable && outcome != OUTCOME_SUCCESSFUL && outcome != OUTCOME_NOT_A_TEST) {
                        // Skipped by an assumption of its class and failed by an outer one: it failed.
                        failed.merge(testId, outcome) { first, next -> if (next == OUTCOME_FAILED) next else first }
                    }
                }
            }
        return failed
    }

    /**
     * The union of the variables this capture's workers read, beside the map for the explain task;
     * removed when any worker's reads were not observed, which the explain task then says.
     */
    private fun writeEnvironmentReads(mapDir: File, names: Set<String>?) {
        val target = File(mapDir, AgentContract.ENV_READS_FILE)
        if (names == null) target.delete() else writeAtomically(target, names.joinToString("") { "$it\n" })
    }

    /** The names of the variables [workers] read, each escaped as a line holds it; null when any worker's were not observed. */
    private fun variableReads(workers: List<File>): Set<String>? {
        val names = sortedSetOf<String>()
        for (worker in workers) {
            names += runCatching { File(worker, AgentContract.ENV_READS_FILE).takeIf(File::isFile)?.readLines() }.getOrNull()
                ?.filter(String::isNotEmpty) ?: return null
        }
        return names
    }

    /**
     * One row per JVM whose tests' system property reads were recorded: the [retainedJvms]' rows as
     * the map had them, and one for each JVM of this capture whose every test plan wrote its reads. A
     * JVM without a row was not recorded, so a file that cannot be written is removed rather than left stale.
     */
    private fun writePropertyReads(mapDir: File, decoded: List<Pair<String, List<File>>>, retainedJvms: Set<String>) {
        val file = File(mapDir, AgentContract.PROPERTY_READS_FILE)
        val retained = runCatching { file.takeIf(File::isFile)?.readLines() }.getOrNull().orEmpty()
            .filter { it.isNotBlank() && Tsv.split(it).first() in retainedJvms }
        val recorded = decoded.mapNotNull { (jvm, plans) ->
            val names = plans.flatMap { plan ->
                runCatching { File(plan, AgentContract.PROPERTY_READS_FILE).takeIf(File::isFile)?.readLines() }
                    .getOrNull() ?: return@mapNotNull null
            }
            Tsv.join(jvm, *names.filter(String::isNotEmpty).distinct().map(Tsv::unescape).toTypedArray())
        }
        runCatching { writeAtomically(file, (retained + recorded).sorted().joinToString("") { "$it\n" }) }
            .onFailure { file.delete() }
    }

    /**
     * Only a full capture may touch the constants (the [writeCaptureCommit] gate): a digest that
     * advances past the retained coverage would license a skip. Older values mismatch and force.
     */
    private fun writeConstants(mapDir: File, constants: Map<String, String>?, fullCapture: Boolean) {
        val file = File(mapDir, CONSTANTS_FILE)
        if (!fullCapture) {
            return
        }
        if (constants == null) {
            file.delete()
            return
        }
        writeAtomically(
            file,
            constants.entries.sortedBy { it.key }
                .joinToString(separator = "\n", postfix = "\n") { "${it.key}\t${it.value}" },
        )
    }

    /**
     * Same gate as [writeConstants]. An unfinished walk deletes the file rather than leaving the
     * old one, which keeps each table's no-schema-bump argument true.
     */
    private fun writeDigestTable(file: File, digests: Map<String, String>?, fullCapture: Boolean) {
        if (!fullCapture) {
            return
        }
        if (digests == null) {
            file.delete()
            return
        }
        writeAtomically(
            file,
            digests.entries.sortedBy { it.key }
                .joinToString(separator = "\n", postfix = "\n") { "${it.key}\t${it.value}" },
        )
    }

    /**
     * Reads [CLASS_DIGESTS_FILE], or null when there is no table this can vouch for. Stricter than
     * [readConstants] because a missing entry here selects fewer tests: a file without its final
     * newline (which [writeAtomically] always writes) or with a malformed line is refused whole.
     */
    fun readClassDigests(mapDir: File): Map<String, String>? =
        readDigestTable(File(mapDir, CLASS_DIGESTS_FILE))

    /**
     * Reads [LINE_DIGESTS_FILE] as strictly as [readClassDigests], or null when it is absent, torn, or
     * stamped with any commit but the map's capture commit.
     */
    fun readLineDigests(mapDir: File): Map<String, String>? {
        val table = readDigestTable(File(mapDir, LINE_DIGESTS_FILE)) ?: return null
        val commit = readCaptureStamp(mapDir) ?: return null
        if (table[DEBUG_TOUCH_STAMP] != commit) return null
        return table - DEBUG_TOUCH_STAMP
    }

    /** The map's [LineTable], or null when it has none that was written with the records it holds now. */
    fun readLineTable(mapDir: File): LineTable.Table? = LineTable.read(mapDir, recordsStamp(mapDir))

    /** The map's [ProbeStore], or null when it has none that was written with the records it holds now. */
    fun readProbeStore(mapDir: File): ProbeStore.Store? = ProbeStore.read(mapDir, recordsStamp(mapDir))

    /** Whether [readProbeStore] would find one. */
    fun hasProbeStore(mapDir: File): Boolean = ProbeStore.isCurrent(mapDir, recordsStamp(mapDir))

    /** What a table written with the records the map holds now is stamped with; null for a map without a commit. */
    internal fun recordsStamp(mapDir: File): String? = runCatching {
        val positions = File(mapDir, POSITIONS_FILE).readLines().filter(String::isNotBlank)
        readCaptureStamp(mapDir)?.let { debugStamp(it, positions) }
    }.getOrNull()

    private const val CHILD_TOUCH = TOUCH_ALL + "\t" + AgentContract.CHILD_PROCESS_STARTED

    /**
     * Whether [DEBUG_TOUCH_FILE] speaks for this map: present, and stamped with the map's capture
     * commit and the JVMs its positions hold now. A decode that did not write it (an older plugin's)
     * leaves a stamp that no longer matches.
     */
    fun debugTouchesCurrent(mapDir: File): Boolean = runCatching {
        val file = File(mapDir, DEBUG_TOUCH_FILE)
        if (!file.isFile) return false
        val stamp = file.bufferedReader().use { it.readLine() } ?: return false
        val commit = readCaptureStamp(mapDir) ?: return false
        val positions = File(mapDir, POSITIONS_FILE).takeIf(File::isFile)?.readLines()?.filter(String::isNotBlank) ?: return false
        stamp == debugStamp(commit, positions)
    }.getOrDefault(false)

    /** [DEBUG_TOUCH_FILE]'s first line for a map at [commit] whose positions are [positions]. */
    private fun debugStamp(commit: String, positions: List<String>): String {
        val jvms = positions.map { Tsv.split(it).first() }.distinct().sorted().joinToString("\n")
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(jvms.toByteArray(Charsets.UTF_8))
        return Tsv.join(DEBUG_TOUCH_STAMP, commit.trim(), digest.joinToString("") { "%02x".format(it) })
    }

    /** Rewrites [DEBUG_TOUCH_FILE] with [rows] under a fresh stamp; without a capture commit, removes it. */
    private fun writeDebugTouches(mapDir: File, positions: List<String>, rows: List<String>) {
        val file = File(mapDir, DEBUG_TOUCH_FILE)
        val commit = readCaptureStamp(mapDir)
        if (commit == null) {
            file.delete()
            return
        }
        writeAtomically(file, (listOf(debugStamp(commit, positions)) + rows).joinToString("") { "$it\n" })
    }

    /** Whether the map records which JVMs read which classpath files; see [RESOURCE_TOUCH_FILE]. */
    fun recordsResourceReads(mapDir: File): Boolean = File(mapDir, RESOURCE_TOUCH_FILE).isFile

    /** Reads [RESOURCE_DIGESTS_FILE] as strictly as [readClassDigests]; null forces. */
    fun readClasspathFiles(mapDir: File): Map<String, String>? =
        readClasspathFilesFrom(File(mapDir, RESOURCE_DIGESTS_FILE))

    /** Writes [digests] as [RESOURCE_DIGESTS_FILE] is written, to a file of the caller's. */
    fun writeClasspathFilesTo(file: File, digests: Map<String, String>) =
        writeDigestTable(file, digests.mapKeys { Tsv.escape(it.key) }, fullCapture = true)

    fun readClasspathFilesFrom(file: File): Map<String, String>? =
        readDigestTable(file)?.mapKeys { Tsv.unescape(it.key) }

    /** Reads [METADATA_DIGESTS_FILE] as strictly as [readClassDigests]; null counts every class as changed. */
    fun readMetadataDigests(mapDir: File): Map<String, String>? =
        readDigestTable(File(mapDir, METADATA_DIGESTS_FILE))

    /** Reads [ANNOTATION_DIGESTS_FILE] as strictly as [readClassDigests]; null forces. */
    fun readAnnotationDigests(mapDir: File): Map<String, String>? =
        readDigestTable(File(mapDir, ANNOTATION_DIGESTS_FILE))

    private fun readDigestTable(file: File): Map<String, String>? = runCatching {
        if (!file.isFile) return null
        val text = file.readText()
        if (text.isEmpty()) return emptyMap()
        if (!text.endsWith("\n")) return null
        // Only line breaks is an empty table (a module with no classes), not a torn one.
        val body = text.trimEnd('\n')
        if (body.isEmpty()) return emptyMap()
        val digests = mutableMapOf<String, String>()
        for (line in body.split('\n')) {
            val parts = line.split('\t', limit = 2)
            if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) return null
            digests[parts[0]] = parts[1]
        }
        digests
    }.getOrNull()

    /**
     * Reads [CONSTANT_FIELDS_FILE] as strictly as [readClassDigests]; null when there is none to vouch
     * for, or it is stamped with any commit but the map's capture commit.
     */
    fun readConstantFields(mapDir: File): Map<String, String>? {
        val fields = readDigestTable(File(mapDir, CONSTANT_FIELDS_FILE)) ?: return null
        val commit = readCaptureStamp(mapDir) ?: return null
        if (fields[DEBUG_TOUCH_STAMP] != commit) return null
        return fields - DEBUG_TOUCH_STAMP
    }

    /**
     * Reads [MASKED_DIGESTS_FILE] as strictly as [readClassDigests]; null when there is none to vouch
     * for, or it is stamped with any commit but the map's capture commit.
     */
    fun readMaskedDigests(mapDir: File): Map<String, String>? {
        val masked = readDigestTable(File(mapDir, MASKED_DIGESTS_FILE)) ?: return null
        val commit = readCaptureStamp(mapDir) ?: return null
        if (masked[DEBUG_TOUCH_STAMP] != commit) return null
        return masked - DEBUG_TOUCH_STAMP
    }

    /**
     * Reads [UNORDERED_DIGESTS_FILE] as strictly as [readClassDigests]; null when there is none to
     * vouch for, or it is stamped with any commit but the map's capture commit.
     */
    fun readUnorderedDigests(mapDir: File): Map<String, String>? {
        val unordered = readDigestTable(File(mapDir, UNORDERED_DIGESTS_FILE)) ?: return null
        val commit = readCaptureStamp(mapDir) ?: return null
        if (unordered[DEBUG_TOUCH_STAMP] != commit) return null
        return unordered - DEBUG_TOUCH_STAMP
    }

    /** Reads [CONSTANTS_FILE]. Empty when absent or unreadable, which forces as it always did. */
    fun readConstants(mapDir: File): Map<String, String> = runCatching {
        val file = File(mapDir, CONSTANTS_FILE)
        if (!file.isFile) return emptyMap()
        file.readLines()
            .mapNotNull { line ->
                val parts = line.split('	', limit = 2)
                if (parts.size == 2 && parts[0].isNotBlank()) parts[0] to parts[1] else null
            }
            .toMap()
    }.getOrElse { emptyMap() }

    /**
     * `jvm<TAB>seconds`: how long each JVM of the map ran, its start included, as its agent read it
     * at the end ([AgentContract.OVERHEAD_FILE]'s `jvmMs=`). A JVM whose agent wrote none has no row.
     * Plugin-private: only a budgeted recording's pick reads it, to cost a class recorded alone.
     */
    const val JVM_SECONDS_FILE = "jvm-seconds.tsv"

    /**
     * `jvm \t class`: the [FIRST_TOUCH_FILE] classes that JVM first touched during discovery,
     * before its test plan started; a class of its tests only when project code ran during
     * discovery, as only then does discovery date it. Plugin-private: the audit reads it to say what
     * widens selection.
     */
    const val DISCOVERY_TOUCH_FILE = "discovery-touch.tsv"

    /**
     * `jvm \t table \t sequence \t cause`: why that JVM's [FIRST_TOUCH_FILE] ([UNOBSERVED_FIRST]) or
     * [NAMED_TOUCH_FILE] ([UNOBSERVED_NAMED]) has a [FIRST_TOUCH_ANY] row, as of its earliest.
     * Plugin-private: the audit reads it, and the raw touches it comes from are cleared by the next run.
     */
    const val UNOBSERVED_CAUSE_FILE = "unobserved-cause.tsv"

    /**
     * `jvm \t class \t what`: each way that JVM's code was let into the JDK's class- or library-loading
     * internals ([AgentContract.TOUCH_JDK_INTERNALS]), with the test class that ran first after it was, empty
     * when none did. Plugin-private: the doctor reads it, and no selection does.
     */
    const val JDK_INTERNALS_FILE = "jdk-internals.tsv"

    /**
     * [JDK_INTERNALS_FILE] as the doctor names it: one line per test class, with the first of its ways. Null
     * when the map does not say: a release before the file wrote it, or it cannot be read. None without a map.
     */
    fun jdkInternalsReached(mapDir: File): List<String>? = runCatching {
        val file = File(mapDir, JDK_INTERNALS_FILE)
        if (!file.isFile && !File(mapDir, AgentContract.COVERAGE_FILE).isFile) emptyList() else file.readLines()
    }.getOrNull()?.filter(String::isNotBlank)?.map(Tsv::split)?.filter { it.size == 3 }
        ?.groupBy({ it[1] }, { it[2] })?.toSortedMap()
        ?.map { (test, ways) -> "${ways.min()} (${if (test.isEmpty()) "after the last test" else "in $test, or before it"})" }

    /** An [UNOBSERVED_CAUSE_FILE] table: the first touches, which date every class but a test class. */
    const val UNOBSERVED_FIRST = "first"

    /** An [UNOBSERVED_CAUSE_FILE] table: the named touches, which date a test class. */
    const val UNOBSERVED_NAMED = "named"

    private fun writeJvmSeconds(mapDir: File, decoded: List<Pair<String, List<File>>>, retainedJvms: Set<String>) {
        val file = File(mapDir, JVM_SECONDS_FILE)
        val retained = file.takeIf(File::isFile)?.readLines().orEmpty()
            .filter { it.isNotBlank() && Tsv.split(it).first() in retainedJvms }
        val measured = decoded.mapNotNull { (jvm, plans) ->
            // Each plan wrote the JVM's uptime at its own end, so the longest is the JVM's.
            val millis = plans.mapNotNull { plan ->
                File(plan, AgentContract.OVERHEAD_FILE).takeIf(File::isFile)
                    ?.let { runCatching { it.readText() }.getOrNull() }
                    ?.let { line -> JVM_MILLIS.find(line)?.groupValues?.get(1)?.toLongOrNull() }
            }.maxOrNull() ?: return@mapNotNull null
            Tsv.join(jvm, (millis / 1000.0).toString())
        }
        runCatching { writeAtomically(file, (retained + measured).sorted().joinToString("") { "$it\n" }) }
            .onFailure { file.delete() }
    }

    private val JVM_MILLIS = Regex("""(?:^|\s)jvmMs=(\d+)""")

    /** Unscoped writes no file: empty must keep meaning "we do not know". */
    private fun writeScope(mapDir: File, includePackages: List<String>) {
        val file = File(mapDir, SCOPE_FILE)
        if (includePackages.isEmpty()) {
            file.delete()
        } else {
            writeAtomically(file, includePackages.joinToString("\n", postfix = "\n"))
        }
    }

    /**
     * Records the scopes every record in the map was captured under. A full capture replaces the
     * file, any other run appends its scope, and a run that could not read its scope deletes it.
     *
     * A full capture keeps no test record it did not re-observe (see [decode]), so its scope speaks
     * for the map's tests.
     */
    private fun writeEffectiveScope(
        mapDir: File,
        serialized: String?,
        carriesOlderRecords: Boolean,
        fullCapture: Boolean,
    ) {
        val file = File(mapDir, EFFECTIVE_SCOPE_FILE)
        val previous = if (file.isFile) runCatching { file.readText() }.getOrNull() else null
        if (serialized == null) {
            file.delete()
            return
        }
        val content = when {
            fullCapture || !carriesOlderRecords -> serialized
            previous == null -> null
            previous.contains(serialized.trim()) -> previous
            else -> previous.trimEnd() + "\n" + serialized
        }
        if (content == null) {
            // Older records, and no record of the scope they were captured under.
            file.delete()
        } else {
            writeAtomically(file, content)
        }
    }

    /** The loaded-class union of a run: its [names], or why there is [none]. With neither, the map keeps its own. */
    private class Union(val names: Set<String>?, val none: String?)

    /**
     * The loaded-class union from a full run. A narrowed selecting run contributes
     * nothing and keeps the union: a narrowed set looks exactly like a complete one and would make
     * the selector skip more. A selecting run that ran everything and dates the map replaces it,
     * or discards it: the union must describe the commit the map is stamped with, or a class
     * added since would be absent from it for no reason a test could answer for.
     *
     * Read before the map is touched: it is the longest read of a recording in isolation, and one
     * that fails then costs no map.
     */
    private fun readUnion(
        mapDir: File,
        selecting: Boolean,
        datesTheMap: Boolean,
        wholeTask: Boolean,
        workers: Int,
        loadedScope: List<String>,
        notWholeTask: String,
    ): Union {
        val directory = loadedDir(mapDir)
        val perWorker = directory
            .listFiles { f: File -> f.isFile && f.name.startsWith(LOADED_WORKER_PREFIX) && f.name.endsWith(LOADED_WORKER_SUFFIX) }
            .orEmpty()
        // Completion markers, not lists: a --fail-fast JVM writes a list but does not finish.
        val completed = directory
            .listFiles { f: File -> f.isFile && f.name.endsWith(COMPLETE_SUFFIX) }
            .orEmpty()

        val trustworthy = wholeTask &&
            (!selecting || datesTheMap) &&
            loadedScope.isNotEmpty() &&
            perWorker.size == workers &&
            completed.size == workers

        if (!trustworthy) {
            if (selecting && !datesTheMap) {
                // The union still describes the full run it came from.
                return Union(names = null, none = null)
            }
            return Union(
                names = null,
                none = when {
                    !wholeTask -> notWholeTask
                    loadedScope.isEmpty() -> "no package of the build's own sources was found to scope it to"
                    perWorker.size != workers -> "${perWorker.size} of its $workers test JVMs listed the classes they loaded"
                    else -> "${completed.size} of its $workers test JVMs finished"
                },
            )
        }

        // Filtered here, not at capture, so the complete set speaks for the stored scope. One list at a
        // time: each holds every class its JVM loaded, and a recording in isolation has one per test class.
        val names = sortedSetOf<String>()
        for (list in perWorker) {
            list.forEachLine { line ->
                val name = line.trim()
                if (name.isNotEmpty() && loadedScope.any { inPackage(name, it) }) names += name
            }
        }
        if (names.isEmpty()) return Union(names = null, none = "its test JVMs loaded no class of the build's own packages")
        return Union(names, none = null)
    }

    /** Replaces the map's union with [union]. Returns why the map has none now, or null where it has one. */
    private fun writeLoaded(mapDir: File, union: Union, loadedScope: List<String>, unionFilter: String?): String? {
        // Run scratch, one unfiltered list per test JVM; the union is what the map keeps.
        loadedDir(mapDir).deleteRecursively()
        val names = union.names
        if (names == null) {
            if (union.none != null) discardUnion(mapDir)
            return union.none
        }

        // Provenance last, and removed first: a reader that finds no provenance refuses the union,
        // so an interrupted write leaves it untrusted rather than half-described.
        File(mapDir, LOADED_PROVENANCE_FILE).delete()
        writeAtomically(File(mapDir, LOADED_FILE), names.joinToString("\n", postfix = "\n"))
        writeAtomically(File(mapDir, LOADED_SCOPE_FILE), loadedScope.joinToString("\n", postfix = "\n"))
        writeAtomically(File(mapDir, LOADED_PROVENANCE_FILE), MapReader.loadedProvenance(unionFilter) + "\n")
        return null
    }

    private fun inPackage(className: String, prefix: String) =
        className == prefix || className.startsWith("$prefix.")

    /** Drops the union: one the run cannot vouch for would make a selecting run skip too much. */
    private fun discardUnion(mapDir: File) {
        File(mapDir, LOADED_PROVENANCE_FILE).delete()
        File(mapDir, LOADED_FILE).delete()
        File(mapDir, LOADED_SCOPE_FILE).delete()
    }

    /** The map as it stands, or nothing when it is not [readable], as one of another schema version is not. */
    private fun existingLines(mapDir: File, readable: Boolean): List<String> {
        if (!readable) return emptyList()
        return File(mapDir, COVERAGE_FILE).takeIf(File::isFile)
            ?.readLines()
            ?.filter(String::isNotBlank)
            .orEmpty()
    }

    /** Refuses the whole capture, not one worker, when records lack this version's stamp. */
    private fun refuseForeignWorkers(workers: List<File>) {
        workers.forEach { worker ->
            val index = File(worker, INDEX_FILE)
            // An agent killed between creating the index and stamping it leaves no records.
            if (!index.isFile || index.length() == 0L) return@forEach
            val stamped = File(worker, RAW_SCHEMA_VERSION_FILE).takeIf(File::isFile)?.readText()?.trim()
            if (stamped != "$RAW_SCHEMA_VERSION") {
                throw IOException(
                    "$worker holds records written by schema version ${stamped ?: "unknown"}, but " +
                        "this decoder reads version $RAW_SCHEMA_VERSION. Refusing to merge them: the " +
                        "columns may not mean the same thing. Delete ${worker.parentFile} and run " +
                        "the suite again."
                )
            }
        }
    }

    /** A record is keyed by its test id, the last tab-separated field. */
    private fun testIdOf(line: String): String = line.substringAfterLast('\t')

    /** The JUnit Platform's own name for a failed test, as the agent records it. */
    private const val OUTCOME_FAILED = "FAILED"

    /**
     * Rewrites [OUTCOME_FLAKY] every passing and failing line of a test whose records in this
     * capture hold both, as a test retried in a later round does. Each line keeps its own coverage,
     * and the rule reads no order between the lines: a test that passed and then failed is no more
     * known to pass than one that failed and then passed. Class-scoped and unattributed ids are left
     * alone, since several windows legitimately share one.
     */
    private fun markFlaky(lines: List<String>): List<String> {
        val outcome = { line: String -> line.substringBefore('\t') }
        val flaky = lines
            .filter { line ->
                val id = testIdOf(line)
                !id.startsWith(CLASS_SCOPED_RECORD_PREFIX) && id != UNATTRIBUTED_RECORD_ID
            }
            .groupBy(::testIdOf, outcome)
            .filterValues { OUTCOME_SUCCESSFUL in it && OUTCOME_FAILED in it }
            .keys
        if (flaky.isEmpty()) return lines
        return lines.map { line ->
            val was = outcome(line)
            if (testIdOf(line) in flaky && (was == OUTCOME_SUCCESSFUL || was == OUTCOME_FAILED)) {
                OUTCOME_FLAKY + line.substring(was.length)
            } else {
                line
            }
        }
    }

    /**
     * The one sequence of a JVM's records over the test plans it ran, each numbering its own from 1.
     *
     * In a JVM that ran [several] plans it also moves what was touched outside every test back into
     * the class that ran before it: a teardown, or code still running between two plans, belongs to
     * that class as much as to the tests after it, and a map cannot say so later for an id that
     * names no class, for a file or a jar, or for the JVM's last class.
     */
    private class Timeline(private val several: Boolean) {
        /** The sequence the plan being read counts from. */
        private var offset = 0
        private var highest = 0

        /** Where a touch before the plan's first test is dated, once a test [ranBefore] the plan. */
        private var planStart = 0
        private var ranBefore = false

        /** The plan's first and last tests; null while it has none. */
        private var firstTest: Int? = null
        private var lastTest = 0
        private var plan = 0

        /** The tests that ran in a window of their own, by sequence. */
        private val windows = HashSet<Int>()

        /** For each test, where a touch after it and outside every test is dated. */
        private val datedAfter = java.util.TreeMap<Int, Int>()

        /** Each class's first test; an engine can run another class's tests between a class's own. */
        private val classStarts = HashMap<String, Int>()

        fun nextPlan() {
            plan++
            offset = highest
            firstTest?.let {
                planStart = afterPlan(it)
                ranBefore = true
            }
            firstTest = null
        }

        /** Whether a touch dated [at] came before the plan being read. */
        fun isBeforePlan(at: Int): Boolean = at <= offset

        /** Where the record the plan numbered [sequence] stands in the JVM. */
        fun position(sequence: Int): Int = offset + sequence

        /**
         * Where a touch after the plan's last test is dated: no later than the plan's [first] test,
         * since what closes with the plan (an engine's own resource, a suite's teardown) can belong
         * to any class of it.
         */
        private fun afterPlan(first: Int): Int = minOf(first, datedAfter.lastEntry().value)

        /** A record of the plan, all of them before any touch; [testId] is null for a window no test owns. */
        fun record(sequence: Int, testId: String?, passed: Boolean, hasWindow: Boolean) {
            if (!several) return
            val at = position(sequence)
            highest = maxOf(highest, at)
            if (testId == null) return
            if (hasWindow) windows += at
            if (firstTest == null) firstTest = at
            lastTest = at
            val classStart = classStarts.getOrPut(classOf(testId) ?: "plan $plan") { at }
            // One that did not pass may never have run (skipped, or failed with its container), so
            // the class before it may be the one whose teardown comes next.
            datedAfter[at] = if (passed) classStart else minOf(classStart, datedAfter.lowerEntry(at)?.value ?: 0)
        }

        /**
         * Where a touch the plan filed under its record [sequence] is dated: there, when a test made
         * it; otherwise at the first test of the class whose test was the last to pass before it.
         * Its whole class, because a teardown can depend on what any of its tests left behind. At the
         * JVM's start when tests ran before it and none passed; where it stands when none ran. After
         * the plan's last test, no later than its first ([afterPlan]). A [sequence] of 0 is the start
         * of the plan.
         *
         * What a test touched first stays that test's even if its class's teardown touches it again,
         * as in a JVM with one plan: the agent keeps a first touch only.
         */
        fun touched(sequence: Int): Int {
            if (!several) return sequence
            if (sequence <= 0) return planStart
            val at = position(sequence)
            if (at in windows) return at
            val first = firstTest
            return when {
                first == null || at <= first -> if (ranBefore) planStart else at
                at > lastTest -> afterPlan(first)
                else -> datedAfter.lowerEntry(at)?.value ?: planStart
            }
        }

        /**
         * What tells one test class's tests from the next one's: its class, or for an engine whose
         * ids name none the segment under the engine (a Vintage runner). A Platform suite counts as
         * one class, since its own teardown runs after all its members. Null when the segment under
         * the engine is the test itself; the tests of such a plan count as one class.
         */
        private fun classOf(testId: String): String? {
            val underEngine = testId.indexOf("]/[")
            val beneath = if (underEngine < 0) -1 else testId.indexOf("]/[", underEngine + 1)
            val outermost = if (beneath < 0) null else testId.substring(0, beneath + 1)
            return if (testId.startsWith("[suite:", underEngine + 2)) outermost else TestClassIds.scopeOf(testId) ?: outermost
        }
    }

    /** One JVM's decoded records, where each test ran, and when each class first arrived. */
    private class WorkerRecords(
        val lines: List<String>,
        /** `jvm \t sequence \t testId` rows. */
        val positions: List<String>,
        /** `jvm \t sequence \t class` rows, one per class. */
        val firstTouches: List<String>,
        /** As [firstTouches], counting only what can reach a test class from outside its own tests. */
        val namedTouches: List<String>,
        /** The `jvm \t mode` row. */
        val mode: String,
        /** The ids of windows no test owns whose blob could not be read. */
        val unreadUnowned: Set<String> = emptySet(),
        /** `jvm \t sequence \t kind \t path` rows; see [RESOURCE_TOUCH_FILE]. */
        val resourceTouches: List<String> = emptyList(),
        /** `jvm \t sequence \t module` rows; see [JAR_TOUCH_FILE]. */
        val jarTouches: List<String> = emptyList(),
        /** `jvm \t sequence \t directory` rows; see [MISS_TOUCH_FILE]. */
        val missTouches: List<String> = emptyList(),
        /** `jvm \t sequence \t class` rows; see [DEBUG_TOUCH_FILE]. */
        val debugTouches: List<String> = emptyList(),
        /** `jvm \t sequence \t class` rows; see [METADATA_FIRST_TOUCH_FILE]. */
        val metadataFirstTouches: List<String> = emptyList(),
        /** `jvm \t sequence \t class` rows; see [METADATA_NAMED_TOUCH_FILE]. */
        val metadataNamedTouches: List<String> = emptyList(),
        /** `jvm \t class` rows; see [DISCOVERY_TOUCH_FILE]. */
        val discoveryTouches: List<String> = emptyList(),
        /** At most one `jvm \t table \t sequence \t cause` row per table; see [UNOBSERVED_CAUSE_FILE]. */
        val unobservedCauses: List<String> = emptyList(),
        /** `jvm \t sequence \t kind \t value` rows; see [LISTING_TOUCH_FILE]. */
        val listingTouches: List<String> = emptyList(),
        /** `jvm \t class \t what` rows; see [JDK_INTERNALS_FILE]. */
        val internalsReached: List<String> = emptyList(),
    )

    /**
     * Engines known to instantiate the test classes they run and to build their tests from those
     * classes alone. Under any other engine, discovery may have turned one test class's metadata
     * into another class's tests, so no test class of that JVM is dated by named touches alone.
     */
    private val ENGINES_THAT_OWN_THEIR_CLASSES = setOf(
        "junit-jupiter", "junit-vintage", "junit-platform-suite", "junit4", "testng",
        "spock", "kotest", "archunit", "jqwik",
    )

    private val ENGINE = Regex("""\[engine:([^\]]*)]""")

    /**
     * Whether every engine [testId] names is one of them, and it names one. A Platform `@Suite` puts
     * its own engine before the one that builds and runs the test.
     */
    private fun engineOwnsItsClasses(testId: String): Boolean {
        val engines = ENGINE.findAll(testId).map { it.groupValues[1] }.toList()
        return engines.isNotEmpty() && engines.all { it in ENGINES_THAT_OWN_THEIR_CLASSES }
    }

    /** The binary names of the test classes that own a record: none for startup coverage. */
    internal fun ownersOf(testId: String): List<String> {
        if (testId == UNATTRIBUTED_RECORD_ID) return emptyList()
        // A class-scoped record names every class whose scope it was written under.
        return testId.removePrefix(CLASS_SCOPED_RECORD_PREFIX).split('|')
            .mapNotNull { TestClassIds.nameOf(TestClassIds.scopeOf(it)) }
    }

    private fun ownedBy(className: String, owner: String) =
        className == owner || className == owner + "Kt" || className.startsWith("$owner$")

    /**
     * Decodes the record directories of one JVM, one per test plan it ran, as one sequence: what a
     * plan loaded or read is there for every later plan's tests, and the agent records it once.
     */
    private fun decodeJvm(
        plans: List<File>,
        includePackages: List<String>,
        ownPackages: List<String>,
        jvm: String,
        isolated: Boolean,
        rootDir: File?,
        jarModules: Map<String, String>?,
        union: LineTable.Capture?,
        probes: ProbeStore.Builder?,
    ): WorkerRecords {
        val several = plans.size > 1 || planNumber(plans.first().name) > 1
        if (!several && !File(plans.single(), INDEX_FILE).isFile) {
            return WorkerRecords(emptyList(), emptyList(), emptyList(), emptyList(), Tsv.join(jvm, MODE_SHARED))
        }
        val timeline = Timeline(several)
        val inScope = { name: String -> includePackages.isEmpty() || includePackages.any { name.startsWith(it) } }
        // A file asked for by its path may spell the package's directories in another letter case, and be found by it.
        val fileInScope = { name: String -> includePackages.isEmpty() || includePackages.any { name.startsWith(it, ignoreCase = true) } }
        val own = { name: String -> ownPackages.isEmpty() || ownPackages.any { name.startsWith(it) } }
        val first = HashMap<String, Int>()
        // The same, leaving out metadata reads: what dates a class whose scan-visible declarations did not change.
        val firstOther = HashMap<String, Int>()
        val touch = { name: String, sequence: Int ->
            val at = timeline.touched(sequence)
            first.merge(name, at, ::minOf)
            firstOther.merge(name, at, ::minOf)
            Unit
        }
        val named = HashMap<String, Int>()
        val namedOther = HashMap<String, Int>()
        val touchNamed = { name: String, sequence: Int ->
            val at = timeline.touched(sequence)
            named.merge(name, at, ::minOf)
            namedOther.merge(name, at, ::minOf)
            Unit
        }
        val metadataRead = MetadataSink(
            first = { name, sequence -> first.merge(name, timeline.touched(sequence), ::minOf) },
            named = { name, sequence -> named.merge(name, timeline.touched(sequence), ::minOf) },
        )
        val positions = mutableListOf<String>()
        val lines = mutableListOf<String>()
        var unknownEngine = false
        // The outermost class of each test this JVM ran; null for a test id that names none.
        val testClasses = HashSet<String?>()
        val unreadUnowned = HashSet<String>()
        val read = HashMap<Pair<String, String>, Int>()
        val resource = { kind: String, path: String, sequence: Int ->
            read.merge(kind to path, timeline.touched(sequence), ::minOf)
            Unit
        }
        val reached = HashMap<String, Int>()
        val missed = HashMap<String, Int>()
        val listed = HashMap<Pair<String, String>, Int>()
        val listings = listingSink(rootDir, jarModules?.keys.orEmpty(), fileInScope) { kind, value, sequence ->
            listed.merge(kind to value, timeline.touched(sequence), ::minOf)
        }
        val debug = HashMap<String, Int>()
        val debugTouch = { name: String, sequence: Int -> debug.merge(name, timeline.touched(sequence), ::minOf); Unit }
        // Why every class counts as touched, per table, as of the earliest such touch.
        val unobserved = HashMap<String, Pair<Int, String>>()
        val unobservedAt = { table: String, sequence: Int, cause: String ->
            val at = timeline.touched(sequence)
            if (unobserved[table].let { it == null || at < it.first }) unobserved[table] = at to cause
        }
        // What was touched before the JVM's first test plan started, and whether project code ran there.
        var discoveryTouched = emptySet<String>()
        var projectCodeInDiscovery = false

        val internals = LinkedHashSet<String>()
        var expected = 1L
        for (worker in plans) {
            timeline.nextPlan()
            val number = planNumber(worker.name)
            // The first window of the plan that ran project code, or whose coverage could not be read.
            var firstRanProjectCode = Int.MAX_VALUE

            // sequence, durationNanos, byteCount, outcome, testId
            val records = File(worker, INDEX_FILE).takeIf(File::isFile)?.readLines().orEmpty().filter(String::isNotBlank)
                .map(Tsv::split).filter { it.size == 5 && it[0].toIntOrNull() != null }
            val ownsTest = { testId: String ->
                !testId.startsWith(CLASS_SCOPED_RECORD_PREFIX) && testId != UNATTRIBUTED_RECORD_ID
            }
            // The outermost class of each test of the plan, by the test's place in it.
            val classAt = java.util.TreeMap<Int, String>()
            // Before any touch is dated: one after the plan's last test is told by there being no later one.
            records.forEach { parts ->
                val sequence = parts[0].toInt()
                val exec = File(worker, EXEC_FILE_FORMAT.format(sequence))
                timeline.record(
                    sequence, parts[4].takeIf(ownsTest), passed = parts[3] == OUTCOME_SUCCESSFUL,
                    // One the engine never finished was closed with its container, whose teardown its window holds.
                    hasWindow = exec.length() > 0L && parts[3] != OUTCOME_UNKNOWN,
                )
            }
            records.mapNotNullTo(lines) { parts ->
                val sequence = parts[0].toInt()
                val exec = File(worker, EXEC_FILE_FORMAT.format(sequence))
                val testId = parts[4]
                val attributable = ownsTest(testId)
                // An unreadable blob makes a test UNKNOWN, which always runs, rather than leaving its
                // older record standing. A window no test owns has no outcome to spend, so it yields
                // no record and the older ones survive; see decode.
                val covered = coveredClasses(exec, union, probes?.let { { data -> it.add(testId, data) } })
                // A skipped test ran nothing. Any other test ran at least its own class.
                if (covered == null || attributable && covered.isEmpty() && parts[3] != OUTCOME_SKIPPED) union?.let { it.withoutCoverage++ }
                val classes = covered ?: if (attributable) emptySet() else {
                    unreadUnowned += testId
                    firstRanProjectCode = minOf(firstRanProjectCode, sequence)
                    return@mapNotNullTo null
                }
                val inScopeClasses = classes.filter(inScope)
                if (inScopeClasses.isNotEmpty()) firstRanProjectCode = minOf(firstRanProjectCode, sequence)
                inScopeClasses.forEach { touch(it, sequence) }
                // A class executed in some other class's window was reached from outside its own tests.
                val owners = ownersOf(testId)
                inScopeClasses.filter { name -> owners.none { ownedBy(name, it) } }.forEach { touchNamed(it, sequence) }
                // Empty is not "covers nothing" (e.g. Robolectric's sandboxed classloader): record the
                // test UNKNOWN so it always runs, instead of SUCCESSFUL and never selected again.
                if (attributable) {
                    positions += Tsv.join(jvm, timeline.position(sequence).toString(), testId)
                    testClasses += owners.firstOrNull()
                    owners.firstOrNull()?.let { classAt[sequence] = it }
                    // From its first test on, a test class's own code may have handed its Class to any
                    // later test. A named touch, unlike a position, outlives a recapture of its tests.
                    owners.firstOrNull()?.let { if (inScope(it)) touchNamed(it, sequence) }
                    if (!engineOwnsItsClasses(testId)) unknownEngine = true
                }
                val outcome = if (attributable && inScopeClasses.none(own)) OUTCOME_UNKNOWN else parts[3]
                Tsv.join(outcome, parts[1], inScopeClasses.sorted().joinToString(","), testId)
            }
            val jars = jarSink(
                jarModules,
                reach = { value, sequence -> reached.merge(value, timeline.touched(sequence), ::minOf) },
                miss = { value, sequence -> missed.merge(value, timeline.touched(sequence), ::minOf) },
            )
            // Asked of the file itself: the reader keeps the earliest cause alone, which may be another.
            if (union != null && File(worker, TOUCHES_FILE).isFile && File(worker, TOUCHES_FILE).useLines { all -> all.any { it.endsWith("\t$CHILD_TOUCH") } }) {
                union.childProcess = true
            }
            // A lookup that can reach every class reaches every jar too.
            val touchNamedAndJars = { name: String, sequence: Int ->
                touchNamed(name, sequence)
                if (name == FIRST_TOUCH_ANY) jars.all(sequence)
            }
            // The agent records a touch once per JVM, so what a plan failed to keep is in no other's.
            val lost = when {
                !several -> null
                number != expected -> "the records of the JVM's test plan $expected are missing"
                !File(worker, INDEX_FILE).isFile || !File(worker, PLAN_COMPLETE_FILE).isFile ->
                    "the records of the JVM's test plan $number are not complete"
                else -> null
            }
            if (lost != null) {
                unobservedAt(UNOBSERVED_FIRST, 0, lost)
                unobservedAt(UNOBSERVED_NAMED, 0, lost)
                touch(FIRST_TOUCH_ANY, 0)
                touchNamedAndJars(FIRST_TOUCH_ANY, 0)
                resource(RESOURCE_READ, FIRST_TOUCH_ANY, 0)
                listings.all(0)
                debugTouch(FIRST_TOUCH_ANY, 0)
            }
            val discovery = readTouches(
                worker, number, inScope, fileInScope, touch, touchNamedAndJars, resourceSink(rootDir, resource), jars, listings, debugTouch,
                metadataRead, unobservedAt,
                { what, sequence -> internals += Tsv.join(jvm, classAt.ceilingEntry(sequence)?.value.orEmpty(), what) },
            )
            // Project code that ran during discovery (a class orderer, a filter, a listener) was handed
            // every test class without a lookup by name, and may have kept what it read for later tests.
            if (discovery != null && firstRanProjectCode < discovery.planStartedAt) {
                discovery.touched.forEach { touchNamed(it, 0) }
                if (several) first.filterValues(timeline::isBeforePlan).keys.forEach { touchNamed(it, 0) }
                if (number == 1L) projectCodeInDiscovery = true
            }
            if (number == 1L) discoveryTouched = discovery?.touched.orEmpty()
            expected = number + 1
        }
        // From the JVM's own start, not a plan's, so past the timeline.
        if (unknownEngine) {
            if (unobserved[UNOBSERVED_NAMED].let { it == null || it.first > 0 }) {
                unobserved[UNOBSERVED_NAMED] = 0 to "a test ran on an engine not known to build its tests from their own class alone"
            }
            named[FIRST_TOUCH_ANY] = 0
            namedOther[FIRST_TOUCH_ANY] = 0
        }
        val rows = { touches: Map<String, Int> ->
            touches.entries.sortedBy { it.key }.map { (name, sequence) -> Tsv.join(jvm, sequence.toString(), name) }
        }
        // The rows a metadata read dated, each with the sequence of the class's first other touch.
        val metadataRows = { touches: Map<String, Int>, other: Map<String, Int> ->
            touches.entries.filter { (name, sequence) -> other[name].let { it == null || it > sequence } }
                .sortedBy { it.key }
                .map { (name, _) -> Tsv.join(jvm, other[name]?.toString() ?: NO_OTHER_TOUCH, name) }
        }
        // Checked, not assumed from the flag: a host that forks differently still gets the truth.
        val mode = if (isolated && testClasses.size <= 1 && null !in testClasses) MODE_ISOLATED else MODE_SHARED
        val kindRows = { touches: Map<Pair<String, String>, Int> ->
            touches.entries.sortedWith(compareBy({ it.key.first }, { it.key.second })).map { (key, sequence) ->
                Tsv.join(jvm, sequence.toString(), key.first, key.second)
            }
        }
        return WorkerRecords(
            lines, positions, rows(first), rows(named), Tsv.join(jvm, mode), unreadUnowned, kindRows(read),
            rows(reached), rows(missed), rows(debug), metadataRows(first, firstOther), metadataRows(named, namedOther),
            discoveryTouched
                .filter { name ->
                    name != FIRST_TOUCH_ANY &&
                        (projectCodeInDiscovery || testClasses.none { it != null && ownedBy(name, it) })
                }
                .sorted().map { Tsv.join(jvm, it) },
            listOfNotNull(
                first[FIRST_TOUCH_ANY]?.let { sequence ->
                    unobserved[UNOBSERVED_FIRST]?.let { Tsv.join(jvm, UNOBSERVED_FIRST, sequence.toString(), it.second) }
                },
                named[FIRST_TOUCH_ANY]?.let { sequence ->
                    unobserved[UNOBSERVED_NAMED]?.let { Tsv.join(jvm, UNOBSERVED_NAMED, sequence.toString(), it.second) }
                },
            ),
            kindRows(listed),
            internals.toList(),
        )
    }

    /** Where discovery ended, as the sequence of the first record after it, and what it touched. */
    private class Discovery(val planStartedAt: Int, val touched: Set<String>)

    /**
     * Feeds [firstTouch] what the JVM's test plan [plan] loaded or read, by the record it preceded, and
     * [touchNamed] the lookups and reads after discovery. Anything this cannot vouch for (no file,
     * no end marker, no plan start, a jar it cannot list, an observation the agent said was
     * incomplete) touches every class from that point, never none; it then returns null, and
     * otherwise what discovery touched. Before a later plan's start tests have run already, so what
     * was touched there is named as after it.
     */
    private fun readTouches(
        worker: File,
        plan: Long,
        inScope: (String) -> Boolean,
        /** [inScope] of a class a file's path names, which another letter case can. */
        fileInScope: (String) -> Boolean,
        firstTouch: (String, Int) -> Unit,
        touchNamed: (String, Int) -> Unit,
        resources: ResourceSink,
        jars: JarSink,
        listings: ListingSink,
        /** Where [DEBUG_TOUCH_FILE]'s rows go: a class name, [FIRST_TOUCH_ANY] or [DEBUG_RECORDED]. */
        debug: (String, Int) -> Unit,
        /** Where a reviewed reader's reads of class files go: first touches no other touch dates. */
        metadataRead: MetadataSink,
        /** Why every class counts as touched from a sequence on, by table: [FIRST_TOUCH_ANY]'s cause. */
        unobserved: (String, Int, String) -> Unit,
        /** Where [JDK_INTERNALS_FILE]'s rows go: evidence only, dating nothing. */
        internals: (what: String, sequence: Int) -> Unit,
    ): Discovery? {
        // Discovery loads and inspects every test class; what it did stays out of the named touches.
        var planStarted = plan > 1
        var startRecorded = false
        var planStartedAt = 0
        val discovered = HashSet<String>()
        val touch = { name: String, sequence: Int ->
            firstTouch(name, sequence)
            if (!startRecorded) discovered += name
        }
        // Whatever widens to every class widens to every file, and every class's lines, too.
        val both = { name: String, sequence: Int ->
            touch(name, sequence)
            touchNamed(name, sequence)
            if (name == FIRST_TOUCH_ANY) {
                resources.all(sequence)
                listings.all(sequence)
                debug(FIRST_TOUCH_ANY, if (planStarted) sequence else 0)
            }
        }
        // Before the plan started, at 0: a line number seen during discovery may have been kept for
        // any test of the JVM, and nothing else dates it.
        val debugged = { name: String, sequence: Int -> debug(name, if (planStarted) sequence else 0) }
        val file = File(worker, TOUCHES_FILE)
        val lines = runCatching { if (file.isFile) file.readLines() else null }.getOrNull()
        val all = { sequence: Int, cause: String ->
            unobserved(UNOBSERVED_FIRST, sequence, cause)
            unobserved(UNOBSERVED_NAMED, sequence, cause)
            both(FIRST_TOUCH_ANY, sequence)
        }
        if (lines == null || lines.lastOrNull { it.isNotBlank() } != TOUCHES_COMPLETE) {
            all(0, "the JVM's touches were not all written, as when it exited before its tests ended")
            return null
        }
        for (line in lines) {
            if (line.isBlank() || line == TOUCHES_COMPLETE) continue
            val parts = Tsv.split(line)
            val sequence = parts.getOrNull(0)?.toIntOrNull()
            if (parts.size != 3 || sequence == null) {
                all(0, "a line of the JVM's touches could not be read")
                return null
            }
            val named = { name: String -> if (inScope(name)) { touch(name, sequence); if (planStarted) touchNamed(name, sequence) } }
            if (parts[1] == TOUCH_LOOKUP && parts[2] == FIRST_TOUCH_ANY) {
                unobserved(UNOBSERVED_NAMED, if (planStarted) sequence else 0, "a class was looked up by a name that was not recorded")
            }
            if (parts[1] == TOUCH_READ) namesForPath(parts[2]).filter { !inScope(it) && fileInScope(it) }.forEach { name ->
                touch(name, sequence)
                if (planStarted) touchNamed(name, sequence)
                debugged(name, sequence)
            }
            when (parts[1]) {
                TOUCH_PLAN_STARTED -> if (!startRecorded) { startRecorded = true; planStarted = true; planStartedAt = sequence }
                TOUCH_LOADED -> if (inScope(parts[2])) touch(parts[2], sequence)
                TOUCH_DEFINED -> named(parts[2])
                TOUCH_LOOKUP -> if (parts[2] == FIRST_TOUCH_ANY) touchNamed(FIRST_TOUCH_ANY, if (planStarted) sequence else 0)
                    else named(binaryName(parts[2]))
                // No debug touch: the reader skips debug information, so no line number reached it.
                TOUCH_METADATA_READ -> namesForPath(parts[2]).filter(inScope).forEach { name ->
                    metadataRead.first(name, sequence)
                    if (!startRecorded) discovered += name
                    if (planStarted) metadataRead.named(name, sequence)
                }
                TOUCH_READ -> namesForPath(parts[2]).forEach { name ->
                    named(name)
                    if (inScope(name)) debugged(name, sequence)
                }
                TOUCH_STACKS_RECORDED -> debug(DEBUG_RECORDED, 0)
                TOUCH_STACK -> if (inScope(parts[2])) debugged(parts[2], sequence)
                TOUCH_STACK_ALL -> debugged(FIRST_TOUCH_ANY, sequence)
                TOUCH_RESOURCES_RECORDED -> resources.recorded()
                TOUCH_RESOURCE -> resources.read(RESOURCE_READ, parts[2], sequence)
                TOUCH_LOADER_MANIFEST -> resources.read(RESOURCE_LOADER, parts[2], sequence)
                TOUCH_JARS_RECORDED -> jars.recorded()
                TOUCH_JAR_REACHED -> jars.reached(parts[2], sequence)
                TOUCH_MISSED -> jars.missed(parts[2], sequence)
                TOUCH_LISTINGS_RECORDED -> listings.recorded()
                TOUCH_LISTED -> listings.directory(parts[2], sequence)
                TOUCH_LISTED_ARCHIVE -> listings.archive(parts[2], sequence)
                TOUCH_RESOURCE_NAME -> listings.name(parts[2], sequence)
                TOUCH_LISTINGS_LOST -> listings.all(sequence)
                TOUCH_JAR -> {
                    // Read whole by its own zip code: every entry of it. A jar outside the root holds
                    // no file the comparison hands over, so it reads none.
                    resources.archive(parts[2], sequence)
                    jars.opened(parts[2], sequence)
                    listings.archive(parts[2], sequence)
                    val entries = runCatching { archiveEntries(parts[2]) }.getOrNull()
                    if (entries == null) {
                        all(sequence, "a jar read whole could not be listed: ${parts[2]}")
                    } else {
                        entries.flatMap(::namesForPath).forEach { name ->
                            named(name)
                            if (inScope(name)) debugged(name, sequence)
                        }
                    }
                }
                TOUCH_ALL -> all(sequence, parts[2])
                TOUCH_JDK_INTERNALS -> internals(parts[2], sequence)
                else -> all(sequence, "a touch of a kind this plugin does not know: ${parts[1]}")
            }
        }
        if (!startRecorded) unobserved(UNOBSERVED_NAMED, 0, "the start of the test plan was not recorded")
        if (!startRecorded) touchNamed(FIRST_TOUCH_ANY, 0)
        return if (startRecorded) Discovery(planStartedAt, discovered) else null
    }

    /** Where [readTouches] reports a reviewed reader's reads of class files, which date first and named touches only. */
    private class MetadataSink(
        val first: (name: String, sequence: Int) -> Unit,
        val named: (name: String, sequence: Int) -> Unit,
    )

    /** Where [readTouches] reports the library module jars a JVM reached and the absent names it looked up. */
    private class JarSink(
        val recorded: () -> Unit,
        val reached: (path: String, sequence: Int) -> Unit,
        /** A jar opened by zip code other than the JDK's, which reaches it only when it is a module's. */
        val opened: (path: String, sequence: Int) -> Unit,
        val missed: (directory: String, sequence: Int) -> Unit,
        val all: (sequence: Int) -> Unit,
    )

    /**
     * Feeds [reach] and [miss] the rows of [JAR_TOUCH_FILE] and [MISS_TOUCH_FILE]: the
     * [JARS_RECORDED] row once the JVM says it records them, each jar by its module's identity, and
     * [FIRST_TOUCH_ANY] for a jar no module of [modules] is (the JVM was told of other jars) and for
     * everything the JVM could not observe. Without [modules] no touch is known.
     */
    private fun jarSink(modules: Map<String, String>?, reach: (String, Int) -> Unit, miss: (String, Int) -> Unit): JarSink {
        val all = { sequence: Int -> reach(FIRST_TOUCH_ANY, sequence); miss(FIRST_TOUCH_ANY, sequence) }
        if (modules == null) {
            all(0)
            return JarSink({}, { _, _ -> }, { _, _ -> }, { _, _ -> }, {})
        }
        return JarSink(
            recorded = { reach(JARS_RECORDED, 0); miss(JARS_RECORDED, 0) },
            reached = { path, sequence -> reach(modules[path] ?: FIRST_TOUCH_ANY, sequence) },
            opened = { path, sequence -> modules[path]?.let { reach(it, sequence) } },
            missed = miss,
            all = all,
        )
    }

    /** Where [readTouches] reports what a JVM listed, and the class files it asked for as resources. */
    private class ListingSink(
        val recorded: () -> Unit,
        val directory: (path: String, sequence: Int) -> Unit,
        val archive: (path: String, sequence: Int) -> Unit,
        val name: (name: String, sequence: Int) -> Unit,
        val all: (sequence: Int) -> Unit,
    )

    /**
     * Feeds [row] the rows of [LISTING_TOUCH_FILE]: the [LISTINGS_RECORDED] row once the JVM says it
     * records them, each directory and archive by its path relative to [rootDir], each resource name
     * that could be a class [inScope], and [FIRST_TOUCH_ANY] for what the JVM could not observe or this
     * cannot key. Without [rootDir] no listing is known.
     */
    private fun listingSink(
        rootDir: File?,
        /** The library jars the JVM was told of; one opened whole from outside [rootDir] is no listing. */
        libraries: Set<String>,
        inScope: (String) -> Boolean,
        row: (String, String, Int) -> Unit,
    ): ListingSink {
        val all = { sequence: Int ->
            listOf(LISTING_DIRECTORY, LISTING_ARCHIVE, LISTING_NAME).forEach { row(it, FIRST_TOUCH_ANY, sequence) }
        }
        if (rootDir == null) {
            all(0)
            return ListingSink({}, { _, _ -> }, { _, _ -> }, { _, _ -> }, {})
        }
        return ListingSink(
            recorded = { row(LISTINGS_RECORDED, "", 0) },
            directory = { path, sequence ->
                val key = if (path == FIRST_TOUCH_ANY) null else ClasspathFiles.keyOf(rootDir, path)
                row(LISTING_DIRECTORY, key?.ifEmpty { "." } ?: FIRST_TOUCH_ANY, sequence)
            },
            archive = { path, sequence ->
                val key = ClasspathFiles.keyOf(rootDir, path)
                if (key != null || path !in libraries) {
                    row(LISTING_ARCHIVE, key ?: path.replace(File.separatorChar, '/'), sequence)
                }
            },
            name = { name, sequence -> if (namesForPath(name).any(inScope)) row(LISTING_NAME, name, sequence) },
            all = all,
        )
    }

    /** Where [readTouches] reports the non-class files a JVM read. */
    private class ResourceSink(
        val recorded: () -> Unit,
        val read: (kind: String, path: String, sequence: Int) -> Unit,
        val archive: (path: String, sequence: Int) -> Unit,
        val all: (sequence: Int) -> Unit,
    )

    /**
     * Feeds [resource] the rows of [RESOURCE_TOUCH_FILE]: the [RESOURCE_RECORDED] row once the JVM
     * says it recorded its reads, each read by its path relative to [rootDir], and
     * [FIRST_TOUCH_ANY] for everything it could not observe or key. Without [rootDir] no read is
     * known: every file counts as read from the first record.
     */
    private fun resourceSink(rootDir: File?, resource: (String, String, Int) -> Unit): ResourceSink {
        if (rootDir == null) {
            resource(RESOURCE_READ, FIRST_TOUCH_ANY, 0)
            return ResourceSink({}, { _, _, _ -> }, { _, _ -> }, {})
        }
        return ResourceSink(
            // This agent records the source files a JVM opens among its reads; a map before it did not.
            recorded = { resource(RESOURCE_RECORDED, RESOURCE_RECORDED_SOURCES, 0) },
            read = { kind, path, sequence ->
                // The agent kept it as beneath the root; one this cannot key could be any file, as is one
                // the agent could not name.
                val key = if (path == FIRST_TOUCH_ANY) null else ClasspathFiles.keyOf(rootDir, path)
                if (key == null) resource(RESOURCE_READ, FIRST_TOUCH_ANY, sequence) else resource(kind, key, sequence)
            },
            archive = { path, sequence ->
                ClasspathFiles.keyOf(rootDir, path)?.let { resource(RESOURCE_READ, it, sequence) }
            },
            all = { sequence -> resource(RESOURCE_READ, FIRST_TOUCH_ANY, sequence) },
        )
    }

    private const val MAX_ARCHIVE_DEPTH = 8

    /**
     * Every entry name in the archive at [path] and in every archive nested in it, a jar in a war
     * or a zip in a jar, found by content. Null when nesting runs deeper than any real archive
     * does: what a scanner read there cannot be told.
     */
    private fun archiveEntries(path: String): List<String>? = ZipFile(path).use { zip ->
        val names = mutableListOf<String>()
        for (entry in zip.entries()) {
            names += entry.name
            if (entry.isDirectory || namesForPath(entry.name).isNotEmpty()) continue
            val nested = zip.getInputStream(entry).use { nestedEntries(it, 1) }
            names += nested ?: return null
        }
        names
    }

    private fun nestedEntries(input: InputStream, depth: Int): List<String>? {
        val buffered = input.buffered()
        buffered.mark(4)
        val signature = buffered.readNBytes(4)
        buffered.reset()
        if (!(signature.size == 4 && signature[0] == 'P'.code.toByte() && signature[1] == 'K'.code.toByte() &&
                signature[2].toInt() == 3 && signature[3].toInt() == 4)) {
            return emptyList()
        }
        if (depth > MAX_ARCHIVE_DEPTH) return null
        val names = mutableListOf<String>()
        val zip = ZipInputStream(buffered)
        while (true) {
            val entry = zip.nextEntry ?: break
            names += entry.name
            if (entry.isDirectory || namesForPath(entry.name).isNotEmpty()) continue
            names += nestedEntries(zip, depth + 1) ?: return null
        }
        return names
    }

    /**
     * `Foo`, `[Lcom.acme.Foo;`, `Lcom/acme/Foo;` or `com/acme/Foo` as the binary name
     * `com.acme.Foo`. Only a descriptor, a leading `L` with a trailing `;`, is unwrapped: `LoginTest`
     * in the default package is a name, not a descriptor.
     */
    private fun binaryName(name: String): String {
        val element = name.trimStart('[')
        val unwrapped = if (element.startsWith("L") && element.endsWith(";")) {
            element.substring(1, element.length - 1)
        } else {
            element
        }
        return unwrapped.replace('/', '.')
    }

    /**
     * Every class name a class or source file's path could stand for: each suffix of its directory
     * path, since where the class root ends is not recorded. The scope filter keeps the real one,
     * and a spare name can only select more.
     */
    internal fun namesForPath(path: String): List<String> {
        val normalised = path.replace('\\', '/')
        val extension = listOf(".class", ".java", ".kt", ".groovy", ".scala").firstOrNull(normalised::endsWith)
            ?: return emptyList()
        val segments = normalised.removeSuffix(extension).split('/').filter(String::isNotEmpty)
        return segments.indices.map { segments.subList(it, segments.size).joinToString(".") }
    }

    /**
     * The merged map's positions, first touches, named touches, JVM modes and resource reads: this
     * capture's, plus those of every retained test and of the JVMs they ran in. A capture that dates
     * the map retains no test, so it keeps only its own. Sorted, so an unchanged map writes the same
     * bytes.
     */
    private fun mergeOrder(
        mapDir: File,
        recaptured: Set<String>,
        decoded: List<WorkerRecords>,
        datesTheMap: Boolean,
        readable: Boolean,
    ): List<List<String>> {
        val existing = { name: String ->
            if (!readable) emptyList() else File(mapDir, name).takeIf(File::isFile)?.readLines()
                ?.filter(String::isNotBlank).orEmpty()
        }
        val retainedPositions = if (datesTheMap) {
            emptyList()
        } else {
            existing(POSITIONS_FILE).filter { Tsv.split(it).last() !in recaptured }
        }
        val retainedJvms = retainedPositions.mapTo(HashSet()) { Tsv.split(it).first() }
        // Nothing of an older map's tables is kept without its JVMs, so they are not read.
        val retained = { name: String ->
            if (retainedJvms.isEmpty()) emptyList() else existing(name).filter { Tsv.split(it).first() in retainedJvms }
        }
        return listOf(
            (retainedPositions + decoded.flatMap(WorkerRecords::positions)).distinct().sorted(),
            (retained(FIRST_TOUCH_FILE) + decoded.flatMap(WorkerRecords::firstTouches)).distinct().sorted(),
            (retained(NAMED_TOUCH_FILE) + decoded.flatMap(WorkerRecords::namedTouches)).distinct().sorted(),
            (retained(JVM_MODE_FILE) + decoded.map(WorkerRecords::mode)).distinct().sorted(),
            (retained(RESOURCE_TOUCH_FILE) + decoded.flatMap(WorkerRecords::resourceTouches)).distinct().sorted(),
            (retained(JAR_TOUCH_FILE) + decoded.flatMap(WorkerRecords::jarTouches)).distinct().sorted(),
            (retained(MISS_TOUCH_FILE) + decoded.flatMap(WorkerRecords::missTouches)).distinct().sorted(),
            (retained(DEBUG_TOUCH_FILE) + decoded.flatMap(WorkerRecords::debugTouches)).distinct().sorted(),
            (retained(METADATA_FIRST_TOUCH_FILE) + decoded.flatMap(WorkerRecords::metadataFirstTouches)).distinct().sorted(),
            (retained(METADATA_NAMED_TOUCH_FILE) + decoded.flatMap(WorkerRecords::metadataNamedTouches)).distinct().sorted(),
            (retained(DISCOVERY_TOUCH_FILE) + decoded.flatMap(WorkerRecords::discoveryTouches)).distinct().sorted(),
            (retained(UNOBSERVED_CAUSE_FILE) + decoded.flatMap(WorkerRecords::unobservedCauses)).distinct().sorted(),
            (retained(LISTING_TOUCH_FILE) + decoded.flatMap(WorkerRecords::listingTouches)).distinct().sorted(),
            (retained(JDK_INTERNALS_FILE) + decoded.flatMap(WorkerRecords::internalsReached)).distinct().sorted(),
        )
    }

    /** Class names with at least one executed probe; loaded-but-unexecuted does not count. */
    private fun coveredClasses(exec: File, union: LineTable.Capture?, keep: ((Collection<ExecutionData>) -> Unit)?): Set<String>? {
        // Absent or empty means nothing touched; unreadable returns null.
        if (!exec.isFile || exec.length() == 0L) return emptySet<String>().also { keep?.invoke(emptyList()) }
        val store = ExecutionDataStore()
        return runCatching {
            exec.inputStream().buffered().use { input ->
                ExecutionDataReader(input).apply {
                    setExecutionDataVisitor(store::put)
                    setSessionInfoVisitor(SessionInfoStore()::visitSessionInfo)
                    read()
                }
            }
            union?.let { store.contents.forEach(it::add) }
            keep?.invoke(store.contents)
            store.contents.filter(ExecutionData::hasHits).map { it.name.replace('/', '.') }.toSet()
        }.getOrNull()
    }

    /**
     * The map's [JACOCO_VERSION_FILE], or null when it has none, it cannot be read, or its stamp is
     * not the map's capture commit and the JVMs its positions hold now.
     */
    fun readJacocoVersion(mapDir: File): String? = runCatching {
        val recorded = File(mapDir, JACOCO_VERSION_FILE).takeIf(File::isFile)?.readLines() ?: return null
        val commit = readCaptureStamp(mapDir) ?: return null
        val positions = File(mapDir, POSITIONS_FILE).takeIf(File::isFile)?.readLines()?.filter(String::isNotBlank) ?: return null
        if (recorded.getOrNull(1) != debugStamp(commit, positions)) return null
        recorded.first().trim().takeIf(String::isNotEmpty)
    }.getOrNull()

    /**
     * [version] when it [replaces] the map's records, else the older of it and [recorded], the map's
     * before this capture; unknown on either side, or no capture commit to stamp, removes the file.
     */
    private fun writeJacocoVersion(
        mapDir: File, version: String?, recorded: String?, replaces: Boolean, positions: List<String>,
    ) {
        val file = File(mapDir, JACOCO_VERSION_FILE)
        val kept = if (replaces) version else recorded?.let { older -> version?.let { olderJacoco(older, it) } }
        val commit = readCaptureStamp(mapDir)
        if (kept.isNullOrBlank() || commit == null) {
            file.delete()
            return
        }
        writeAtomically(file, kept.trim() + "\n" + debugStamp(commit, positions) + "\n")
    }

    /** Whichever of [a] and [b] officially instruments the older Java; [a] on a tie. */
    private fun olderJacoco(a: String, b: String): String {
        fun java(v: String) = ClassFileSupport.jacocoJava(v)
        return if (java(b) < java(a)) b else a
    }

    /** Stamps the capture commit, or removes it when unknown: a stale one hides later changes. */
    private fun writeCaptureCommit(mapDir: File, commit: String?, datesTheMap: Boolean) {
        val file = File(mapDir, CAPTURE_COMMIT_FILE)
        // Only a run that observed the whole task may date the map; a partial run would declare
        // its untouched records current and switch off the widening that protects them.
        if (!datesTheMap) {
            return
        }
        if (commit.isNullOrBlank()) {
            file.delete()
            return
        }
        writeAtomically(file, commit.trim() + "\n")
    }
}
