package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.ABSENCE_PROVABLE_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.ABSENCE_REFUSED_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.ACCOUNTED_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.BASE_FLAG_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.CHANGED_BYTES_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.CHANGED_CLASSES_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.CHANGED_JARS_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.CHANGED_PATHS_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.EXEMPT_TEST_CLASSES_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.IGNORED_PATHS_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.LINES_ONLY_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.METADATA_ABSENCE_PROVABLE_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.METADATA_UNCHANGED_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.MISS_DIRECTORIES_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.MOVED_FILES_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.OWN_TEST_CLASSES_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.UNMAPPABLE_PATHS_PROPERTY
import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.agent.select.PathGlob
import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.capture.CaptureDecision
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.TestInputs
import io.github.zeuspizza.yoriwake.gradle.capture.decideCapture
import io.github.zeuspizza.yoriwake.gradle.capture.WorktreeMaps
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.PathIgnoreReport
import io.github.zeuspizza.yoriwake.gradle.wiring.checkEnvironment
import io.github.zeuspizza.yoriwake.gradle.wiring.declinedLeftAloneMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.environmentRefusal
import io.github.zeuspizza.yoriwake.gradle.wiring.fullRunMarker
import java.io.File

/**
 * What a selecting run decides once its change set is known, as it starts its tests: what changed for
 * this run's classpath, what that widens to, whether it must run everything, what the test JVM is
 * handed, and whether the run captures. Every host runs it the same way; the [Host] carries the
 * answers to its own test JVM and console.
 */
internal object SelectingStep {

    /** Where the answers go: the host's console, the test JVM's contract properties, its coverage. */
    interface Host {
        /** The run's name in console lines, as `[yoriwake] <name>: ...`. */
        val name: String

        /** A line on the console, as the build's own lines are. */
        fun lifecycle(line: String)

        /** A line a person must not miss. */
        fun warn(line: String)

        /** Turns selection off for this run, so every test runs, saying [kind] and [reason]. */
        fun refuse(kind: RefusalKind, reason: String)

        /** A contract property the test JVM starts with. */
        fun property(name: String, value: String)

        /**
         * Hands what the classpath-files rule [compared], and [leftOutUnder] ([ScopedChange.leftOutUnder]),
         * to a look after the host's own last actions before the test JVM starts; false when it could
         * not. A host with no such actions has nothing to hand over.
         */
        fun handOver(compared: Map<String, String>, leftOutUnder: Map<String, String>): Boolean

        /** Which of its [changed] paths a run that leaves tests out [counted], for a host that may take one run's result for the next's; see [KeptSources]. */
        fun counted(changed: Collection<String>, counted: Set<String>) = Unit

        /** This run captures nothing: no records directory, and the host's coverage agent off. */
        fun captureNothing()

        /**
         * As [captureNothing], for a run whose report `carryCoverage` completes: [everyTest] runs, or the tests a
         * selecting run leaves out are carried. Whether the build's JaCoCo agent stays on for it.
         */
        fun captureNothingButKeep(everyTest: Boolean): Boolean {
            captureNothing()
            return false
        }

        /** A setting as this host's command line passes it: `-P<name>` on Gradle, `-D<name>` on Maven. */
        fun flag(name: String): String

        /** What a person runs to explain this run without running it, which writes `explain.json`. */
        val explain: String

        /** What a person runs in a new git worktree to copy another one's map, as this host's command line has it. */
        val fetchMaps: String

        /**
         * Whether this selecting run is in optimistic mode, which never captures: not when it narrows,
         * and not on any fallback that runs every test.
         */
        val optimistic: Boolean get() = false
    }

    /** One run's change set and what it is judged against. */
    class Inputs(
        val mapDir: File,
        val rootDir: File,
        /** Every changed path, the working tree's drift included. */
        val paths: List<String>,
        /** The base the change set was taken from, and why it is that base. */
        val against: String,
        val origin: String,
        val sourceDirs: List<String>,
        val classpathFacts: ClasspathView,
        val notReadByTests: List<String>,
        val ignore: PathIgnore.Declaration?,
        /** Each glob the build declares every test of this run depends on: resolved, and as written. */
        val declared: List<Pair<String, String>>,
        val observing: Boolean,
        /**
         * What protects a path from any `pathIgnore` entry, whether or not the build has one; asked
         * only when a tracked path forces the run, to say whether listing it could help.
         */
        val protections: () -> PathIgnore.Declaration,
        /** Which copies of tracked text files git wrote with `\r\n`; one per Maven execution, read once. */
        val text: TrackedText = TrackedText(rootDir),
        /** What a dependency bump is judged against, when `narrowDependencies` is set; null leaves build files forcing. */
        val dependencies: DependencyRule.Context? = null,
        /** Whether `narrowLineOnlyChanges` is on. */
        val narrowLineOnlyChanges: Boolean = false,
        /** The test task's input files under the root beyond its classpath and test classes; asked only when a default entry matched. */
        val taskInputs: () -> List<String> = { emptyList() },
        /** The commit the map was captured at, a second base a changed build file is read at. */
        val stamp: String? = null,
        /** Changed paths only the working tree's drift since the capture names: no base text stands for them. */
        val moved: Set<String> = emptySet(),
        /** The digest of the build-script filter this run runs under; null when unfiltered. */
        unionFilter: String? = null,
        /** The build's `stampedFiles`: build output that changes on every build, which no test outcome depends on. */
        val stampedFiles: List<String> = emptyList(),
        /** The build's runtime classpath normalization (Gradle's); null when it declares none or it could not be read. */
        val normalization: ClasspathFiles.Normalization? = null,
        /** The build's `stampedConstants`: compile-time constants stamped on every build, which no test outcome depends on. */
        val stampedConstants: List<String> = emptyList(),
        /** The arguments the test JVM starts with, its system properties included; asked only when changed bytes could be lifted. */
        val testJvmArgs: () -> List<String> = { emptyList() },
        /** Paths a query adds that git does not report changed; see [LineOnlyRule.asked]. */
        val asked: Set<String> = emptySet(),
        /** Whether `editedTestClassStrict` is on: an edited test class opens the window its discovery does. */
        val editedTestClassStrict: Boolean = false,
        /** Whether `otherModulesStrict` is on: every other module's file counts as a change. */
        val otherModulesStrict: Boolean = false,
        /** Whether `loadedClassesStrict` is on: no loaded-class union is trusted, a map's older one included. */
        val loadedClassesStrict: Boolean = false,
        /** Whether `ideStateStrict` is on: a tracked IDE file counts as a change. */
        val ideStateStrict: Boolean = false,
        /** The task's own map directory when [mapDir] is a copy of it. */
        val shownMapDir: File? = null,
        /** Whether `buildOutputStrict` is on: a file the map's tests read by path under a build directory counts by content. */
        val buildOutputStrict: Boolean = false,
        /** Where the change set and the capture's markers are written: beside the map, but for a look that leaves no trace there. */
        val writesTo: File = mapDir,
    ) {
        /** The union filter the map is read under: under `loadedClassesStrict`, one no recording writes. */
        val unionFilter: String? = if (loadedClassesStrict) UNVETTED_UNION else unionFilter
    }

