package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.bytecode.DigestScan
import io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope
import io.github.zeuspizza.yoriwake.gradle.bytecode.Recordability
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.JUnitXmlFailures
import io.github.zeuspizza.yoriwake.gradle.capture.MapProvenance
import io.github.zeuspizza.yoriwake.gradle.capture.Schedule
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathRecord
import io.github.zeuspizza.yoriwake.gradle.capture.SelectionRecord
import io.github.zeuspizza.yoriwake.gradle.change.BuildsAtOnce
import io.github.zeuspizza.yoriwake.gradle.change.CaptureStart
import io.github.zeuspizza.yoriwake.gradle.change.CleanStart
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSetFile
import io.github.zeuspizza.yoriwake.gradle.change.ForcingPaths
import io.github.zeuspizza.yoriwake.gradle.change.InnerDirectories
import io.github.zeuspizza.yoriwake.gradle.change.ReadByPath
import io.github.zeuspizza.yoriwake.gradle.change.UncompiledSources
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import io.github.zeuspizza.yoriwake.gradle.change.classFileCeiling
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.LastRun
import io.github.zeuspizza.yoriwake.gradle.report.LeftOutTests
import io.github.zeuspizza.yoriwake.gradle.report.LeftOutTime
import io.github.zeuspizza.yoriwake.gradle.report.NativeImageIds
import io.github.zeuspizza.yoriwake.gradle.report.Observation
import io.github.zeuspizza.yoriwake.gradle.report.Outcomes
import io.github.zeuspizza.yoriwake.gradle.report.RunAnswers
import io.github.zeuspizza.yoriwake.gradle.report.RunHistory
import io.github.zeuspizza.yoriwake.gradle.report.Savings
import io.github.zeuspizza.yoriwake.gradle.report.SavingsRender
import io.github.zeuspizza.yoriwake.gradle.report.SettingsTable
import io.github.zeuspizza.yoriwake.gradle.report.SharedJvmAdvice
import io.github.zeuspizza.yoriwake.gradle.report.UnmatchedDeclarations
import io.github.zeuspizza.yoriwake.gradle.wiring.declinedLeftAloneMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.deleteLeftHandOff
import io.github.zeuspizza.yoriwake.gradle.wiring.develocityRefusalMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.fullRunMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.testWallMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.parallelRefusalMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.pendingClasspathFiles
import io.github.zeuspizza.yoriwake.gradle.wiring.pendingHead
import io.github.zeuspizza.yoriwake.gradle.wiring.pendingSnapshot
import io.github.zeuspizza.yoriwake.gradle.wiring.pendingStats
import io.github.zeuspizza.yoriwake.gradle.wiring.ranMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.runFilterMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.undatedRunMarker
import java.io.File

/**
 * Decodes a test run's records into the map the selector will read, after the run, whatever its
 * outcome. A run that captured nothing leaves the previous map untouched: an empty map would select
 * nothing. Shared by every host: each hands it what its own wiring decided about the run.
 */