    /** A union filter no recording writes, so no union is trusted under it. */
    const val UNVETTED_UNION = "unvetted"

    /** What [run] worked out, for an explanation of the run to report without running it again. */
    class Worked(
        val scoped: ScopedChange,
        val established: Established,
        val widening: InlineWidening,
        val forcing: ForcingPaths.Classified,
        val capture: CaptureDecision,
    )

    fun run(inputs: Inputs, host: Host): Worked {
        val paths = inputs.paths
        val mapDir = inputs.mapDir
        val rootDir = inputs.rootDir
        val classpathFacts = inputs.classpathFacts
        val against = inputs.against
        val changeSetFile = ChangeSetFile.of(inputs.writesTo)
        // Before the map is read, so one replaced meanwhile is not taken for the one it was judged by.
        val map = FilterRule.mapIdentity(mapDir)
        ChangeSetFile.sweep(inputs.writesTo)
        // With no map the test JVM runs every test and names that itself; a rule that reads the map
        // would otherwise refuse on the first table it lacks and hide why. So with one no recording finished.
        val unfinished = unfinished(mapDir)
        val noMap = unfinished != null || io.github.zeuspizza.yoriwake.agent.select.MapReader.noMap(mapDir)
        val isIdeState = NotRead.ideStateFilter(inputs.ideStateStrict) {
            ChangeDetection.untrackedSince(ChangeDetection.directRunner(rootDir), rootDir, listOfNotNull(against, inputs.stamp))
        }
        val dependency = inputs.dependencies?.let { context ->
            // What the change set's other rules leave unmappable, read without a word on the console:
            // a build file they drop or leave out is not judged by its effect.
            val unmappable = {
                runCatching {
                    scopedChange(
                        paths, classpathFacts, inputs.notReadByTests, inputs.ignore, mapDir,
                        bases = listOfNotNull(against, inputs.stamp), moved = inputs.moved, taskInputs = inputs.taskInputs,
                        otherModulesStrict = inputs.otherModulesStrict,
                        isIdeState = isIdeState,
                    ).change.unmappablePaths.toSet()
                }.getOrNull()
            }
            DependencyRule.decide(DependencyRule.Inputs(rootDir, paths, against, mapDir, context, unmappable))
        }
        val bump = dependency as? DependencyRule.Verdict.Accepted
        reportDependencies(host, dependency)
        val scoped = scopedChange(
            if (bump == null) paths else paths - bump.paths.toSet(),
            classpathFacts, inputs.notReadByTests, inputs.ignore, mapDir,
            bases = listOfNotNull(against, inputs.stamp), moved = inputs.moved, taskInputs = inputs.taskInputs,
            // Asked only when a Kotlin source changed: git's rename detection pairs nothing else here.
            movedFrom = if (paths.none { it.endsWith(".kt") }) emptyMap()
            else ChangeDetection.movedKotlinSources(ChangeDetection.directRunner(rootDir), rootDir, against),
            // No colon after the task, as on the "selecting against" line: a `<task>: ` line is a reason.
            report = { message -> host.lifecycle("[yoriwake] ${host.name} $message") },
            otherModulesStrict = inputs.otherModulesStrict,
            isIdeState = isIdeState,
        )
        PathIgnoreReport.lines(scoped.ignore, mapDir, scoped.letterCase).forEach { host.lifecycle("[yoriwake] ${host.name}: $it") }
        if (scoped.droppedFiles.isNotEmpty()) {
            host.lifecycle(
                "[yoriwake] ${host.name}: ${scoped.droppedFiles.size} changed file(s) of modules this task neither " +
                    "loads nor reaches, which no class, resource or build script of it names, are no change: " +
                    scoped.droppedFiles.take(REPORTED).joinToString() + if (scoped.droppedFiles.size > REPORTED) ", ..." else ""
            )
        }
        val beforeWidening = establish(
            { message -> host.lifecycle("[yoriwake] ${host.name}: $message") },
            mapDir, scoped.change, classpathFacts, inputs.unionFilter, scoped.change::movedFrom,
            editedTestClassStrict = inputs.editedTestClassStrict,
        )

        // A file the build generated onto the classpath from something git does not track moves
        // with no change behind it; read now, after the run's inputs are built, and again by the
        // host's last look, after the build's own last actions.
        var handedOver = true
        var writtenByTests = emptyList<String>()
        // What a test JVM that listed one of these, or asked for one, would find otherwise now.
        var directories = emptySet<String>()
        // Under lineEndingsStrict, the tracked files tests read by path: git reports no change of one
        // that differs only as the two checkouts convert it. Null when the map or git cannot tell.
        val tracked = if (inputs.text.byBytes && !noMap) TestInputs.trackedReads(mapDir, rootDir)
        else TestInputs.TrackedReads(emptySet(), emptySet())
        // Any file of those only one checkout converts opens the window of a JVM that read every file.
        val readHere = (tracked?.read.orEmpty() - paths.toSet()).sorted()
        val convertedHere = (tracked?.converted.orEmpty() - paths.toSet()).minOrNull()
        val movedReads = readHere + listOfNotNull(convertedHere)
        if (readHere.isNotEmpty()) {
            host.lifecycle(
                "[yoriwake] ${host.name}: ${readHere.size} tracked file(s) hold other bytes here than where the map was " +
                    "recorded, though git reports no change (line endings), so the tests that read them by path run: " +
                    readHere.take(REPORTED).joinToString() + if (readHere.size > REPORTED) ", ..." else ""
            )
        }
        if (convertedHere != null) {
            host.lifecycle(
                "[yoriwake] ${host.name}: this checkout and the map's write other line endings ($convertedHere, for one), so the " +
                    "tests that may have read every file run"
            )
        }
        val classpathFiles = classpathFilesRule(
            mapDir, classpathFacts, inputs.text, bump?.discount ?: { false }, inputs.stampedFiles,
            leftOut = { host.lifecycle("[yoriwake] ${host.name}: ${stampedFilesLine(it, mapDir, letterCase = scoped.letterCase)}") },
            normalization = inputs.normalization,
            normalizedOut = { host.lifecycle("[yoriwake] ${host.name}: ${normalizedFilesLine(it, mapDir, scoped.letterCase)}") },
            renamed = bump?.renamed.orEmpty(),
            buildOutputStrict = inputs.buildOutputStrict,
            writtenByTests = { writtenByTests = it },
        ) { compared ->
            handedOver = host.handOver(compared, scoped.leftOutUnder)
        }.let { verdict ->
            // As for a map whose digests leave line endings out: this run records what is missing.
            if (tracked != null || verdict != ClasspathFilesVerdict.Unchanged && verdict !is ClasspathFilesVerdict.Handed) verdict
            else ClasspathFilesVerdict.Unrecorded(
                "the map does not hold the bytes of the tracked files its tests read by path, or git could not say which " +
                    "files this checkout converts, and lineEndingsStrict compares them"
            )
        }.let { verdict ->
            // Nothing for the last look to compare against, so nothing vouches for what the build's
            // own last actions write.
            if (handedOver || (verdict != ClasspathFilesVerdict.Unchanged && verdict !is ClasspathFilesVerdict.Handed)) verdict
            else ClasspathFilesVerdict.Unrecorded("the classpath files could not be handed to classpath-files.compared")
        }
        jacocoCeilingNote(classpathFacts)?.let { host.lifecycle("[yoriwake] ${host.name}: $it") }
        // An inline function's body is compiled into its call sites, so coverage cannot link
        // them; Kotlin's SMAP records the edge, and the consumers count as changed.
        val widening = widenForInlining(
            scoped.change.classPrefixes, classpathFacts, CoverageDecoder.readConstants(mapDir),
            scoped.change.inlinableSourceChanged,
            digestRule(mapDir, bytesAreFresh = true, inputs.stampedConstants, trackedSource(rootDir, inputs.sourceDirs, classpathFacts)),
            recordedAnnotations = CoverageDecoder.readAnnotationDigests(mapDir),
            ownTestClasses = beforeWidening.testClasses,
            testClassRefusals = beforeWidening.testClassRefusals,
            unfound = beforeWidening.unfound,
            inlinedAway = beforeWidening.inlinedAway,
            lineOnly = if (!inputs.narrowLineOnlyChanges) null else LineOnlyRule.of(mapDir, rootDir, scoped.change, classpathFiles, inputs.asked),
            inlineSources = scoped.change.inlineSources,
            recordedJacoco = CoverageDecoder.readJacocoVersion(mapDir),
            recordedAs = scoped.change::movedFrom,
        ).withClasspathFiles(
            classpathFiles,
            forcedByPaths = scoped.change.unmappablePaths.isNotEmpty(),
        ) { message -> host.lifecycle("[yoriwake] ${host.name}: $message") }
            // An accepted build file left the change set, yet a test may read it as a file: it runs
            // the tests from each JVM's first read of it on, as a moved classpath file does.
            .let { if (bump == null) it else it.withMovedFiles((it.movedFiles + bump.paths + bump.builtReads).distinct().sorted()) }
            // What the tests read in them when the map was recorded is unknown, so nothing says it is the same now.
            .let { if (writtenByTests.isEmpty()) it else it.withMovedFiles((it.movedFiles + writtenByTests).distinct().sorted()) }
            .let { if (movedReads.isEmpty() || it.forces) it else it.withMovedFiles((it.movedFiles + movedReads).distinct().sorted()) }
            .let {
                directories = changedDirectories(mapDir, classpathFacts, scoped, it, inputs.stamp ?: against)
                if (directories.isEmpty() || it.forces) it else it.withMovedFiles((it.movedFiles + directories).distinct().sorted())
            }
        if (!widening.forces && !noMap) {
            ListedDirectories.reason(mapDir, directories)?.let {
                host.lifecycle("[yoriwake] ${host.name}: a class or its source came, went or moved, and $it")
            }
        }
        if (writtenByTests.isNotEmpty() && !widening.forces) host.lifecycle("[yoriwake] ${host.name}: ${ReadByPath.writtenLine(writtenByTests)}")
        // Only now are the classes that inlined a changed source known, and the scan's answer with them.
        val established = establishAfterWidening(
            beforeWidening, mapDir, classpathFacts, widening, scoped.change.inlineOnly, scoped.change::movedFrom,
            scoped.change, inputs.unionFilter,
        )
        widening.digest?.stamped?.let { found ->
            StampedConstants.lines(found) { StampedConstants.testsExecuting(mapDir, it) }
                .forEach { host.lifecycle("[yoriwake] ${host.name}: $it") }
        }
        reportDigest(widening) { message -> host.lifecycle("[yoriwake] ${host.name}: $message") }
        reportLines(widening.lines).forEach { host.lifecycle("[yoriwake] ${host.name}: $it") }
        val lines = widening.lines
        // A test class whose bytes moved with no source change, whose own known tests run instead:
        // the test JVM's rule and this step's own outlook of the run both count it.
        val ownTestClasses = established.testClasses +
            if (widening.forces) emptySet() else ownTestClassesByBytes(classpathFacts, widening.changedBytes, mapDir)

        // The build declared that every test of this run depends on such a path, which coverage cannot see.
        val declaredHit = (paths + scoped.linked.keys).firstOrNull { path -> inputs.declared.any { PathGlob.matches(it.first, path) } }
        if (declaredHit != null && !widening.forces && !noMap) {
            val entry = inputs.declared.first { PathGlob.matches(it.first, declaredHit) }
            val why = "$declaredHit changed, which dependsOn declares every test of this task depends on (${entry.second})"
            host.lifecycle("[yoriwake] ${host.name}: $why")
            host.refuse(RefusalKind.DECLARED_PATH_CHANGED, why)
        }
        if (dependency is DependencyRule.Verdict.Forced && declaredHit == null && !widening.forces && !noMap) {
            host.refuse(dependency.kind, dependency.reason)
        }
        if (unfinished != null) sayUnfinished(host, mapDir)
        else if (noMap) {
            host.lifecycle("[yoriwake] ${host.name}: no map was found at $mapDir, so every test runs and this run builds one")
            WorktreeMaps.hint(rootDir, inputs.shownMapDir ?: mapDir, host.fetchMaps)?.let { host.lifecycle("[yoriwake] ${host.name}: $it") }
        }
        val changed = if (widening.forces) {
            // Unknown, not "nothing": selection is switched off and everything executes, as
            // SelectionFilter does for a missing select flag.
            if (!noMap) {
                host.lifecycle("[yoriwake] ${host.name}: ${widening.refusal}")
                host.refuse(widening.refusalKind ?: RefusalKind.UNNAMED, widening.refusal.orEmpty())
            }
            scoped.change.classPrefixes
        } else {
            if (widening.inliners.isNotEmpty()) {
                host.lifecycle(
                    "[yoriwake] ${host.name}: ${widening.inliners.size} class(es) inlined the changed " +
                        "sources and are selected with them"
                )
            }
            if (widening.accountedByInliners.isNotEmpty()) {
                host.lifecycle(
                    "[yoriwake] ${host.name}: ${widening.accountedByInliners.size} changed file(s) declare " +
                        "only inline functions that no test ran on their own, so the classes that " +
                        "inlined them stand in for them: ${widening.accountedByInliners.joinToString()}"
                )
            }
            widening.prefixes
        }

        // Which changed classes a metadata reader (a Spring scan) sees as the capture did.
        val metadata = if (widening.forces) MetadataVerdicts.NONE
        else metadataVerdicts(
            mapDir, classpathFacts, changed, widening.changedBytes, scoped.change::movedFrom,
            springAot = widening.changedBytes.isNotEmpty() && springAotEnabled(inputs.testJvmArgs(), classpathFacts.classpathFiles()),
        )

        // Says the empty change set was arrived at (every path a class source off the classpath,
        // an IDE's state, one notReadByTests or pathIgnore took out, or one changed in line
        // information only) rather than reported by git, which would force a full run.
        // The test JVM reads the map as this daemon did, so both trust the same union.
        // Set only under a filter: a run without one sets nothing, as before there were filtered unions.
        inputs.unionFilter?.let { host.property(AgentContract.UNION_FILTER_PROPERTY, it) }
        host.property(
            ACCOUNTED_PROPERTY,
            accountedFor(paths, scoped, lines?.prefixes.orEmpty()).toString(),
        )
        // From a copy, before the change set is written and printed after it: it only explains
        // the run, and never changes what the test JVM is handed.
        val forcing = ForcingPaths.classify(
            // git knows a file by the place it lies in alone.
            rootDir, mapDir, scoped.change.unmappablePaths.map { scoped.linked[it] ?: it }.distinct(), inputs.sourceDirs, against,
        )
        val refusedChecks = refusedAsJudged(established, scoped.change)
        writeChangeSet(
            host, changeSetFile,
            mapOf(
                // A moved Kotlin file's own names as the old file's, whose classes the map recorded.
                CHANGED_CLASSES_PROPERTY to changed.map(scoped.change::movedFrom).distinct(),
                // Its own property: the change set is also the selector's anchor set for nested
                // classes.
                CHANGED_BYTES_PROPERTY to if (widening.forces) emptySet() else widening.changedBytes,
                // Escaped, since a file name can hold the comma that joins the list.
                MOVED_FILES_PROPERTY to if (widening.forces) emptyList() else widening.movedFiles.map(PathIgnore::escape),
                UNMAPPABLE_PATHS_PROPERTY to scoped.change.unmappablePaths,
                // Every changed path, before any is dropped, for the tests that declare a dependency on one.
                // Escaped, since a path can hold the comma that joins the list.
                CHANGED_PATHS_PROPERTY to paths.map(PathIgnore::escape) + scoped.linked.keys.map(PathIgnore::escape),
                ABSENCE_PROVABLE_PROPERTY to provableAsJudged(established, scoped.change),
                // Separate property: a test class that has ever run is in the loaded-class union by
                // definition, so the absence rule would never fire for it.
                OWN_TEST_CLASSES_PROPERTY to ownTestClasses,
                EXEMPT_TEST_CLASSES_PROPERTY to established.exemptTestClasses,
            ) + (
                // Only when a bump was accepted, so a run without `narrowDependencies` hands over what it did.
                if (bump == null || widening.forces) emptyMap()
                else mapOf(
                    CHANGED_JARS_PROPERTY to bump.modules.map(PathIgnore::escape),
                    MISS_DIRECTORIES_PROPERTY to bump.directories.map(PathIgnore::escape),
                )
            ) + (
                // Only with the flag on, so a run without it hands over what it did.
                if (lines == null) emptyMap()
                else mapOf(LINES_ONLY_PROPERTY to if (widening.forces) emptySet() else lines.classes)
            ) + (
                // Only when there is one, so a map without metadata digests hands over what it did.
                if (metadata == MetadataVerdicts.NONE) emptyMap()
                else mapOf(
                    METADATA_UNCHANGED_PROPERTY to metadata.unchanged,
                    METADATA_ABSENCE_PROVABLE_PROPERTY to metadata.absenceProvable,
                )
            ) + (
                // Only when there is one: it names the cause of a full run and decides nothing.
                if (refusedChecks.isEmpty()) emptyMap()
                else mapOf(ABSENCE_REFUSED_PROPERTY to refusedChecks.map { (name, check) -> "$name=$check" })
            ) + (
                // Only when there is one, so a build without a declaration hands over what it did.
                if (scoped.ignore.ignored.isEmpty()) emptyMap()
                else mapOf(IGNORED_PATHS_PROPERTY to scoped.ignore.ignored.map(PathIgnore::encode))
            ) + (
                if (scoped.letterCase.ignored()) mapOf(AgentContract.IGNORES_CASE_PROPERTY to listOf("true")) else emptyMap()
            ) + (
                // In the file rather than a property: an explanation decides in the host's own JVM,
                // which reads this file and no property of the test JVM's. Absent, the selector
                // names Gradle's, so a Gradle build hands over what it did.
                if (host.flag(SettingNames.BASE) == "-P${SettingNames.BASE}") emptyMap()
                else mapOf(BASE_FLAG_PROPERTY to listOf(host.flag(SettingNames.BASE)))
            ) + mapOf(
                // For the decode, which says what each failing test has to do with the change; no
                // input of the decision, so neither it nor its record holds them.
                AgentContract.CHANGE_SET_MAP_PROPERTY to listOf(map),
                AgentContract.CHANGE_SOURCES_PROPERTY to ChangeSources.of(
                    // A build file whose dependency change was accepted left the change, and still changed.
                    scoped.change, bump?.paths.orEmpty(), ChangeSources.fromTop(rootDir, listOfNotNull(against, inputs.stamp)),
                ),
            ) + (
                if (widening.forces || movedUnseen(classpathFiles, scoped.change.unmappablePaths)) mapOf(AgentContract.CHANGE_LISTS_EMPTIED_PROPERTY to listOf("true")) else emptyMap()
            ),
        )
        if (established.testClasses.isNotEmpty()) {
            host.lifecycle(
                "[yoriwake] ${host.name}: ${established.testClasses.size} changed test classes " +
                    "discovery already runs"
            )
        }
        host.lifecycle(
            "[yoriwake] ${host.name} selecting against $against (${inputs.origin}): " +
                "${scoped.change.classPrefixes.size} changed classes, " +
                "${scoped.change.unmappablePaths.size} paths coverage cannot see" +
                (if (scoped.dropped == 0) "" else
                    ", ${scoped.dropped} in modules that are not on this task's classpath") +
                (if (scoped.unloadable == 0) "" else
                    ", ${scoped.unloadable} compiled to classes no entry of this task's classpath carries") +
                (if (scoped.ideState == 0) "" else ", ${scoped.ideState} an IDE's state") +
                (if (scoped.notReadByTests == 0) "" else ", ${scoped.notReadByTests} notReadByTests lists")
        )
        // Without a map, that is why every test runs, whatever changed.
        val offered = if (noMap) null else listable(inputs.declared, inputs.protections, forcing.outsideRoot, scoped.ignore.notIgnored)
        ForcingPaths.lines(host.name, forcing, host.explain, listable = offered).forEach { host.lifecycle("[yoriwake] ${host.name}: $it") }

        val outlook = wouldRunEverything(mapDir, changed, scoped, established.copy(testClasses = ownTestClasses), widening, paths, bump, inputs.unionFilter, metadata)
        // An observing run leaves out nothing, whatever a selecting one would.
        if (!outlook.fullRun && !inputs.observing) host.counted(paths, scoped.counted)
        // The un-widened change set on purpose: an unchanged inline consumer teaches the map
        // nothing, and widening would re-capture the suite on every inline change.
        val capture = decideCapture(
            mapDir,
            mapUsable = outlook.mapUsable,
            fullRun = outlook.fullRun,
            learnable = scoped.change.classPrefixes,
            // A map whose classpath files moved, or that records none, is not current: the run
            // forces, and its capture records them as they are now.
            ageKnown = classpathFiles == ClasspathFilesVerdict.Unchanged && movedReads.isEmpty(),
            flag = host::flag,
        )
        applyCapture(host, inputs.writesTo, inputs.observing, capture)
        return Worked(scoped, established.copy(testClasses = ownTestClasses), widening, forcing, capture)
    }

    /**
     * Why the last recording left no map to select with: its error, or empty where it was stopped or left
     * none. Null where there is a map, or none was ever recorded.
     */
    private fun unfinished(mapDir: File): String? {
        if (File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).isFile) return null
        val refused = Audit.TaskFacts.read(mapDir).decodeRefused
        return if (refused == null && !File(mapDir, AgentContract.COVERAGE_FILE).isFile) null
        else refused.takeUnless { it == Audit.TaskFacts.DECODE_STOPPED }.orEmpty()
    }

    /** Says so, where that is the case. */
    fun sayUnfinished(host: Host, mapDir: File) {
        val cause = unfinished(mapDir) ?: return
        val said = when {
            cause.isEmpty() -> "the last recording did not finish"
            cause.startsWith(Audit.TaskFacts.GIVEN_UP) -> "the map was given up (${cause.removePrefix(Audit.TaskFacts.GIVEN_UP)})"
            else -> "the last recording did not finish ($cause)"
        }
        host.lifecycle(
            "[yoriwake] ${host.name}: $said, so there is no map to select with and every test runs. " +
                "The next run that records makes one with its own settings, which may not be those of the recording before."
        )
    }

    /**
     * Whether listing a tracked path in `pathIgnore` could stop it forcing: not one `dependsOn`
     * declares, which runs every test whatever `pathIgnore` says. False when that cannot be told.
     */
    fun listable(
        declared: List<Pair<String, String>>,
        protections: () -> PathIgnore.Declaration,
        outsideRoot: Set<String>,
        kept: List<PathIgnore.Kept>,
    ): (String) -> Boolean {
        val declaration = lazy { protections().withOutsideRoot(outsideRoot) }
        return { path ->
            runCatching {
                declared.none { PathGlob.matches(it.first, path) } && PathIgnore.listable(path, declaration.value, kept)
            }.getOrDefault(false)
        }
    }

    /**
     * Whether classpath files or dependencies moved that no list of the change set holds: where the
     * [unmappable] paths already run everything, the move is only logged. One that is a changed
     * path's own copy, by its name, is not: that path is in the change.
     */
    private fun movedUnseen(verdict: ClasspathFilesVerdict, unmappable: List<String>): Boolean {
        if (unmappable.isEmpty() || verdict == ClasspathFilesVerdict.Unchanged) return false
        val moved = (verdict as? ClasspathFilesVerdict.Handed)?.moved ?: (verdict as? ClasspathFilesVerdict.Moved)?.moved ?: return true
        val changed = unmappable.mapTo(HashSet()) { it.substringAfterLast('/') }
        return moved.files.keys.any { it.substringAfterLast('/') !in changed }
    }

    /** What `narrowLineOnlyChanges` made of the change set, for the console; nothing with the flag off. */
    fun reportLines(lines: LineOnly?): List<String> = buildList {
        if (lines == null) return@buildList
        if (lines.paths.isNotEmpty() || lines.bytes.isNotEmpty()) {
            add(
                "${lines.paths.size} changed file(s) and ${lines.bytes.size} class(es) changed only in line " +
                    "information, so they run only the tests whose JVM could have seen a line number or read the " +
                    "class or source file: " + (lines.paths + lines.bytes).take(REPORTED).joinToString() +
                    if (lines.paths.size + lines.bytes.size > REPORTED) ", ..." else ""
            )
        }
        if (lines.kept.isNotEmpty()) {
            add(
                "${lines.kept.size} changed file(s) stay changed under narrowLineOnlyChanges: " +
                    lines.kept.entries.take(REPORTED).joinToString { (path, why) ->
                        "$path (${why.kind.token}${why.detail?.let { ": $it" } ?: ""})"
                    } + if (lines.kept.size > REPORTED) ", ..." else ""
            )
        }
    }

    private const val REPORTED = 5

    /** Says on the console what `narrowDependencies` made of the changed build files. */
    private fun reportDependencies(host: Host, verdict: DependencyRule.Verdict?) {
        val line = when (verdict) {
            null, DependencyRule.Verdict.NotApplicable -> return
            is DependencyRule.Verdict.Unaccepted ->
                "${verdict.path} is not a dependency version bump narrowDependencies accepts (${verdict.why}), so it stays a path coverage cannot see"
            is DependencyRule.Verdict.Forced -> "${verdict.reason}, so the whole suite runs"
            is DependencyRule.Verdict.Accepted ->
                (if (verdict.byEffect) "${verdict.paths.joinToString()} leave what the test task runs its tests with as the map recorded it: "
                else "${verdict.paths.joinToString()} change dependency versions only: ") +
                    (if (verdict.modules.isEmpty()) "no module on this task's classpath moved"
                    else "${verdict.modules.size} module(s) moved (${verdict.modules.joinToString()}); the tests that reached them run") +
                    if (verdict.builtReads.isEmpty()) "" else "; the tests that read ${verdict.builtReads.size} file(s) the build writes run from that read"
        }
        host.lifecycle("[yoriwake] ${host.name}: $line")
    }

    /**
     * A selecting run that refused for [reason]: the whole suite runs, and it captures and dates the
     * map unless the map was recorded in isolation. The console line is [reason], then [cause]; when
     * [clears], it also says whether this run's capture clears the refusal. [undated] is why this run
     * cannot date the map, or null when it can.
     */
    fun runEverything(host: Host, mapDir: File, observing: Boolean, reason: String, cause: String, clears: Boolean, undated: String?) {
        // A map recorded in isolation is left as it is, as by every other fallback.
        val leftAlone = decideCapture(
            mapDir,
            mapUsable = runCatching {
                io.github.zeuspizza.yoriwake.agent.select.MapReader.read(mapDir).isUsable
            }.getOrDefault(false),
            fullRun = true,
            learnable = emptySet(),
            ageKnown = false,
            flag = host::flag,
        ).takeUnless { it.capture }
        sayUnfinished(host, mapDir)
        host.lifecycle(
            "[yoriwake] ${host.name}: $reason, and the whole suite runs. $cause" + if (!clears) "." else "; " +
                when {
                    host.optimistic -> "a run without ${host.flag(SettingNames.MODE)}=optimistic clears it."
                    leftAlone != null -> "the next recording run clears it."
                    undated != null -> "this run's capture cannot clear it ($undated); a run without that does."
                    else -> "this run's capture clears it."
                }
        )
        // Running everything, so it captures and dates the map; otherwise a build that
        // always selects would refuse forever. An isolated map waits for its recording run.
        applyCapture(
            host, mapDir, observing,
            leftAlone ?: CaptureDecision(
                capture = true, fullRun = true, mapCurrent = false,
                reason = if (undated == null) {
                    "running everything, so this run also captures and dates the map."
                } else {
                    "running everything."
                },
            ),
        )
    }

    /** A selecting run git could give no change set for: the whole suite runs and captures. */
    fun withoutChangeSet(host: Host, mapDir: File, observing: Boolean, against: String) {
        sayUnfinished(host, mapDir)
        host.lifecycle(
            "[yoriwake] ${host.name}: git could not report changes against $against, so the " +
                "whole suite runs. Selection needs a change set it can trust."
        )
        // Captures and dates a shared map like any full run; a map recorded in isolation is
        // left as it is, as by every other fallback.
        applyCapture(
            host, mapDir, observing,
            decideCapture(
                mapDir,
                mapUsable = runCatching {
                    io.github.zeuspizza.yoriwake.agent.select.MapReader.read(mapDir).isUsable
                }.getOrDefault(false),
                fullRun = true,
                learnable = emptySet(),
                flag = host::flag,
                ageKnown = false,
            ),
        )
    }

    /**
     * A run asked to select that a decline turned into a recording run: every test runs, and it
     * captures and dates the map, unless the map was recorded in isolation and this run is not
     * ([isolatedCapture]). [flag] is the property the run was asked to select with.
     */
    fun declined(host: Host, mapDir: File, reasons: List<String>, flag: String, isolatedCapture: Boolean) {
        host.lifecycle(
            "[yoriwake] ${host.name}: ${reasons.joinToString("; ")}, so selection is declined and every " +
                "test runs as on a run without ${host.flag(flag)}."
        )
        val decision = decideCapture(
            mapDir,
            mapUsable = runCatching {
                io.github.zeuspizza.yoriwake.agent.select.MapReader.read(mapDir).isUsable
            }.getOrDefault(false),
            fullRun = true,
            learnable = emptySet(),
            ageKnown = false,
            flag = host::flag,
        )
        if (isolatedCapture || decision.capture) return
        applyCapture(host, mapDir, observing = false, decision)
        // The decode reads it: this run captured nothing on purpose.
        val leftAlone = declinedLeftAloneMarker(CoverageDecoder.recordsDir(mapDir))
        runCatching {
            leftAlone.parentFile.mkdirs()
            leftAlone.writeText(decision.reason + "\n")
        }
    }

    /**
     * Runs the whole suite when the test JVM's environment, as [view] sees it, is not the one the map
     * was recorded in, or the map records none; see [EnvironmentFingerprint]. The capture it falls
     * back to records the environment as it is now, so the next run compares against it.
     */
    fun refuseAChangedEnvironment(
        host: Host,
        mapDir: File,
        view: EnvironmentFingerprint.View,
        rules: EnvironmentFingerprint.Rules,
        observing: Boolean,
    ) {
        // [run] says why no map can be selected with; what an unfinished one records of its environment is no reason.
        if (unfinished(mapDir) != null) return
        val check = checkEnvironment(mapDir, view, rules)
        if (check.ignored.isNotEmpty()) {
            host.property(AgentContract.FINGERPRINT_IGNORED_PROPERTY, check.ignored.joinToString(","))
        }
        val (kind, reason) = environmentRefusal(check.verdict) ?: return
        host.lifecycle("[yoriwake] ${host.name}: $reason, so the whole suite runs.")
        host.refuse(kind, reason)
        // Never read under a refusal; deleted so a previous run's file is not mistaken for this one's.
        runCatching { ChangeSetFile.of(mapDir).delete() }
        // A map that is not current: with no changed class the decision would otherwise call it
        // current and not capture, and the old fingerprint would refuse every later run.
        applyCapture(
            host, mapDir, observing,
            decideCapture(
                mapDir,
                mapUsable = runCatching {
                    io.github.zeuspizza.yoriwake.agent.select.MapReader.read(mapDir).isUsable
                }.getOrDefault(false),
                fullRun = true,
                learnable = emptySet(),
                flag = host::flag,
                ageKnown = false,
            ),
        )
    }

    /**
     * Hands the list-valued change-set properties to the test JVM through [file] (see
     * [AgentContract.CHANGE_SET_FILE_PROPERTY]): as system properties, a large change set is a
     * command line the OS refuses to start. A file that cannot be written refuses the run instead.
     */
    private fun writeChangeSet(host: Host, file: File, lists: Map<String, Collection<String>>) {
        val properties = java.util.Properties()
        lists.forEach { (name, values) -> properties.setProperty(name, values.sorted().joinToString(",")) }
        val text = java.io.StringWriter().also { properties.store(it, null) }.toString() +
            AgentContract.CHANGE_SET_END + "\n"
        runCatching {
            file.parentFile.mkdirs()
            writeAtomically(file, text)
        }.onFailure { failure ->
            // A stale file must not stand in for this run's; the refusal wins over it either way.
            runCatching { file.delete() }
            val reason = "the change set could not be written to $file ($failure)"
            host.lifecycle("[yoriwake] ${host.name}: $reason, so the whole suite runs.")
            host.refuse(RefusalKind.CHANGE_SET_UNREADABLE, reason)
        }
    }

    /**
     * Applies [decideCapture] to this run: instrument, or make instrumenting impossible. Turning the
     * coverage agent off with the listener on would record every test as covering nothing.
     *
     * An [observing] run runs every test and captures as a recording run does, whatever the decision
     * says a selecting run would do; an optimistic one never captures.
     */
    fun applyCapture(host: Host, mapDir: File, observing: Boolean, decided: CaptureDecision) {
        val decision = when {
            observing -> OBSERVING_CAPTURE
            host.optimistic -> CaptureDecision(
                capture = false, fullRun = decided.fullRun, mapCurrent = decided.mapCurrent,
                reason = (if (decided.fullRun) "running everything" else "narrowing") +
                    " in optimistic mode, which never captures, so nothing is instrumented and the map is left " +
                    "exactly as it was.",
            )
            else -> decided
        }
        // Written only when this run executes everything and captures, deleted otherwise, so a
        // stale marker never dates a map.
        val fullRunMarker = fullRunMarker(CoverageDecoder.recordsDir(mapDir))
        runCatching {
            if (decision.capture) {
                fullRunMarker.parentFile.mkdirs()
                fullRunMarker.writeText("full")
            } else {
                fullRunMarker.delete()
            }
        }.onFailure {
            // Costs a map refresh, but a map whose age never resets forces forever.
            host.warn(
                "[yoriwake] ${host.name}: could not record that this run executed the whole suite " +
                    "($it), so the map keeps the age it had and the next run selects against a " +
                    "wider base than it needs to."
            )
        }

        if (decision.capture) {
            host.lifecycle("[yoriwake] ${host.name}: ${decision.reason}")
            return
        }

        val kept = host.captureNothingButKeep(decision.fullRun)
        host.lifecycle("[yoriwake] ${host.name}: " + if (kept) keptReason(decision.fullRun) else decision.reason)
    }

    private fun keptReason(everyTest: Boolean) = (if (everyTest) "running everything" else "narrowing") +
        ", with nothing to record, so the map is left alone. JaCoCo's agent stays on: carryCoverage is, and this run's coverage report is " +
        if (everyTest) "of every test." else "of the tests it runs and what the others covered when the map was recorded."

    private val OBSERVING_CAPTURE = CaptureDecision(
        capture = true, fullRun = true, mapCurrent = false,
        reason = "observing selection, so this run captures the map as a recording run does.",
    )
}

/**
 * Whether a class, by its binary name and the source file it names, was compiled from a file in one
 * of [sourceDirs] outside every build directory: a file someone writes, not one a build generates.
 */
internal fun trackedSource(rootDir: File, sourceDirs: List<String>, facts: ClasspathView): (String, String) -> Boolean {
    val buildDirs = facts.buildDirs.values.map { File(it).let { dir -> if (dir.isAbsolute) dir else File(rootDir, it) }.absoluteFile }
    val written = sourceDirs.map { File(rootDir, it).absoluteFile }.filter { dir ->
        buildDirs.none { build -> dir == build || dir.path.startsWith(build.path + File.separator) }
    }
    return { name, sourceFile ->
        val packageDir = name.substringBeforeLast('.', "").replace('.', '/')
        written.any { File(it, if (packageDir.isEmpty()) sourceFile else "$packageDir/$sourceFile").isFile }
    }
}