internal class DecodeRun(
    private val taskPath: String,
    /** The applied or adopted scope, as package prefixes. */
    private val patterns: List<String>,
    private val selecting: Boolean,
    private val observing: Boolean,
    /** Whether the run was asked to select, and so leaves or removes a selection record. */
    private val asksSelection: Boolean,
    /** Whether the run leaves out what a selecting run's record lists as ran. */
    private val complementing: Boolean,
    private val wholeTask: Boolean,
    private val loadedScope: List<String>,
    private val datesTheMap: Boolean,
    private val undatedReason: String,
    private val effectiveScope: String?,
    private val isolated: Boolean,
    /** Whether `fullRunEveryBuilds` or `fullRunEveryDays` is set, so the decode keeps their count. */
    private val scheduleSet: Boolean,
    /** Where git runs. */
    private val rootDir: File,
    /** The map directory, read, merged and rewritten in place. */
    private val mapDir: File,
    /** The classpath the class-file ceiling reads. */
    private val facts: ClasspathView,
    /** The run's classes, asked only for a capture that dates the map. */
    private val taskArtifacts: () -> TaskArtifacts,
    /** The host's JUnit XML for the run, read for failures a stopped test JVM never recorded. */
    private val junitXml: File?,
    /** What the host prints after why a capture keeps no loaded-class union: what that costs, and until when. */
    private val unionDiscarded: String,
    private val logger: Log,
    /** Untracked paths the host's tools write, which leave the tree clean for the selection record. */
    private val buildState: (String) -> Boolean = { false },
    /** The directories whose untracked files are no change, from [WorkingTree.buildOutput]. */
    private val buildOutput: Collection<String> = emptyList(),
    /** Whether the run selected in optimistic mode, which prints its warning on every run. */
    private val optimistic: Boolean = false,
    /** Whether the build lists a full-run branch or sets a scheduled full run. */
    private val fullRunPolicy: Boolean = false,
    /**
     * Why the run was not the whole task, when [wholeTask] is false; empty says nothing, for a host
     * whose union is off by default.
     */
    private val notWholeTask: String = "",
    /** The digest of the build-script filter the run ran under; null when it ran unfiltered. */
    private val unionFilter: String? = null,
    /** The build's `stampedConstants`; a capture records masked digests while it declares any. */
    private val stampedConstants: List<String> = emptyList(),
    /** What the host captures, and so the likely cause, when a capture run recorded no coverage. */
    private val noCoverageCause: String = NO_COVERAGE_CAUSE,
    /**
     * The test task's project directory relative to [rootDir]: resolves a tag noted by a run that
     * refused before handing its test JVM the directory. Null leaves such a tag unchecked.
     */
    private val projectDir: String? = null,
    /** The command that explains this task's selection, named when an observing run could capture nothing. */
    private val explain: String = ForcingPaths.explainTask(taskPath),
    /** Whether `ideStateStrict` is on: a tracked IDE file touched during the capture is unknown. */
    private val ideStateStrict: Boolean = false,
    /**
     * Whether the decode writes the task's decision record from every test JVM's and prints its
     * summary, for a host that told the test JVMs to print none.
     */
    private val mergesDecisions: Boolean = false,
    /** The project's `secretNames`: the values whose digests the map may not hold in a form anybody can guess from. */
    private val secretNames: List<String> = emptyList(),
    /** Those of every project of the build, for the files of the root. */
    private val secretFiles: List<String> = secretNames,
    /**
     * Under `environmentReadsStrict`, what the test JVMs' environment was, which no file holds; null when it is off,
     * and answered null when the host cannot say.
     */
    private val environmentReads: (() -> EnvironmentFingerprint.Handed?)? = null,
    /** Whether the host's own reports show that this run ran no test; false where they cannot say. */
    private val noTestRan: () -> Boolean = { false },
    /** As [noTestRan], for a run that may have failed for it, such as one whose test JVM could not start. */
    private val noTestStarted: () -> Boolean = noTestRan,
    /** Whether an `alwaysRun` entry that matched no test here is a warning, or only said. */
    private val warnsOfUnmatchedPins: Boolean = true,
    /** Whether the build tool counts the test task or execution as failed. */
    private val taskFailed: Boolean = false,
    /** What the build tool said of the run that failing tests do not explain; see [LastRun.Run.unaccounted]. */
    private val unaccounted: () -> String? = { null },
    /** What narrowed this one run beside the build's own definition of the task, where no marker says it; null when nothing did. */
    private val filter: () -> String? = { null },
    /** Whether `narrowPlainRunners` is on, without which a selecting run off the JUnit Platform leaves nothing out. */
    private val narrowsPlainRunners: Boolean = false,
    /** Where whoever started this run reads what it answers, and the name there; null when nobody asked. See [RunAnswers]. */
    private val answers: Pair<File, String>? = null,
    /**
     * What a person runs to have yoriwake choose this task's tests, which [LeftOutTests] names after a run of
     * tests named by hand; null when `namedTestsHint` is off.
     */
    private val selectCommand: String? = null,
    /** What a person runs for the [Savings] report of this task's kept runs. */
    private val savingsCommand: String,
    /** The source directories the build declares, relative to [rootDir], where [facts] do not hold them. */
    private val sourceRoots: List<String> = emptyList(),
    /** What the build does with a failure. */
    private val failurePolicy: Outcomes.Policy = Outcomes.Policy(),
    /** The build tool, whose settings [SharedJvmAdvice] names. */
    private val host: Doctor.Host,
    /** Where the build tool's own process is given its heap. */
    private val heapSetting: String,
    /** Whether a budget is set beside `isolatedCapture`, and so holds once that is off. */
    private val budgetBeside: Boolean = false,
    /** Whether the build tool left some of the task's test classes out by their files, as Surefire's `excludes` do. */
    private val leavesClassesOut: Boolean = false,
    /** The digest the trusted-map list names for this map; null without a list, or when it names none. */
    private val listedDigest: String? = null,
    /** Under `carryCoverage`, how the build forks its test JVMs: a recording then keeps each record's probes. Null without it. */
    private val keepsProbesUnder: String? = null,
    /** Whether the task is an included build's, so its path is another task's where the build was started. */
    private val includedBuild: Boolean = false,
    /** Whether nothing in this build printed [SharedJvmAdvice]'s line yet; asked only by a task about to. */
    private val firstToAdvise: () -> Boolean,
    /** The feature version of the test JVMs' Java; null when the host cannot tell. */
    private val testJava: () -> Int? = { facts.testJvm() },
    /** Told that this run wrote a dated map, and whether there was none of the current schema before. */
    private val recorded: (first: Boolean) -> Unit = {},
) {

    /** The host's console, at its three levels. */
    interface Log {
        fun lifecycle(message: String)
        fun warn(message: String)
        fun info(message: String)
    }

    /** One warning per `yoriwake-depends-on:` tag this run's tests carry that matches no file. */
    private fun reportUnmatchedTags() {
        runCatching {
            val tags = UnmatchedDeclarations.tags(mapDir, projectDir).orEmpty()
            if (tags.isEmpty()) return
            val unmatched = UnmatchedDeclarations.unmatched(tags.map { it.resolved }, buildOutput) { ChangeDetection.rawGit(rootDir, it) }
            tags.filter { it.resolved in unmatched }.forEach { logger.warn(UnmatchedDeclarations.tagLine(taskPath, it, unmatched[it.resolved])) }
        }
    }

    /** What the map now holds of the build's secrets, by name, and what a new protection cost it. */
    private fun reportProtection(guessable: List<String>, withheld: List<String>, dropped: Boolean) {
        val names = guessable.distinct().sorted()
        if (names.isNotEmpty()) logger.lifecycle(
            "[yoriwake] $taskPath: the map holds a digest of ${names.size} ${if (names.size == 1) "value whose name looks" else "values whose names look"} " +
                "secret (${ValueDigests.listNames(names)}), which whoever reads the map can test a guess against. List a name in " +
                "secretNames to keep its value out, or set ${ValueDigests.KEY_VARIABLE} to compare it under a key."
        )
        // Not one a digest of is in the map all the same, among what build file edits are judged by.
        val hidden = (withheld - names.toSet()).distinct().sorted()
        if (hidden.isNotEmpty()) logger.lifecycle(
            "[yoriwake] $taskPath: of ${hidden.size} ${if (hidden.size == 1) "value whose name looks" else "values whose names look"} " +
                "secret (${ValueDigests.listNames(hidden)}) the map holds only whether it is set: a change to it runs no test, " +
                "or every test on each run where the text around it does not show where it ends. " +
                "Set ${ValueDigests.KEY_VARIABLE} to compare it."
        )
        if (dropped) logger.lifecycle(
            "[yoriwake] $taskPath: dropped what the map recorded of the environment and inputs of test JVMs this run did not " +
                "start, made before the current secretNames or ${ValueDigests.KEY_VARIABLE}; the next selecting run may run every test. " +
                "The next recording of the whole task replaces the digests of files too."
        )
    }

    /** The schedule's count, kept only when a limit is set; a failed write never fails the decode. */
    private fun recordSchedule(taskPath: String, fullRun: Boolean) {
        if (!scheduleSet) return
        Schedule.record(mapDir, fullRun)?.let { problem ->
            logger.warn(
                "[yoriwake] $taskPath could not record this run for the scheduled full run ($problem), " +
                    "so the scheduled full run may come later than configured."
            )
        }
    }

    fun run() {
        // Whatever lies beside the map is another build's, which may still be running, or a killed one's.
        if (!BuildsAtOnce.began(mapDir)) {
            deleteLeftHandOff(mapDir)
            if (observing) observe(taskPath, null, NO_WORK, null, null)
            return didNoWork()
        }
        // A declined run wrote no lists and leaves the map exactly as it was.
        val declined = develocityRefusalMarker(CoverageDecoder.recordsDir(mapDir)).isFile
        try {
            decodeRun()
        } finally {
            // This run's test JVMs' lists of loaded classes: scratch the decode reads, or not;
            // the union is what the map keeps.
            if (!declined) CoverageDecoder.loadedDir(mapDir).deleteRecursively()
            BuildsAtOnce.end(mapDir)
        }
    }

    private fun didNoWork() {
        // A build tool runs no task that has no test class, and the audit would then ask for a run that cannot help.
        val none = runCatching { Audit.TaskFacts.noTestClasses(facts.testOutputFiles()) }.getOrDefault(false)
        runCatching { Audit.TaskFacts.recordNoTests(mapDir, none) }
        val why = if (none) "has no test classes, so there is nothing to record" else "did no work; the map is left as it is"
        logger.info("[yoriwake] $taskPath $why")
        answer { dir, name -> RunAnswers.notRun(dir, name, taskPath, if (none) RunAnswers.Why.NO_TEST_CLASSES else RunAnswers.Why.SKIPPED) }
    }

    /** One that cannot be left is missed by whoever asked, who then takes the task for one that did not run. */
    private fun answer(leave: (File, String) -> Unit) {
        val (dir, name) = answers ?: return
        runCatching { leave(dir, name) }.onFailure { logger.warn("[yoriwake] $taskPath could not leave its answer in $dir ($it)") }
    }

    /**
     * After a run beside [other] that did not pass: which tests failed may have gone with the records the
     * other build cleared, and one the map says passed could be left out next.
     */
    private fun forgetMap(other: String, had: Boolean = SettingsTable.currentSchema(mapDir)) {
        if (had) unfinish(OVERLAPPED)
        logger.lifecycle(
            "[yoriwake] $taskPath: ${besideAnother(other)}, so this run's coverage was not kept" +
                if (had) "; as it did not pass, the next run runs every test." else "."
        )
    }

    /** Takes the map out of use for [why], which the next selecting run and the audit name. */
    private fun unfinish(why: String) {
        File(mapDir, AgentContract.MAP_DIGEST_FILE).delete()
        File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).delete()
        Audit.TaskFacts.recordDecodeRefusal(mapDir, why)
    }

    /**
     * Marks the tests this run saw fail or skip in the map it may leave, so that they run again. Returns
     * how many, or null where not every failure could be told: the map would say of a failing test that
     * it passes. [strict] asks for that: the records need not hold a class that failed outside its tests,
     * so a run that is not known to have passed needs a report written [since] it began, and one that is
     * known to have failed needs a failure in either.
     */
    private fun markFailures(strict: Boolean, since: Long = 0): Int? {
        val asked = strict && !BuildsAtOnce.passed(mapDir)
        if (asked && !JUnitXmlFailures.complete(junitXml, since)) return null
        // Read on its own: a report that cannot be read must not cost the failures the agent's
        // own records hold.
        val reported = if (strict && !asked) emptySet() else runCatching {
            JUnitXmlFailures.classes(junitXml, since) { report, problem ->
                logger.warn("[yoriwake] $taskPath could not read $report for failures ($problem)")
            }
        }.getOrElse { problem ->
            logger.warn("[yoriwake] $taskPath could not read the run's JUnit XML report for failures ($problem)")
            emptySet()
        }
        return runCatching {
            if (asked && reported.isEmpty() && !CoverageDecoder.sawFailure(mapDir)) {
                if (BuildsAtOnce.failed(mapDir) || unaccounted() != null) return null
            }
            // Asked first: marking failures leaves a map as good as it was, and one from elsewhere no better.
            val vouchedFor = !CoverageDecoder.carriesNothing(mapDir, reported) && MapProvenance.isVouchedFor(rootDir, mapDir, listedDigest)
            CoverageDecoder.carryFailures(mapDir, reported).also { if (it > 0) writeDigest(taskPath, vouchedFor) }
        }.getOrElse { problem ->
            logger.warn("[yoriwake] $taskPath could not mark this run's failures in the map ($problem)")
            null
        }
    }

    private fun besideAnother(other: String) =
        "another build ran this test task in this checkout at the same time ($other)" +
            if (!BuildsAtOnce.isElsewhere(other)) ""
            else ", or was killed on another machine or in a container: then delete ${ChangeSetFile.running(mapDir, other)}"

    private fun decodeRun() {
        // Taken before the marker goes: a report older than it is an earlier run's.
        val startedAt = ranMarker(CoverageDecoder.recordsDir(mapDir)).lastModified()
        val hadMap = SettingsTable.currentSchema(mapDir)
        if (selecting) Audit.TaskFacts.recordPlainNarrowed(mapDir)
        val marker = ranMarker(CoverageDecoder.recordsDir(mapDir))
        val fullRunMarker = fullRunMarker(CoverageDecoder.recordsDir(mapDir))
        val parallelRefused = parallelRefusalMarker(CoverageDecoder.recordsDir(mapDir))
        val develocityDeclined = develocityRefusalMarker(CoverageDecoder.recordsDir(mapDir))
        // Only this run's: a task that did no work leaves the last run's markers in place.
        val unconfirmed = if (marker.isFile) CoverageDecoder.unconfirmedWorkers(mapDir) else emptyMap()
        val datedSnapshot = pendingSnapshot(mapDir)
        val startStats = pendingStats(mapDir)
        // Read once and removed, so a later run never mistakes this run's walk for its own.
        val classpathFiles = pendingClasspathFiles(mapDir).let { file ->
            CoverageDecoder.readClasspathFilesFrom(file).also { runCatching { file.delete() } }
        }
        // The resolved classpath, read once and removed as the walk above.
        val classpathRecord = ClasspathRecord.read(ClasspathRecord.pending(mapDir), ClasspathRecord.pendingDirs(mapDir))
            .also { runCatching { ClasspathRecord.pending(mapDir).delete(); ClasspathRecord.pendingDirs(mapDir).delete() } }
        // The test JVMs read it as they ran; machine paths, so it never stays beside the map.
        val jarModules = File(mapDir, ClasspathRecord.MODULES_FILE).let { file ->
            ClasspathRecord.readModules(file).also { runCatching { file.delete() } }
        }
        // The test JVMs' alone, and machine paths too.
        runCatching { File(mapDir, InnerDirectories.FILE).delete() }
        // The environment the test JVMs started in, read once and removed as the walk above.
        val environment = EnvironmentFingerprint.readPending(mapDir)
            .also { runCatching { File(mapDir, EnvironmentFingerprint.PENDING_FILE).delete() } }
        // Taken whether or not this run writes the map, so it stays in memory no longer than it is needed.
        val handed = environmentReads?.invoke()
        // What the test task ran the tests with, read once and removed as the walk above.
        val testInputs = TestInputs.readPending(mapDir)
            .also { runCatching { File(mapDir, TestInputs.PENDING_FILE).delete() } }
        // The names whose values the two above hold as digests a reader can guess from, for one line below.
        val guessable = ValueDigests.takeGuessable(mapDir)
        val withheld = ValueDigests.takeWithheld(mapDir)
        val protection = ValueDigests.Protection(secretNames, ValueDigests.keyOrNull(), secretFiles)
        val pending = CaptureStart.Pending.decode(
            pendingHead(mapDir).takeIf(File::isFile)?.let { runCatching { it.readText() }.getOrNull() }
        )
        // Why the run cannot date the map, as its test task read its filter while executing. Over
        // the inputs below, which a reused configuration fixed before an IDE's test launcher added
        // its patterns. Read once and removed, as the walk above.
        val undatedAtExecution = undatedRunMarker(CoverageDecoder.recordsDir(mapDir)).let { file ->
            file.takeIf(File::isFile)?.let { runCatching { it.readText().trim() }.getOrDefault("") }
                .also { runCatching { file.delete() } }
        }
        val filterAtExecution = runFilterMarker(CoverageDecoder.recordsDir(mapDir)).let { file ->
            file.takeIf(File::isFile)?.let { runCatching { it.readText().trim() }.getOrDefault("").ifEmpty { "a filter that could not be read" } }
                .also { runCatching { file.delete() } }
        }
        // This run's pick of classes recorded alone, read once and removed: it becomes the map's
        // stamp only if this decode writes the map.
        val pick = IsolatedPick.takePending(mapDir)
        val testWall = testWallMarker(mapDir).let { file ->
            file.takeIf(File::isFile)?.let { runCatching { it.readText().trim().toDouble() }.getOrNull() }
                .also { runCatching { file.delete() } }
        }
        // What was read above may be the other build's.
        val other = BuildsAtOnce.other(mapDir)
        val datesTheMap = undatedAtExecution == null && other == null && this.datesTheMap
        val wholeTask = undatedAtExecution == null && this.wholeTask
        val undatedReason = undatedAtExecution ?: this.undatedReason
        // Before every return below, and only for a run that did work: one per task, every fork's rows summed.
        if (optimistic && marker.isFile) {
            // A decline the run made as it started (named tests, Develocity) ignored the mode.
            val declined = if (develocityDeclined.isFile) "Develocity declined it" else OptimisticWarning.declined(mapDir)
            logger.warn(
                declined?.let { "[yoriwake] $taskPath: optimistic mode was ignored: $it, so the run did not select." }
                    ?: OptimisticWarning.line(taskPath, OptimisticWarning.loosened(mapDir), fullRunPolicy)
            )
        }
        if (selecting && marker.isFile) {
            reportUnmatchedTags()
            // Only a report: one that cannot be read must not cost the decode.
            runCatching {
                for ((glob, pattern) in UnmatchedDeclarations.scopedPatterns(mapDir)) {
                    logger.warn(UnmatchedDeclarations.scopedPatternLine(taskPath, glob, pattern))
                }
            }
        }
        // Complement runs leave tests out too, and only one that did notes this.
        if (marker.isFile) runCatching { NativeImageIds.line(taskPath, mapDir)?.let(logger::warn) }
        // Before every return below, and before the selection record consumes the run's token.
        if (mergesDecisions && marker.isFile) mergeDecisions()
        // Before every return below, and before anything changes the map: it says how each failing test
        // ended when the map was recorded.
        val lastRun = if (startedByThisBuild(marker)) writeLastRun(pending, filterAtExecution, beside = other != null) else null
        val outcomes = lastRun?.outcomes
        if (lastRun != null) answer { dir, name -> RunAnswers.ran(dir, name, LastRun.fileIn(mapDir)) }
        // A run that recorded says nothing: whoever filters it knows. One asked for less than the suite may read as a pass.
        lastRun?.status?.takeIf { (asksSelection || complementing) && !it.kind.verifies }
            ?.let { logger.lifecycle("[yoriwake] $taskPath: ${it.statement}") }
        lastRun?.let(::reportTimeLeftOut)
        if (lastRun != null && LeftOutTests.mayTell(lastRun, beside = other != null)) reportLeftOut(lastRun)
        // Not a run that captured nothing on purpose: it kept the build's test JVMs. A complement run with nothing to leave out records.
        val capturedNothing = parallelRefused.isFile || develocityDeclined.isFile ||
            declinedLeftAloneMarker(CoverageDecoder.recordsDir(mapDir)).isFile ||
            complementing && ChangeSetFile.complementRecord(mapDir).isFile
        if (outcomes != null && !selecting && !capturedNothing) {
            reportFailedAlone(outcomes, pick?.classes?.keys.orEmpty())
        }
        // Before every return below, so each of them leaves a report of this run.
        if (observing) {
            // A parallel suite is never observed, so its line names what shows selection instead.
            val (note, instead) = when {
                develocityDeclined.isFile -> "Develocity declined this run" to null
                parallelRefused.isFile -> "in-JVM parallel execution is enabled, so nothing was captured" to explain
                unconfirmed.isNotEmpty() ->
                    "a test JVM found its tests may run concurrently, so nothing was captured" to explain
                // The verdicts and outcomes it would join may be the other's, or have gone with what that one cleared.
                other != null -> besideAnother(other) to null
                !marker.isFile -> NO_WORK to null
                else -> null to null
            }
            observe(taskPath, pending, note, instead, decided)
        }
        if (asksSelection && other != null) runCatching { SelectionRecord.afterOverlappedRun(mapDir) }
        // Before every return below. A run that did no work leaves the record of the run that did.
        if (asksSelection && marker.isFile) {
            recordSelection(taskPath, selecting, fullRunMarker.isFile)
        }
        // Before any marker below, which may be the other build's. A complement run marks no failure alone either.
        val complemented = ChangeSetFile.complementRecord(mapDir)
        // After the selection record, which says whether a complement run can complete this one.
        if (lastRun != null) keepRun(lastRun, startedClean(datedSnapshot, pending), complemented)
        if (other != null && !BuildsAtOnce.passed(mapDir) && !(complementing && complemented.isFile)) return forgetMap(other)
        // First: Develocity ran or chose this run's tests, and nothing of ours acted on it.
        if (develocityDeclined.delete()) {
            marker.delete()
            parallelRefused.delete()
            fullRunMarker.delete()
            logger.lifecycle(
                "[yoriwake] $taskPath: Develocity declined this run, so the map is left exactly as it was."
            )
            return
        }
        // Before the ran-marker check: this run did work but declined to capture, and a
        // decode would merge older records into a map it must not touch.
        if (parallelRefused.delete()) {
            // It ran tests, which the schedule counts: a flagged parallel suite selects through here.
            // As the main path below counts it: unfiltered, and every test when it selected.
            if (marker.delete()) recordSchedule(taskPath, fullRun = datesTheMap && (!selecting || fullRunMarker.delete()))
            logger.lifecycle(
                "[yoriwake] $taskPath: declined over in-JVM parallelism, so the map is left " +
                    "exactly as it was."
            )
            return
        }
        // As above, found by the test JVM itself: a setting the plugin did not see, such as one a
        // task action made, turned parallel execution on.
        if (unconfirmed.isNotEmpty()) {
            marker.delete()
            recordSchedule(taskPath, fullRun = datesTheMap && (!selecting || fullRunMarker.delete()))
            Audit.TaskFacts.recordParallelismUnconfirmed(mapDir, unconfirmed.values.first())
            logger.warn(
                "[yoriwake] $taskPath: ${unconfirmed.values.first()}, so nothing was captured and the map is " +
                    "left exactly as it was. Tests interleaved inside one JVM would blend their coverage."
            )
            return
        }
        // A complement run that left out what its record lists captured nothing on purpose, and the map
        // and the record stay as they are.
        if (complementing && complemented.isFile) {
            val commit = runCatching { SelectionRecord.stampOf(SelectionRecord.read(complemented.readText())).commit }.getOrNull()
            complemented.delete()
            if (marker.delete()) {
                fullRunMarker.delete()
                recordSchedule(taskPath, fullRun = false)
                logger.lifecycle(SelectionRecord.complemented(mapDir).line(taskPath, commit))
                return
            }
        }
        // The marker exists only when the test task actually executed; see ranMarker. Another build's decode takes it too.
        if (!marker.delete() && other == null) return didNoWork()
        // A declined run that left a map recorded in isolation alone captured nothing on purpose.
        val leftAlone = declinedLeftAloneMarker(CoverageDecoder.recordsDir(mapDir))
        if (leftAlone.isFile) {
            val reason = runCatching { leftAlone.readText().trim() }.getOrDefault("")
            leftAlone.delete()
            fullRunMarker.delete()
            // A declined run ran every test, which is what the schedule bounds, though the map stays as
            // it was; one that ran only the tests named for it did not.
            recordSchedule(taskPath, fullRun = datesTheMap)
            logger.lifecycle("[yoriwake] $taskPath: $reason")
            return
        }
        // Read here, not through a provider, which resolves before any task action runs.
        // A run that executed the whole suite dates the map even under `yoriwake.select`,
        // or the map's age would never reset.
        val executedEverything = fullRunMarker.delete()
        // The HEAD the tests saw, read before the build compiled anything; null when it could not be
        // read, which removes the stamp so the next run refuses. HEAD even on a dirty tree: the
        // working-tree snapshot beside the stamp covers what HEAD does not pin.
        val start = pending?.reading
        val now = CaptureStart.read(rootDir)
        val captureCommit = start?.head
        // Records span two commits once either moved, and no single diff covers both. A HEAD that
        // cannot be read now differs from the one read at the start. Without a start reading there
        // is nothing to compare, and the missing stamp is what keeps the next run safe.
        val startHead = if (start == null) now.head else start.head
        val headNow = now.head
        val headMoved = startHead != headNow
        val startReflogs = start?.reflogs ?: now.reflogs
        val reflogsNow = now.reflogs
        val reflogMoved = startReflogs != reflogsNow
        // Dated only if every test JVM finished: one that died mid-plan leaves older
        // records for tests it never reached.
        val unfinished = CoverageDecoder.unfinishedWorkers(mapDir)
        val observedEverything = datesTheMap && (!selecting || executedEverything)
        if (observedEverything && unfinished.isNotEmpty()) {
            logger.warn(
                "[yoriwake] $taskPath: ${CoverageDecoder.describeUnfinished(mapDir, unfinished)} did not finish its run (a test " +
                    "that exited the JVM, or a worker that was killed or crashed), so the map " +
                    "is not dated: the tests it never reached keep records from an older " +
                    "capture, and selection widens across every commit since the last " +
                    "complete one."
            )
        }
        val datesMap = observedEverything && unfinished.isEmpty() && !headMoved && !reflogMoved
        // Another build may have cleared this run's, or left its own.
        val hasWorkerRecords = other != null || CoverageDecoder.recordsDir(mapDir).listFiles().orEmpty()
            .any { it.isDirectory && it.name.startsWith(AgentContract.WORKER_DIR_PREFIX) }
        // Merged undated, these records would describe code the stamp's commit does not hold, and a
        // later change that undoes it would be in no diff. Kept, the map stays at one commit.
        if (!datesMap && hasWorkerRecords) {
            recordSchedule(taskPath, fullRun = false)
            val reason = when {
                // A narrowed selecting run is not a capture; it never meant to write the map.
                selecting && !executedEverything -> null
                other != null -> besideAnother(other)
                !datesTheMap -> undatedReason.ifEmpty { "the run was filtered" }
                unfinished.isNotEmpty() -> "${CoverageDecoder.describeUnfinished(mapDir, unfinished)} did not finish"
                headMoved -> "HEAD moved from ${startHead ?: "nothing"} to ${headNow ?: "something unreadable"} during the run"
                startReflogs.first != reflogsNow.first -> "HEAD's reflog changed during the run"
                startReflogs.second != reflogsNow.second -> "the stash's reflog changed during the run"
                else -> "the run could not be dated"
            }
            val failures = markFailures(strict = false)
            if (failures == null) {
                unfinish(UNMARKED)
                logger.warn("[yoriwake] $taskPath: as the map would say that they pass, the next selecting run runs every test.")
                return
            }
            val kept = if (failures == 0) "" else ", except that the $failures test(s) it saw fail or skip keep that outcome"
            if (reason == null) {
                logger.info("[yoriwake] $taskPath selected part of the suite, so its records were not kept$kept")
            } else {
                logger.lifecycle(
                    "[yoriwake] $taskPath: $reason, so this run's coverage was not kept and the map is " +
                        "as it was$kept."
                )
            }
            return
        }
        // Before the decode: one that fails leaves the older map, and one that is killed marks nothing any more.
        // Without records or a test JVM that ran, there is no failure to mark.
        val marked = if (!hadMap || !hasWorkerRecords && (selecting || BuildsAtOnce.noneEnded(mapDir) || runCatching(noTestStarted).getOrDefault(false))) 0
        else markFailures(strict = true, since = startedAt)
        // At once: the decode may be killed, and the test JVM would read the map as it is.
        if (marked == null) unfinish(UNMARKED)
        if (marked == null) logger.info("[yoriwake] $taskPath: which tests failed in this run, if any, could not all be told, so the older map is out of use until this one is written")
        // Recorded as stopped until it ends, so that an older failure never explains one that was killed.
        val refusedBefore = Audit.TaskFacts.read(mapDir).decodeRefused
        Audit.TaskFacts.recordDecodeRefusal(mapDir, Audit.TaskFacts.DECODE_STOPPED)
        val artifacts = if (datesMap) {
            runCatching { taskArtifacts() }.getOrNull()
        } else {
            null
        }
        if (!selecting) {
            // Recorded as usual; said now, so the full runs that follow are no surprise. This
            // capture dates the map, so the map is then recorded by this run's JaCoCo.
            artifacts?.let { runCatching { classFileCeiling(facts, it, facts.capturingJacocoVersion()) }.getOrNull() }?.let { ceiling ->
                logger.lifecycle(
                    "[yoriwake] $taskPath: selecting runs of this task will run every test " +
                        "(${ceiling.kind.token}): ${ceiling.cause}. ${ceiling.remedy}"
                )
            }
        }
        // Only a capture that dates the map writes them; read once for both tables.
        val constantFields = if (!datesTheMap) null else runCatching { artifacts?.constantFields() }.getOrNull()
        var readsKnown = true
        var wrote = false
        val outcome = runCatching {
            CoverageDecoder.decode(
                mapDir,
                // Every class's when the prefixes do not stand for the scope the agent had.
                patterns.takeIf { effectiveScope?.let(EffectiveScope::parse)?.keptBy(patterns) != false }.orEmpty(),
                selecting,
                wholeTask,
                loadedScope,
                captureCommit,
                datesMap,
                effectiveScope,
                // So a later run can ask whether a constant changed. Null records nothing:
                // a missing digest would read as a class declaring no constant.
                runCatching {
                    artifacts?.constantDigests()
                }.onFailure {
                    logger.warn(
                        "[yoriwake] $taskPath: could not record constants ($it); a change to a constant " +
                            "holder forces whenever the compiled classes cannot be compared, until the next capture succeeds"
                    )
                }.getOrNull(),
                // A digest of every class, so a later run can see changes `git diff`
                // cannot. Recorded on every capture so turning the flag on works at once.
                runCatching {
                    when (val scan = artifacts?.classDigests()) {
                        null -> null
                        is DigestScan.Found -> scan.digests
                        is DigestScan.Refused -> {
                            logger.info(
                                "[yoriwake] $taskPath: no class digests recorded " +
                                    "(${scan.kind}: ${scan.reason})"
                            )
                            null
                        }
                    }
                }.getOrNull(),
                // Every own class with its annotations, so a later run can tell a class that is new
                // since the capture: a scan finds a new annotated class by listing a directory,
                // which no test records.
                annotationDigests = runCatching {
                    when (val scan = artifacts?.classDigests(Recordability::annotationDigest)) {
                        null -> null
                        is DigestScan.Found -> scan.digests
                        is DigestScan.Refused -> {
                            logger.warn(
                                "[yoriwake] $taskPath: no annotation digests recorded " +
                                    "(${scan.kind}: ${scan.reason}); every change forces a full " +
                                    "run until a capture records them"
                            )
                            null
                        }
                    }
                }.getOrNull(),
                // Every class as a metadata reader sees it, so a later run can tell a metadata read
                // of a class whose declarations did not change from one that could see the change.
                metadataDigests = runCatching {
                    when (val scan = artifacts?.classDigests(Recordability::metadataDigest)) {
                        null -> null
                        is DigestScan.Found -> scan.digests
                        is DigestScan.Refused -> {
                            logger.info(
                                "[yoriwake] $taskPath: no metadata digests recorded (${scan.kind}: ${scan.reason})"
                            )
                            null
                        }
                    }
                }.getOrNull(),
                // Every class with its line information left out, so a later run can tell an edit that
                // moved only lines. Recorded whether or not the flag is on, so turning it on works at once.
                lineDigests = runCatching {
                    when (val scan = artifacts?.classDigests(Recordability::lineDigest)) {
                        null -> null
                        is DigestScan.Found -> scan.digests
                        is DigestScan.Refused -> {
                            logger.info(
                                "[yoriwake] $taskPath: no line digests recorded (${scan.kind}: ${scan.reason}); " +
                                    "narrowLineOnlyChanges keeps every changed file changed until a capture records them"
                            )
                            null
                        }
                    }
                }.getOrNull(),
                // Each constant's value, so a later run can name the constants that moved with no source change.
                constantFields = constantFields?.flatMap { (owner, declared) ->
                    declared.map { "$owner#${it.name}:${it.descriptor}" to it.valueDigest }
                }?.toMap(),
                // What each class digests to wherever its synthetic methods sit, which some weavers move between builds.
                unorderedDigests = runCatching {
                    (artifacts?.classDigests(Recordability::unorderedDigest) as? DigestScan.Found)?.digests
                }.getOrNull(),
                // What each class digests to with the values of constants left out, for stampedConstants.
                maskedDigests = if (stampedConstants.isEmpty() || constantFields == null) null else runCatching {
                    val mask = Recordability.ConstantMask(constantFields, stampedConstants)
                    (artifacts?.classDigests { Recordability.maskedDigest(it, mask) } as? DigestScan.Found)?.digests
                }.getOrNull(),
                // What the test JVM saw on its classpath, walked before it started; null records none,
                // and the next selecting run forces until a capture does.
                classpathFiles = classpathFiles,
                withReadsByPath = { table, reads ->
                    ReadByPath.recorded(
                        table, reads, facts.buildDirs.values, runCatching { facts.classpathFiles() }.getOrDefault(emptyList()), rootDir,
                        hides = { path -> protection.hidesRead(rootDir, path) },
                    )
                },
                // Asked only once records were merged, which only a dating capture does. Every path
                // touched since the start reading is unknown. A start file that is missing, or that
                // another build has rewritten since, removes the snapshot, and the next run refuses.
                worktreeSnapshot = {
                    WorkingTree.reobserve(
                        rootDir,
                        WorkingTree.readStart(datedSnapshot, pending?.snapshotId),
                        WorkingTree.readStart(startStats, pending?.statsId),
                        ideStateStrict = ideStateStrict,
                        hidden = { path, sha -> WorkingTree.hiddenForm(mapDir, protection, path, sha) },
                    )
                },
                // Whether some JVMs may have run one class alone, under a budget the picked ones: the decoder
                // tells which by the classes each ran, so a shared JVM that ran only one counts too.
                isolated = isolated || pick?.classes.orEmpty().isNotEmpty(),
                environment = environment,
                withReads = environmentReads?.let {
                    { names -> EnvironmentFingerprint.withReads(mapDir, environment, names, handed, protection).also { readsKnown = it != null } }
                },
                testInputs = testInputs,
                // Which classpath files each JVM read, by the paths the classpath digests name.
                rootDir = rootDir,
                jarModules = jarModules,
                classpathRecord = classpathRecord,
                notWholeTask = undatedAtExecution?.let { "the run could not date the map ($it)" } ?: notWholeTask,
                unionFilter = unionFilter,
                jacocoVersion = runCatching { facts.capturingJacocoVersion() }.getOrNull(),
                ownPackages = patterns,
                protection = protection,
                // One that began since the look above cleared the records this decode was reading.
                mainClasses = artifacts?.let { LineTable.MainClasses(it.unobservedJvmRunner(), it::visitMainClasses) },
                leavesClassesOut = leavesClassesOut,
                keepsProbesUnder = keepsProbesUnder,
                beforeWriting = { wrote = true },
                olderMapGivenUp = marked == null,
                requireAlone = { BuildsAtOnce.other(mapDir)?.let { throw CoverageDecoder.NotAlone(besideAnother(it)) } },
            )
        }
        .let { result ->
            // No record, or one that cannot be read, may be what is left of those the other build cleared.
            val began = if (result.getOrNull() == null) BuildsAtOnce.other(mapDir) else null
            if (began == null) result else Result.failure(CoverageDecoder.NotAlone(besideAnother(began)))
        }
        // Keyed on running everything, not on the decode stamping the map: a full run with no worker
        // records returns before any stamp, and the count must still reset there. One whose records
        // could not be kept leaves the map as old as it was.
        recordSchedule(taskPath, fullRun = datesMap && outcome.isSuccess)
        // Nothing was written, which says nothing of whether merging works now: what was known of it stands.
        if (!wrote) Audit.TaskFacts.recordDecodeRefusal(mapDir, refusedBefore)
        // It never fails someone else's tests from inside a finalizer.
        outcome.onFailure {
            if (it is CoverageDecoder.NotAlone) {
                if (wrote) unfinish(OVERLAPPED)
                if (!BuildsAtOnce.passed(mapDir)) return forgetMap(BuildsAtOnce.other(mapDir).orEmpty(), hadMap)
                logger.lifecycle(
                    "[yoriwake] $taskPath: ${it.message}, so this run's coverage was not kept" +
                        if (hadMap && !SettingsTable.currentSchema(mapDir)) ", and the next run records the map again." else "."
                )
                return
            }
            val kept = if (hadMap && !wrote) marked else null
            // Recorded for `yoriwakeAudit`, not only warned: a kept map looks healthy while it ages.
            if (kept == null) unfinish(it.toString()) else Audit.TaskFacts.recordDecodeRefusal(mapDir, it.toString())
            logger.warn(
                "[yoriwake] $taskPath could not update the map ($it)" + when (kept) {
                    null -> ", so the next selecting run runs every test"
                    0 -> ", so the older map stays as it was"
                    else -> ", so the older map stays, with the $kept test(s) this run saw fail or skip marked to run"
                } + ".${heapAdvice(host, heapSetting, it)}"
            )
            return
        }
        when (val decoded = outcome.getOrNull()) {
            // A capture run that recorded nothing usually means the Platform listener never
            // loaded (TestNG, say), and every later run would silently run everything.
            // Not for selecting runs, which may legitimately deselect everything.
            null -> if (selecting) {
                logger.info(
                    "[yoriwake] $taskPath selected no tests, so there was nothing to record"
                )
            } else if (datesTheMap && runCatching(noTestRan).getOrDefault(false)) {
                // A filter may have left out every test this time: the map, or the next run, speaks for them.
                if (unionFilter == null && !File(mapDir, AgentContract.COVERAGE_FILE).isFile) Audit.TaskFacts.recordNoTests(mapDir, true)
                logger.lifecycle("[yoriwake] $taskPath: no tests ran here, so there is nothing to record")
            } else {
                // Recorded for `yoriwakeAudit`, which would otherwise advise capturing a
                // map that can never gain coverage.
                Audit.TaskFacts.recordCoverage(mapDir, false)
                logger.warn(
                    "[yoriwake] $taskPath ran but recorded no coverage, so no map was built and " +
                        "selection will never narrow anything here. $noCoverageCause The previous map at $mapDir " + when (marked) {
                        null -> "was given up, as not every test that failed could be marked in it."
                        0 -> "is unchanged."
                        else -> "stays, with the $marked test(s) this run saw fail or skip marked to run."
                    }
                )
            }
            else -> {
                if (!readsKnown) logger.lifecycle(
                    "[yoriwake] $taskPath: which environment variables the tests read, or what they were, is not known, and environmentReadsStrict is on, " +
                        "so selecting runs run every test until a recording that knows it."
                )
                reportProtection(guessable + protection.guessable, withheld + protection.withheld, decoded.unprotectedDropped)
                runCatching { IsolatedPick.recordWall(mapDir, pick, testWall) }
                runCatching { IsolatedPick.commit(mapDir, pick) }
                    .onFailure {
                        runCatching { File(mapDir, IsolatedPick.STAMP_FILE).delete() }
                        logger.info("[yoriwake] $taskPath: the isolated pick could not be stamped beside the map ($it)")
                    }
                writeDigest(taskPath, vouchedFor = true)
                Audit.TaskFacts.recordCoverage(mapDir, true)
                // A merge that worked is the only thing that clears the refusal.
                Audit.TaskFacts.recordDecodeRefusal(mapDir, null)
                // Only the decode knows how many worker JVMs contributed to the summed
                // durations. Only a dating run records it, as the durations are the merged
                // map's.
                if (datesMap) {
                    Audit.TaskFacts.recordWorkers(mapDir, decoded.workers)
                    recorded(!hadMap)
                }
                logger.lifecycle(
                    "[yoriwake] $taskPath map updated: ${decoded.captured} records captured, " +
                        "${decoded.total} known" +
                        (if (decoded.unattributable > 0) {
                            ", ${decoded.unattributable} of them unattributable (they always run: $RECORDS_EXPLAINED)"
                        } else {
                            ""
                        }) +
                        // After the digest, which the cache keeps too.
                        MapLocation.cachedSize(mapDir)?.let { ", ${MapLocation.formatSize(it)} on disk" }.orEmpty()
                )
                // Warn when the map is mostly unusable, usually a framework like
                // Robolectric running tests in its own classloader. Over the merged map.
                if (decoded.mapTests > 0 &&
                    decoded.mapUnattributable * 2 > decoded.mapTests
                ) {
                    val percent = decoded.mapUnattributable * 100 / decoded.mapTests
                    logger.warn(
                        "[yoriwake] $taskPath: $percent% of the ${decoded.mapTests} tests in " +
                            "this map carry no class, so those tests will run on " +
                            "every build and selection will narrow little. A framework " +
                            "that runs tests in its own classloader (Robolectric is the " +
                            "common one) is the usual cause."
                    )
                }
                // Said out loud, whether or not the map had a union: without one, no absence proof
                // holds, and nothing else would say so.
                decoded.unionDropped?.takeIf(String::isNotEmpty)?.let { reason ->
                    logger.lifecycle("[yoriwake] $taskPath keeps no loaded-class union: $reason. $unionDiscarded")
                }
            }
        }
    }

    /**
     * Writes and prints what this observing run shows, against the map the test JVM read: the decode
     * below rewrites it. [note] says why no outcome of this run is read. A report that cannot be
     * written costs the report, never the map. [counts] is what selection would have run, when known.
     */
    private fun observe(taskPath: String, pending: CaptureStart.Pending?, note: String?, instead: String?, counts: SharedJvmAdvice.Counts?) {
        runCatching {
            val report = Observation.write(
                mapDir,
                Observation.Run(
                    taskPath,
                    commit = pending?.reading?.head ?: CaptureStart.read(rootDir).head,
                    mapCaptureCommit = File(mapDir, CoverageDecoder.CAPTURE_COMMIT_FILE).takeIf(File::isFile)
                        ?.let { runCatching { it.readText().trim() }.getOrNull() },
                    note = note,
                    explain = instead,
                ),
            )
            val advice = counts?.takeIf { report.outcomesRecorded && !optimistic }
                ?.let { SharedJvmAdvice.line(taskPath, it, mapDir, host, wouldRun = true) }?.takeIf { firstToAdvise() }
            logger.lifecycle(Observation.line(report, counts, advised = advice != null))
            advice?.let(logger::lifecycle)
        }.onFailure {
            runCatching { File(mapDir, AgentContract.OBSERVATION_FILE).delete() }
            logger.warn("[yoriwake] $taskPath could not write ${AgentContract.OBSERVATION_FILE} ($it)")
        }
    }

    /** Whether [marker] is this build's: one a killed build left stands for no run where this one's task did not execute. */
    private fun startedByThisBuild(marker: File): Boolean =
        marker.isFile && runCatching { marker.readText() }.getOrNull() == ChangeSetFile.process

    /** Only a report: one that cannot be written costs the report, and leaves no file to be taken for this run's. */
    private fun writeLastRun(pending: CaptureStart.Pending?, filterAtExecution: String?, beside: Boolean): LastRun.Written? =
        runCatching {
            LastRun.write(
                mapDir,
                LastRun.Run(
                    taskPath,
                    kind = when {
                        observing -> LastRun.OBSERVE
                        complementing -> LastRun.COMPLEMENT
                        selecting -> LastRun.SELECT
                        else -> LastRun.RECORD
                    },
                    commit = pending?.reading?.head ?: CaptureStart.read(rootDir).head,
                    taskFailed = taskFailed,
                    unaccounted = unaccounted(),
                    policy = failurePolicy,
                    junitXml = junitXml,
                    unionFilter = unionFilter,
                    optimistic = optimistic,
                    filter = filterAtExecution ?: filter(),
                    beside = beside,
                    narrowsPlainRunners = narrowsPlainRunners,
                    // Without a selecting run's record it left nothing out, and records.
                    leftNothingOut = complementing && !ChangeSetFile.complementRecord(mapDir).isFile,
                    // Another kind of run does not look, and would take what a selecting one left.
                    uncompiled = if (asksSelection) UncompiledSources.named(mapDir) else emptyList(),
                ),
            )
        }.onFailure {
            runCatching { LastRun.fileIn(mapDir).delete() }
            logger.warn("[yoriwake] $taskPath could not write ${AgentContract.LAST_RUN_FILE} ($it)")
        }.getOrNull()

    /** Whether the tree was clean where the run started, as git calls it; null when nobody could say. */
    private fun startedClean(snapshot: File, pending: CaptureStart.Pending?): Boolean? {
        val id = pending?.snapshotId ?: return null
        // The build's test tasks share the snapshot.
        cleanStart?.takeIf { it.first == id }?.let { return it.second }
        val paths = runCatching { WorkingTree.readStart(snapshot, id)?.let(WorkingTree::parse)?.entries?.keys }.getOrNull() ?: return null
        return CleanStart.of(paths, buildOutput) { ChangeDetection.rawGit(rootDir, it) }.also { cleanStart = id to it }
    }

    /** Only for a report to compare with other runs: one that cannot be kept is missing there, and costs nothing else. */
    private fun keepRun(last: LastRun.Written, startedClean: Boolean?, complemented: File) {
        runCatching {
            val record = File(mapDir, AgentContract.SELECTION_FILE).takeIf { asksSelection && it.isFile }
            val completed = complemented.takeIf { complementing && it.isFile && SelectionRecord.complemented(mapDir).mismatch == null }
            val platform = testJava()?.let { "${System.getProperty("os.name")} ${System.getProperty("os.arch")}, Java $it" }
            val at = ranMarker(CoverageDecoder.recordsDir(mapDir)).lastModified()
            RunHistory.write(RunHistory.dirFor(mapDir), RunHistory.of(last, RunHistory.ownerOf(mapDir, rootDir), at, asksSelection, startedClean, platform, record, completed))
        }.onFailure { logger.info("[yoriwake] $taskPath could not keep what this run did for the savings report ($it)") }
    }

    /** How long the tests a selecting run left out take, as far as the map says; see [SavingsRender.line]. */
    private fun reportTimeLeftOut(run: LastRun.Written) {
        runCatching {
            val tests = Savings.leftOutBy(run) ?: return
            val time = LeftOutTime.read(mapDir)?.of(tests) ?: return
            SavingsRender.line(taskPath, tests.size, time, buildFilter = unionFilter != null, savingsCommand)?.let(logger::lifecycle)
        }.onFailure { logger.info("[yoriwake] $taskPath: could not tell how long the tests left out take ($it)") }
    }

    /** After a run of tests somebody named: that others ran the changed classes too. Only a report, like the last run's. */
    private fun reportLeftOut(run: LastRun.Written) {
        val command = selectCommand ?: return
        val from = System.nanoTime()
        runCatching {
            val here = LeftOutTests.Here(run.outcomes.tests, JUnitXmlFailures.skipped(junitXml, ranMarker(CoverageDecoder.recordsDir(mapDir)).lastModified()))
            LeftOutTests.find(mapDir, LeftOutTests.Tree(rootDir, facts.compileRoots() + sourceRoots, buildOutput, facts::testOutputFiles), here)
                ?.let { logger.lifecycle(LeftOutTests.line(taskPath, it, command)) }
        }.onFailure { logger.info("[yoriwake] $taskPath: could not compare the tests that ran with the map ($it)") }
        logger.info("[yoriwake] $taskPath: compared the tests that ran with the map in ${(System.nanoTime() - from) / 1_000_000} ms")
    }

    /** Says which classes failed in a JVM this recording gave them alone, [picked] by the budget or each under `isolatedCapture`. */
    private fun reportFailedAlone(outcomes: Outcomes, picked: Set<String>) {
        runCatching {
            SharedJvmAdvice.failedAlone(taskPath, outcomes, picked.takeUnless { isolated }, host, budgetBeside, includedBuild)?.let(logger::lifecycle)
        }
    }

    /** What the run's test JVMs decided together; on an observing run, what selection would have. Null until merged. */
    private var decided: SharedJvmAdvice.Counts? = null

    /** Only a report: one that cannot be merged costs the report, never the decode. */
    private fun mergeDecisions() {
        runCatching {
            val token = if (selecting) SelectionRecord.runToken(mapDir) else null
            val merged = DecisionParts.merge(mapDir, token) { logger.warn("[yoriwake] $taskPath $it") } ?: return
            decided = merged.sharedJvm
            if (!observing) merged.plainLine(taskPath)?.let(logger::lifecycle)
            if (!observing) merged.uncoveredLine(taskPath)?.let(logger::lifecycle)
            merged.orderLine(taskPath)?.let(logger::lifecycle)
            // A run that counted no test says nothing of its pins either.
            val line = merged.line(taskPath) ?: return
            // An observing run's own line joins these verdicts with outcomes.
            if (!observing) logger.lifecycle(line)
            if (selecting && !observing && !optimistic) {
                SharedJvmAdvice.line(taskPath, merged.sharedJvm, mapDir, host)?.takeIf { firstToAdvise() }?.let(logger::lifecycle)
            }
            merged.pinnedLine(taskPath)?.let(logger::lifecycle)
            merged.unmatchedPinsLine(taskPath)?.let(if (warnsOfUnmatchedPins) logger::warn else logger::lifecycle)
        }.onFailure { logger.warn("[yoriwake] $taskPath could not merge its test JVMs' decision records ($it)") }
    }

    /**
     * Writes what a complement run may leave out of this selecting run, or removes any record when
     * this run cannot vouch for one. A record that cannot be written costs the complement a full run.
     */
    private fun recordSelection(taskPath: String, selecting: Boolean, ranEverything: Boolean) {
        val outcome = runCatching {
            if (selecting) {
                SelectionRecord.afterSelectingRun(mapDir, rootDir, ranEverything, buildState)
            } else {
                SelectionRecord.afterDeclinedRun(mapDir)
            }
        }.getOrElse {
            runCatching { File(mapDir, AgentContract.SELECTION_FILE).delete() }
            SelectionRecord.Outcome.Removed(it.toString())
        }
        when (outcome) {
            is SelectionRecord.Outcome.Written -> logger.lifecycle(
                "[yoriwake] $taskPath: ${AgentContract.SELECTION_FILE} lists the ${outcome.tests} tests this run " +
                    "ran, for a complement run at the same commit to leave out."
            )
            is SelectionRecord.Outcome.Removed -> logger.info(
                "[yoriwake] $taskPath: no ${AgentContract.SELECTION_FILE} for this run: ${outcome.reason}"
            )
        }
    }

    /**
     * Last after any write to the map, so a caller can list exactly what this decode left. One that
     * cannot be written is removed rather than left describing an older map.
     */
    private fun writeDigest(taskPath: String, vouchedFor: Boolean) {
        runCatching {
            val digest = MapProvenance.writeDigest(mapDir)
            runCatching { if (vouchedFor) MapProvenance.noteRecordedHere(rootDir, mapDir, digest) }
                .onFailure { logger.info("[yoriwake] $taskPath could not note that the map was recorded here ($it)") }
        }.onFailure {
            runCatching { File(mapDir, AgentContract.MAP_DIGEST_FILE).delete() }
            logger.warn("[yoriwake] $taskPath could not write the map's digest ($it); a run given a trusted-map list will not narrow from it")
        }
    }

    companion object {
        /** Of the last build decoded here: whether the tree its snapshot of this id holds was clean. */
        @Volatile
        private var cleanStart: Pair<String, Boolean?>? = null

        /** What a heap that ran out says, unlike the other limits an `OutOfMemoryError` stands for. */
        private val HEAP_RAN_OUT = listOf("heap space", "GC overhead limit")

        /** The heap a recording of 15,118 tests in 1,354 test JVMs was seen to finish in, with room to spare. */
        private const val ENOUGH_HEAP_MB = 1024L

        /** What to change after [problem], where it is this process's heap that ran out; empty for any other. */
        fun heapAdvice(host: Doctor.Host, setting: String, problem: Throwable): String =
            if (problem !is OutOfMemoryError || HEAP_RAN_OUT.none { it in problem.message.orEmpty() }) ""
            else heapAdvice(host, setting, Runtime.getRuntime().maxMemory() / (1024 * 1024))

        /** How [host]'s process, with [heapMb] of heap, is given more in [setting]. Some collectors count a part of `-Xmx` out of it. */
        fun heapAdvice(host: Doctor.Host, setting: String, heapMb: Long): String =
            " ${host.tool} had $heapMb MB of heap: give it " +
                (if (heapMb < ENOUGH_HEAP_MB * 85 / 100) "-Xmx${ENOUGH_HEAP_MB}m or more" else "more than that") +
                " in $setting, then record again."

        private const val OVERLAPPED = Audit.TaskFacts.GIVEN_UP + "another build ran this test task at the same time"
        private const val UNMARKED = Audit.TaskFacts.GIVEN_UP + "not every test that failed in a later run could be marked in it"

        private const val NO_WORK = "the test task did no work"

        /** Where the reference says what a record is, and what becomes of one no class could be matched to. */
        const val RECORDS_EXPLAINED = "https://github.com/zeuspizza/yoriwake/blob/main/docs/reference.md#what-a-recording-counts"

        /** The same on Gradle and Maven, which both capture plain JUnit 4 as well. */
        const val NO_COVERAGE_CAUSE =
            "The JUnit Platform, plain JUnit 4 and TestNG are all captured, so a run that records " +
                "nothing usually means JaCoCo is not attached to this task, or its " +
                "engine is one this tool has not been taught."
    }
}
