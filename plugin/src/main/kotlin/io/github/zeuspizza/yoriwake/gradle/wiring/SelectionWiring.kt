package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.ABSENCE_PROVABLE_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.ACCOUNTED_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.CHANGED_BYTES_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.CHANGED_CLASSES_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.CHANGED_PATHS_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.CHANGE_SET_FILE_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.CLASS_GRANULARITY_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.DECLINES_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.EXEMPT_TEST_CLASSES_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.IGNORED_PATHS_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.MOVED_FILES_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.OWN_TEST_CLASSES_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.PROJECT_DIR_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RECORDS_DIR_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.REFUSED_KIND_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.SELECT_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.UNMAPPABLE_PATHS_PROPERTY
import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.agent.select.DependsOn
import io.github.zeuspizza.yoriwake.agent.select.PathGlob
import io.github.zeuspizza.yoriwake.agent.select.Strictness
import io.github.zeuspizza.yoriwake.gradle.RunPlan
import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.Settings
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.YoriwakeExtension
import io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin.Companion.noBaseFound
import io.github.zeuspizza.yoriwake.gradle.capture.CaptureDecision
import io.github.zeuspizza.yoriwake.gradle.tasks.FetchMapTask
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.TestInputs
import io.github.zeuspizza.yoriwake.gradle.capture.MapAge
import io.github.zeuspizza.yoriwake.gradle.capture.MapProvenance
import io.github.zeuspizza.yoriwake.gradle.capture.MapProvenanceSource
import io.github.zeuspizza.yoriwake.gradle.capture.SelectionRecord
import io.github.zeuspizza.yoriwake.gradle.capture.decideCapture
import io.github.zeuspizza.yoriwake.gradle.capture.droppedInclude
import io.github.zeuspizza.yoriwake.gradle.capture.readCaptureStamp
import io.github.zeuspizza.yoriwake.gradle.capture.validCaptureStamp
import io.github.zeuspizza.yoriwake.gradle.capture.widenToMapAge
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import io.github.zeuspizza.yoriwake.gradle.change.BuildFileReach
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSetFile
import io.github.zeuspizza.yoriwake.gradle.change.ChangedFileSource
import io.github.zeuspizza.yoriwake.gradle.change.ChangedNamesSource
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathFiles
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathFilesVerdict
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathRecord
import io.github.zeuspizza.yoriwake.gradle.change.Declarations
import io.github.zeuspizza.yoriwake.gradle.change.DependencyRule
import io.github.zeuspizza.yoriwake.gradle.change.ForcingPaths
import io.github.zeuspizza.yoriwake.gradle.change.LargeChange
import io.github.zeuspizza.yoriwake.gradle.change.LooseSources
import io.github.zeuspizza.yoriwake.gradle.change.NotRead
import io.github.zeuspizza.yoriwake.gradle.change.IgnoredDirectorySource
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.change.ReadByPath
import io.github.zeuspizza.yoriwake.gradle.change.KeptSources
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.change.SelectingStep
import io.github.zeuspizza.yoriwake.gradle.change.SelectionSetup
import io.github.zeuspizza.yoriwake.gradle.change.StrictStart
import io.github.zeuspizza.yoriwake.gradle.change.TrackedText
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTreeDriftSource
import io.github.zeuspizza.yoriwake.gradle.change.accountedFor
import io.github.zeuspizza.yoriwake.gradle.change.cachedRawGit
import io.github.zeuspizza.yoriwake.gradle.report.UnmatchedDeclarations
import io.github.zeuspizza.yoriwake.gradle.change.changeSet
import io.github.zeuspizza.yoriwake.gradle.change.changedPaths
import io.github.zeuspizza.yoriwake.gradle.change.classpathFilesRule
import io.github.zeuspizza.yoriwake.gradle.change.commonAncestor
import io.github.zeuspizza.yoriwake.gradle.change.configuredListing
import io.github.zeuspizza.yoriwake.gradle.change.defaultBase
import io.github.zeuspizza.yoriwake.gradle.change.digestRule
import io.github.zeuspizza.yoriwake.gradle.change.establish
import io.github.zeuspizza.yoriwake.gradle.change.jacocoCeilingNote
import io.github.zeuspizza.yoriwake.gradle.change.outsideRoot
import io.github.zeuspizza.yoriwake.gradle.change.reportDigest
import io.github.zeuspizza.yoriwake.gradle.change.scopedChange
import io.github.zeuspizza.yoriwake.gradle.facts.looseSources
import io.github.zeuspizza.yoriwake.gradle.change.trackedPaths
import io.github.zeuspizza.yoriwake.gradle.change.widenForInlining
import io.github.zeuspizza.yoriwake.gradle.change.withClasspathFiles
import io.github.zeuspizza.yoriwake.gradle.change.wouldRunEverything
import io.github.zeuspizza.yoriwake.gradle.facts.AskedTogether
import io.github.zeuspizza.yoriwake.gradle.facts.BuildMemo
import io.github.zeuspizza.yoriwake.gradle.facts.TransformDigests
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathFacts
import io.github.zeuspizza.yoriwake.gradle.facts.classpathConfigurations
import io.github.zeuspizza.yoriwake.gradle.facts.classpathFacts
import io.github.zeuspizza.yoriwake.gradle.facts.dependencyHomes
import io.github.zeuspizza.yoriwake.gradle.facts.moduleIdentities
import io.github.zeuspizza.yoriwake.gradle.facts.moduleProperties
import io.github.zeuspizza.yoriwake.gradle.facts.ownBuildFile
import io.github.zeuspizza.yoriwake.gradle.facts.projectFacts
import io.github.zeuspizza.yoriwake.gradle.report.PathIgnoreReport
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import org.gradle.api.InvalidUserDataException
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.testing.Test
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension

// The selecting half of the Test-task wiring: the change set, its widening and the capture
// decision. Called from the same point of TestTaskWiring.configure, so doFirst order is kept.

/**
 * Lets a selecting run discover no tests without failing the build (Gradle 9 fails an empty
 * test task). Reflective: the property does not exist before Gradle 9. What Gradle asks besides,
 * [LeftOutEverything] answers for a run that writes its decisions in [mapDir].
 */
internal fun allowAnEmptyRun(test: Test, mapDir: File? = null) {
    val setter = test.javaClass.methods.firstOrNull {
        it.name == "setFailOnNoDiscoveredTests" && it.parameterCount == 1
    }
    val getter = test.javaClass.methods.firstOrNull {
        it.name == "getFailOnNoDiscoveredTests" && it.parameterCount == 0
    }
    // Absent on Gradle 8 and earlier, where there is nothing to relax.
    val absent = setter == null && getter == null
    if (mapDir != null) test.addTestListener(LeftOutEverything(test, mapDir, answersNotice = absent))
    if (absent) {
        return
    }

    val outcome = runCatching {
        if (setter != null) {
            setter.invoke(test, false)
        } else {
            val property = getter!!.invoke(test)
            property.javaClass.methods
                .first {
                    it.name == "set" && it.parameterCount == 1 &&
                        it.parameterTypes[0] != org.gradle.api.provider.Provider::class.java
                }
                .invoke(property, false)
        }
    }
    // Said out loud: if this fails, a module whose tests are all deselected fails the build.
    outcome.onFailure {
        test.logger.warn(
            "[yoriwake] ${test.path}: could not relax failOnNoDiscoveredTests ($it). A module whose " +
                "tests are all deselected may fail this build."
        )
    }
}

/**
 * Hands the change set to the in-JVM filter, then turns selection on: last, and only when git
 * answered, so any failure degrades to a full run. Opt-in per invocation (`-Pyoriwake.select`).
 *
 * An observing run (`-Pyoriwake.observe`) computes the same change set and hands it over the same
 * way, so the test JVM decides exactly as a selecting run would; it captures as a recording run does.
 *
 * Returns what looks whether a run would run no test, to be told once the task is wired; null where nothing does.
 */
internal fun TestTaskWiring.configureSelection(
    project: Project,
    test: Test,
    mapDir: File,
    buildMemo: BuildMemo?,
    runPlan: RunPlan,
    fromBuildScript: TestPatterns,
    values: SettingValues,
    environment: EnvironmentFingerprint.Rules,
    projectDir: String,
    declarations: List<Declarations.Declaration>,
    /** yoriwake's own properties the task had before yoriwake set any. */
    setByTheBuild: Set<String>,
): RunsNone? {
    val notReadByTests = values[SettingsCatalog.notReadByTests]
    val pathIgnore = values[SettingsCatalog.pathIgnore]
    val pathIgnoreDefaults = values[SettingsCatalog.pathIgnoreDefaults]
    val stampedFiles = values[SettingsCatalog.stampedFiles]
    val largeChange = values[SettingsCatalog.largeChangeThreshold]
    val narrowDependencies = values[SettingsCatalog.narrowDependencies]
    val narrowLineOnlyChanges = values[SettingsCatalog.narrowLineOnlyChanges]
    val editedTestClassStrict = values[SettingsCatalog.editedTestClassStrict]
    val otherModulesStrict = values[SettingsCatalog.otherModulesStrict]
    val secondEditStrict = values[SettingsCatalog.secondEditStrict]
    val loadedClassesStrict = values[SettingsCatalog.loadedClassesStrict]
    val ideStateStrict = values[SettingsCatalog.ideStateStrict]
    val lineEndingsStrict = values[SettingsCatalog.lineEndingsStrict]
    val buildOutputStrict = values[SettingsCatalog.buildOutputStrict]
    if (!runPlan.selecting && !runPlan.observing) {
        return null
    }
    val observing = runPlan.observing
    // Every question about untracked files asks git with these, or the configuration cache keeps an
    // answer that each file a build writes there moves.
    val buildOutput by lazy { projectFacts(project, buildMemo).buildOutput }
    if (!observing && declarations.isNotEmpty()) {
        // At execution, before any refusal returns: a run that runs everything is no reason to keep quiet.
        val gitRoot = project.rootDir
        val entries = declarations.map { it.resolved to it.glob }
        val writtenByBuild = buildOutput
        test.doFirst(YORIWAKE_ACTION) {
            UnmatchedDeclarations.entries(entries, writtenByBuild) { ChangeDetection.rawGit(gitRoot, it) }
                .forEach { test.logger.warn(UnmatchedDeclarations.entryLine(test.path, it)) }
        }
    }
    // Read before any refusal below, so a list that cannot be read fails every selecting run alike.
    val trusted = trustedDigest(project, settings, mapDir)

    // Not read by a run that refuses over the map's age.
    val sourceDirs by lazy { projectFacts(project, buildMemo).sourceDirPaths }
    val settled = SelectionSetup.settle(
        runPlan.widening!!,
        { ChangeDetection.changedPaths(project.providers, project.rootDir, it, buildMemo, buildOutput) },
        largeChange,
    ) { base, changed ->
        LargeChange.counted(
            changed, pathIgnoreDeclaration(project, pathIgnore, pathIgnoreDefaults, sourceDirs, listOf(base), changed, buildMemo),
            notReadByTests,
        )
    }
    val selected = when (settled) {
        is SelectionSetup.Outcome.RunEverything -> {
            refuseAndRecord(
                test, mapDir, observing, fromBuildScript, settled.kind, settled.reason, settled.cause, settled.clears,
            )
            return null
        }
        is SelectionSetup.Outcome.NoChangeSet -> {
            refuse(test, RefusalKind.NO_CHANGE_SET, settled.reason)
            val refusalJacoco = test.extensions.findByName("jacoco") as? JacocoTaskExtension
            val against = settled.against
            test.doFirst(YORIWAKE_ACTION) {
                if (refusedAtExecution(test)) return@doFirst
                SelectingStep.withoutChangeSet(GradleSelectingHost(test, refusalJacoco, mapDir), mapDir, observing, against)
            }
            return null
        }
        is SelectionSetup.Outcome.Select -> settled
    }
    val widened = selected.widened
    val stamp = selected.stamp
    val paths = selected.paths
    val moved = selected.moved
    val against = widened.ref

    // Resolved to plain values and providers here: a task action may not touch Project under
    // the configuration cache.
    val classpathFacts = classpathFacts(project, test, paths, storesHanded = false).copy(transformDigests = TransformDigests.usedBy(test, project))
    val rootDir = project.rootDir
    val ignore = pathIgnoreDeclaration(
        project, pathIgnore, pathIgnoreDefaults, sourceDirs, listOfNotNull(against, stamp), paths, buildMemo,
        untrackedUnread = values[SettingsCatalog.testWrittenPathsUnread],
        looseSources = { if (values[SettingsCatalog.looseSourcesUnread]) looseSources(project, notReadByTests, buildMemo) else null },
    )
    // Without the entries, so it exists on a build that has none and reads no settings file.
    val protections = pathIgnoreProbe(project, emptyList(), false, sourceDirs, buildMemo)
    // Held from configuration time: a task action may not reach Task.extensions under the
    // configuration cache.
    val jacoco = test.extensions.findByName("jacoco") as? JacocoTaskExtension
    val stampedConstants = values[SettingsCatalog.stampedConstants]
    // As far as it is declared by now: a later declaration is missed, which leaves its change moving.
    val normalization = if (values[SettingsCatalog.normalizationStrict]) null else when (val read = RuntimeNormalization.read(project)) {
        is RuntimeNormalization.Read.Declared -> read.normalization
        RuntimeNormalization.Read.None -> null
        is RuntimeNormalization.Read.Unreadable -> {
            test.logger.info(
                "[yoriwake] ${test.path}: the build's runtime classpath normalization could not be read (${read.why}); " +
                    "a change it ignores still moves"
            )
            null
        }
    }
    if (values[SettingsCatalog.normalizationStrict]) {
        // The classpath as an input the normalization does not apply to: a change only it ignores
        // must not leave the task up to date with a result that skipped the test reading it.
        test.inputs.files(test.classpath).withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
            .withPropertyName("yoriwake.normalizationStrict")
    }
    // The whole change set, as an input: the file holding it is not one, and a different change set must
    // re-run the task, or a change that forces a full run finds it up to date and runs nothing.
    // Only configuration-time state is an input; what the actions below set is not.
    // With a declaration, each path it can take out is in by its content as well: the name alone
    // would leave the task up to date after a second edit to the same file, unlogged.
    // The settings that judge the same change set more widely or more narrowly, each only when on, so
    // a build without them keeps the key it had.
    // A path `untracked-unread` left out stays once git tracks it, with the change set's names as they
    // were, and one `loose-source` left out counts once git no longer does: which of them git tracks is
    // in the key too, only where one of the settings is on.
    val trackedKey = if (ignore == null || !ignore.untrackedUnread && ignore.looseSources == null) null else listOfNotNull(against, stamp)
        .flatMap { ChangeDetection.trackedPaths(project.providers, rootDir, it, buildMemo) ?: listOf("unread") }
        // Only what the setting judges: any other file git comes to track must not run the task again.
        .filter { ignore.untrackedUnread || it == "unread" || ignore.looseSources?.mayMatch(rootDir, it) == true }
        .let { ":tracked-" + changedNames(project, it.distinct(), buildMemo).digest }
    val unlooked = if (observing) "it observes selection" else unlooked(project, settings, values, setByTheBuild)
    // Where a look tells at execution whether any test runs, what the change holds waits for it: see [keyOnWhatRuns].
    val now = unlooked != null
    val settingsKey = listOfNotNull(
        ":edited-test-class-strict".takeIf { editedTestClassStrict },
        ":other-modules-strict".takeIf { otherModulesStrict },
        ":second-edit-strict".takeIf { secondEditStrict },
        ":loaded-classes-strict".takeIf { loadedClassesStrict },
        trackedKey.takeIf { now },
        if (now && ideStateStrict) ":ide-state-strict:" + ideStateDigest(project, paths, listOfNotNull(against, stamp), buildMemo) else null,
        ":narrow-dependencies".takeIf { narrowDependencies },
        ":narrow-line-only-changes".takeIf { narrowLineOnlyChanges },
        listKey("stamped-files", stampedFiles),
        listKey("stamped-constants", stampedConstants),
        listKey("not-read-by-tests", notReadByTests),
        // Only an entry a changed path matches, which runs the task in full. A scoped one is in the
        // system properties below.
        listKey("depends-on", declarations.filter { it.tests == null && paths.any { path -> PathGlob.matches(it.resolved, path) } }.map { it.resolved }),
    ).joinToString("")
    val names = changedNames(project, paths, buildMemo)
    test.inputs.property(
        "yoriwake.changeSet",
        if (now) names.digest + settingsKey +
            (ignore?.let { ":" + ignoredContentDigest(project, it, paths) } ?: "")
        else settingsKey,
    )
    val contents = sortedMapOf<String, Provider<String>>()
    val kept = changedContentInputs(
        project, test, paths, names.unmappable, ignore, declarations, notReadByTests,
        everyPath = otherModulesStrict || !pathIgnoreDefaults, projectDir, ideStateStrict, mapDir,
        bases = listOfNotNull(against, stamp), classpathFacts, buildMemo,
    ) { name, value ->
        if (now) {
            test.inputs.property(name, value)
            if (name == TAGGED_CONTENT) test.extensions.extraProperties.set(JUDGED_BY_CLASSPATH, true)
        } else {
            contents[name] = value
        }
    }?.let { tellsAll -> { -> tellsAll() && !KeptSources.leavesOut(mapDir, paths) } }
    // Before Gradle reads the task's inputs, and so before a result of the build cache takes the place of those that are gone.
    if (kept != null) test.onlyIf("yoriwake dropped its note of results that are gone") {
        if (!(it as Test).binaryResultsDirectory.get().asFile.exists()) KeptSources.forgetLeftOut(mapDir)
        true
    }
    test.systemProperty(SELECT_PROPERTY, "true")
    // A test's declared-dependency tag is relative to its project; the agent resolves it against this.
    test.systemProperty(PROJECT_DIR_PROPERTY, projectDir)
    // Forwarded only when asked for; the agent defaults it to false.
    test.systemProperty(
        CLASS_GRANULARITY_PROPERTY, settings.classGranularity.toString())
    // An observing run leaves out nothing, so an empty task fails as it would without yoriwake.
    if (!observing) allowAnEmptyRun(test, mapDir)

    // Re-derived at execution, when the classpath is resolvable. Every doFirst runs before the
    // test JVM launches, so these properties are ones the JVM starts with.
    // An entry scoped to tests selects them in the test JVM; only a plain one runs the task in full.
    val declared = declarations.filter { it.tests == null }.map { it.resolved to it.glob }
    declarations.filter { it.tests != null }.takeIf { it.isNotEmpty() }?.let { scoped ->
        test.systemProperty(
            AgentContract.DEPENDS_ON_TESTS_PROPERTY,
            scoped.joinToString(",") { DependsOn.Declared.encode(it.resolved, it.tests!!) },
        )
    }
    // Only when a build file changed or narrowDependencies asks: the classpath's identities resolve
    // when the configuration cache stores its entry.
    val dependencies = if (!narrowDependencies && paths.none(::buildFileName)) null else {
        val identities = moduleIdentities(project)
        val configurations = classpathConfigurations(project)
        val classpath = test.classpath
        val buildDirs = classpathFacts.buildDirs.values.toList()
        val homes = classpathFacts.dependencyHomes
        val walkFailure = project.objects.property(String::class.java)
        val outputs = dependencyOutputs(project, test, walkFailure)
        DependencyRule.Context(
            git = ChangeDetection.directRunner(rootDir),
            raw = { ChangeDetection.rawGit(rootDir, it) },
            current = { ClasspathRecord.of(classpath.files, identities.get(), buildDirs, rootDir, homes, classpathFacts.digestMemo()) },
            jvmArguments = { test.allJvmArgs + test.systemProperties.values.map { it.toString() } },
            modulePath = {
                modulePathOf(
                    asksModulePath(test, test.allJvmArgs, jacoco?.isEnabled == true),
                    test.modularity.inferModulePath.getOrElse(true), test.testClassesDirs.files,
                )
            },
            configurations = { configurations.get() },
            ownBuildFile = ownBuildFile(classpathFacts),
            moduleProperties = moduleProperties(classpathFacts.moduleDirs.keys),
            buildDirs = buildDirs.map(::File),
            narrowDependencies = narrowDependencies,
            effect = {
                val written = outputs.orNull
                if (written == null) {
                    DependencyRule.Effect.Unrecorded(
                        "the files the tasks the test task depends on write could not be told" +
                            (walkFailure.orNull?.let { " ($it)" } ?: " (the task graph never became ready)"),
                    )
                } else {
                    DependencyRule.effectOf(
                        untrustedActionNamed(test, jacoco?.isEnabled == true, rootDir, environment.doFirstEnvironment) ?: untrustedDependency(written),
                        TestInputs.check(mapDir, testInputsView(test, rootDir, written, environment.doFirstEnvironment), environment),
                    )
                }
            },
        )
    }
    val step = { task: Test, host: SelectingStep.Host, writesTo: File, filters: ClasspathFiles.Normalization? ->
        SelectingStep.run(
            SelectingStep.Inputs(
                mapDir, rootDir, paths, against, widened.origin, sourceDirs, classpathFacts.readingAtExecution(task, paths),
                notReadByTests, ignore, declared, observing, protections = { protections },
                text = TrackedText(rootDir, byBytes = lineEndingsStrict), dependencies = dependencies,
                narrowLineOnlyChanges = narrowLineOnlyChanges, stamp = stamp, moved = moved,
                editedTestClassStrict = editedTestClassStrict,
                otherModulesStrict = otherModulesStrict,
                loadedClassesStrict = loadedClassesStrict,
                ideStateStrict = ideStateStrict,
                buildOutputStrict = buildOutputStrict,
                unionFilter = unionFilterOf(task),
                stampedFiles = stampedFiles,
                normalization = filters,
                stampedConstants = stampedConstants,
                // The task's own inputs, read only when a default entry left a path out.
                taskInputs = { extraTaskInputs(rootDir, task.inputs.files.files, task.classpath.files + task.testClassesDirs.files) },
                testJvmArgs = { environmentView(task).jvmArgs },
                writesTo = writesTo,
            ),
            host,
        )
    }
    test.addTestListener(CountsSourcesOnStart(mapDir, counts = secondEditStrict))
    test.doFirst(YORIWAKE_ACTION) {
        // Each source counts until the step below left it out: a run refused before it, or in it, runs every test.
        val otherSources = KeptSources.among(paths, classpathFacts.moduleDirs, classpathFacts.ownPath)
        val sourcesInput = KeptSources.input(mapDir, rootDir, paths, otherSources)
        val note = { counted: Set<String> -> KeptSources.write(mapDir, rootDir, paths, otherSources, counted, sourcesInput) }
        note(paths.toSet())
        // Decided by a check below, which runs before this action and captures.
        if (refusedAtExecution(test)) {
            return@doFirst
        }
        // Named here, not while configuring: the file is this process's own. Before the step below, so
        // one it could not write reads as a refusal in the test JVM.
        test.systemProperty(CHANGE_SET_FILE_PROPERTY, ChangeSetFile.of(mapDir).absolutePath)
        LastLook.forget(mapDir)
        val filters = normalization?.filters()
        if (normalization != null && filters == null) {
            test.logger.lifecycle(
                "[yoriwake] ${test.path}: the build's runtime classpath normalization could not be applied, as this " +
                    "Gradle's internals differ from what yoriwake reads; a change it ignores still moves"
            )
        }
        step(
            test,
            GradleSelectingHost(
                test, jacoco, mapDir, rootDir, classpathFacts.buildDirs.values, classpathFacts.dependencyHomes,
                stampedFiles, normalization.takeIf { filters != null }, lineEndingsStrict,
                noteCounted = note,
            ),
            mapDir, filters,
        )
    }

    val strictStart = StrictStart.of(values)
    refuseAChangedEnvironment(test, mapDir, environment, jacoco, observing, strictStart)
    val changeSet = refuseAStaleChangeSet(project, test, mapDir, against, stamp, paths, jacoco, buildMemo, observing, notReadByTests, ideStateStrict)
    trusted?.let { listed ->
        refuseAnUnverifiedMap(project, test, mapDir, listed.digest, jacoco, observing)
    }
    if (now) {
        kept?.let { tellsAll -> test.outputs.doNotCacheIf(KEPT_SOURCE_MOVED) { !tellsAll() } }
        if (!observing) test.logger.info("[yoriwake] ${test.path}: its result is this change's alone, as $unlooked")
        return null
    }
    val look = run {
        val develocity = DevelocityDetection.provider(project, test)
        // As the run's own actions ask them, the last registered first.
        val refusals = listOf<(Test) -> String?>(
            { DevelocityDetection.decode(develocity.orNull)?.second },
            { "its key cannot be used".takeIf { runCatching { requireUsableKey() }.isFailure } },
            { task -> readFilterVerdict(task, fromBuildScript).namedTestsDecline()?.second },
            { task -> inJvmParallelism(task)?.let { "in-JVM parallel execution is enabled via $it" } },
            { trusted?.let { MapProvenance.verify(mapDir, it.digest).refusal }?.second },
            { task -> environmentRefusal(checkEnvironment(mapDir, environmentView(task, strict = strictStart), environment).verdict)?.second },
        )
        RunsNone(
            mapDir, classpathFacts, paths, declarations.filter { it.tests != null }.map { it.resolved }, jacoco != null, refusals,
            tree = { changeSet.asked().let { told -> { told.get()?.reason } } },
            step = { task, host, writesTo -> step(task, host, writesTo, normalization?.filters()) },
            leftOutOfTheEnvironment = { task -> checkEnvironment(mapDir, environmentView(task, strict = strictStart), environment).ignored.toList() },
        )
    }
    val changeKey = listOfNotNull(names.digest, trackedKey, ignore?.let { ignoredContentDigest(project, it, paths) }).joinToString(":")
    keyOnWhatRuns(test, changeKey, contents, kept, look, mapDir)
    return look
}

/**
 * Why no look is taken at whether a selecting run runs a test, told as the build is configured; null where one
 * is. The task's key then holds the change as it is, whatever runs.
 */
private fun unlooked(project: Project, settings: Settings, values: SettingValues, setByTheBuild: Set<String>): String? = when {
    // A result is this checkout's last then, which the change's own names and contents tell more cheaply.
    !project.gradle.startParameter.isBuildCacheEnabled -> "the build cache is off"
    setByTheBuild.isNotEmpty() -> "the build sets ${setByTheBuild.first()} itself"
    settings.mode != Strictness.SAFE || settings.classGranularity || !settings.loaded -> "it selects in another mode than the default"
    else -> RefusedStore.unavailable() ?: RunsNone.setting(values)?.let { "the setting $it is not at its default" }
}

private const val KEPT_SOURCE_MOVED = "another module's changed source holds something else than when this task last ran, and it left that out"

/** An input of a selecting run alone, as [keyOnWhatRuns] sets it; the test JVM reads nothing from it. */
internal const val CHANGE_STATE_PROPERTY = "yoriwake.internal.changeState"

/** Stands for the change set of a run that runs no test. It equals no change set's key, nor that of an empty one, which runs every test. */
private const val RUNS_NONE = "runs none "

/** Before the digest of what its test JVMs are handed. Beside it stands what of how they are started is no input of Gradle's. */
private const val HANDED = "handed "

/**
 * Makes the change an input of a selecting run: [changeKey], and what [contents] tell of the changed files.
 * Where [look] shows that the run would run no test, one value stands for all of it: the result of any other
 * such run is this one's, so the task of a module no change reaches comes from the build cache, as without
 * yoriwake.
 *
 * This is asked in a condition of the task because Gradle asks those on every run, after the tasks this one
 * depends on and before it reads this one's inputs.
 */
private fun keyOnWhatRuns(
    test: Test, changeKey: String, contents: Map<String, Provider<String>>, kept: (() -> Boolean)?, look: RunsNone, mapDir: File,
) {
    test.onlyIf("yoriwake noted what the change runs") { each ->
        val task = each as Test
        val answer = look.look(task)
        val why = answer.whyItMayRun
        if (why == null) {
            task.logger.info("[yoriwake] ${task.path}: no test runs for this change, so another change's result of none stands for it")
            task.systemProperty(CHANGE_STATE_PROPERTY, RUNS_NONE + "started ${JvmStart.digestOf(task)}, $HANDED${answer.handed}")
            RunsNone.note(task)
        } else {
            task.logger.info("[yoriwake] ${task.path}: its result is this change's alone, as a test may run: $why")
            val told = contents.map { (name, value) ->
                ":${name.substringAfter('.')}-" + runCatching { value.get() }.getOrElse { "unknown ${UUID.randomUUID()}" }
            }
            task.systemProperty(CHANGE_STATE_PROPERTY, changeKey + told.joinToString(""))
        }
        true
    }
    val state = { task: Test -> task.systemProperties[CHANGE_STATE_PROPERTY]?.toString() }
    keepOnlyWhatWasShown(test, mapDir) { state(it)?.takeIf { told -> told.startsWith(RUNS_NONE) }?.substringAfterLast(HANDED) }
    // For a build that replaced the task's conditions since, or whose own set more after: what no one looked at is no result to take.
    val looked = { task: Test -> state(task).let { it != null && (!it.startsWith(RUNS_NONE) || RunsNone.stands(task)) } }
    test.outputs.upToDateWhen { looked(it as Test) }
    test.outputs.doNotCacheIf("the task is not as it was when yoriwake noted what the change runs") { !looked(it as Test) }
    if (kept != null) test.outputs.doNotCacheIf(KEPT_SOURCE_MOVED) { state(it as Test)?.startsWith(RUNS_NONE) != true && !kept() }
}

/**
 * After a run told to run no test, whose test JVMs were to be handed [expected], keeps its result only when
 * each of them shows it ([RefusedStore]).
 */
private fun keepOnlyWhatWasShown(test: Test, mapDir: File, expected: (Test) -> String?) {
    val store = RefusedStore(File(test.temporaryDir, "yoriwake-attestation"), mapDir)
    test.addTestListener(store)
    test.doFirst(YORIWAKE_ACTION) { each ->
        val task = each as Test
        if (expected(task) != null) store.expect(task)
    }
    test.doLast(YORIWAKE_ACTION) { each ->
        val task = each as Test
        val handed = expected(task)
        val why = handed?.let(store::whyNot)
        if (why != null) {
            task.logger.info("[yoriwake] ${task.path}: this result stands for no other change, as $why")
            store.refuse(task)
        }
    }
}

/**
 * Refuses to select, so the whole suite runs, and has that run capture and date the map unless the
 * map was recorded in isolation. The console line is [reason], then [cause]; when [clears], it also
 * says whether this run's capture clears the refusal.
 */
private fun refuseAndRecord(
    test: Test,
    mapDir: File,
    observing: Boolean,
    fromBuildScript: TestPatterns,
    kind: RefusalKind,
    reason: String,
    cause: String,
    clears: Boolean,
) {
    refuse(test, kind, reason)
    val refusalJacoco = test.extensions.findByName("jacoco") as? JacocoTaskExtension
    test.doFirst(YORIWAKE_ACTION) {
        if (refusedAtExecution(test)) return@doFirst
        // Read here, where `--fail-fast` and the filter are final: a run that cannot date the
        // map must not promise that its capture clears the refusal.
        val undated = readFilterVerdict(test, fromBuildScript).undatedBy(test.failFast)
        SelectingStep.runEverything(GradleSelectingHost(test, refusalJacoco, mapDir), mapDir, observing, reason, cause, clears, undated)
    }
}

/**
 * The base a selecting run compares from, widened to the map's age, and the working tree's drift
 * since the capture. The run plan asks it once, before any decline is checked.
 */
internal fun selectionWidening(
    project: Project,
    settings: Settings,
    mapDir: File,
    buildMemo: BuildMemo?,
): RunPlan.Widening {
    val explicit = settings.base
    val base = when {
        explicit != null -> ChangeDetection.Base(explicit, Settings.BASE)
        else -> ChangeDetection.defaultBase(project.providers, project.rootDir, buildMemo)
            ?: noBaseFound()
    }
    val stampAge = widenBaseToMapAge(project, mapDir, base, buildMemo)
    // Only for a map whose stamp stands; the drift is the part of the map's age a commit
    // cannot state.
    val drift = if (stampAge is MapAge.Known) worktreeDrift(project, mapDir, buildMemo) else null
    val age = (drift as? WorkingTree.Drift.Unknown)?.let { MapAge.Unknown(it.kind, it.reason) }
        ?: stampAge
    return RunPlan.Widening(age, drift, base)
}

/**
 * Turns a run asked to select into a recording run, for each decline that held: it runs every
 * test, captures and dates the map. A map recorded with a JVM per test class is left as it is
 * unless this invocation records in isolation too, as on every other fallback. Registered
 * where the selection actions would be, so the named-tests and Develocity declines still run first.
 *
 * An observing run already records; only the selection it observes is declined.
 */
internal fun TestTaskWiring.declineSelection(test: Test, mapDir: File, runPlan: RunPlan) {
    val first = runPlan.declines.first()
    refuse(test, first.kind, first.reason)
    test.systemProperty(DECLINES_PROPERTY, runPlan.declines.joinToString(",") { it.kind.token })
    if (runPlan.observing) {
        val reasons = runPlan.declines.joinToString("; ") { it.reason }
        val leftAlone = declinedLeftAloneMarker(CoverageDecoder.recordsDir(mapDir))
        test.doFirst(YORIWAKE_ACTION) {
            // One a declined run left when its decode never ran must not discard this capture.
            leftAlone.delete()
            if (declinedUnderDevelocity(test) || declinedForNamedTests(test, first.kind)) return@doFirst
            test.logger.lifecycle(
                "[yoriwake] ${test.path}: $reasons, so a selecting run would run every test, and that is " +
                    "what this run observes."
            )
        }
        return
    }
    // Held from configuration time: a task action may not reach Task.extensions under the
    // configuration cache.
    val jacoco = test.extensions.findByName("jacoco") as? JacocoTaskExtension
    val reasons = runPlan.declines.map { it.reason }
    // A budgeted recording holds classes recorded alone too, and replaces such a map with one of its own.
    val isolatedCapture = settings.isolatedCapture || settings.isolatedWithinBudget != null
    val leftAlone = declinedLeftAloneMarker(CoverageDecoder.recordsDir(mapDir))
    test.doFirst(YORIWAKE_ACTION) {
        leftAlone.delete()
        if (declinedUnderDevelocity(test)) return@doFirst
        if (declinedForNamedTests(test, first.kind)) {
            // The decode reads it: this run is not selecting, yet captured nothing on purpose.
            runCatching {
                leftAlone.parentFile.mkdirs()
                leftAlone.writeText(NAMED_TESTS_LEFT_ALONE + "\n")
            }
            return@doFirst
        }
        val flag = if (runPlan.asked == RunPlan.Kind.COMPLEMENT) Settings.COMPLEMENT else Settings.SELECT
        SelectingStep.declined(GradleSelectingHost(test, jacoco, mapDir), mapDir, reasons, flag, isolatedCapture)
    }
}

/**
 * Leaves out of a complement run the tests the selecting run's record lists as ran, once the record's
 * stamp equals this run's: the commit, a clean tree, the task, the build, the classpath and the task's
 * configuration. The test JVM checks its own identity. A record that is missing or does not match
 * makes the run a recording full run, named; one that matches captures nothing and leaves the map,
 * and the record, as they are. With a trusted-map list, only a record from `<dir>` is used.
 *
 * The record is read at configuration, so its digest is a task input and a new record is never
 * `UP-TO-DATE`; its stamp is compared where the task starts, when the classpath and the task's
 * options are settled, as the selecting run read its own.
 */
internal fun TestTaskWiring.configureComplement(
    project: Project,
    test: Test,
    mapDir: File,
    runPlan: RunPlan,
    buildMemo: BuildMemo?,
    lineEndingsStrict: Boolean,
    buildOutputStrict: Boolean,
    identity: StampIdentity,
) {
    val from = runPlan.complementFrom ?: return
    val record = if (from.isEmpty()) {
        File(mapDir, AgentContract.SELECTION_FILE)
    } else {
        File(File(from).let { if (it.isAbsolute) it else File(project.rootDir, from) }, "${mapDir.name}/${AgentContract.SELECTION_FILE}")
    }
    val where = if (from.isEmpty()) "this build's map directory" else from
    // A record that cannot be read is no record: it costs a full run, never the build. Asked before
    // Gradle reads it, since a read that fails is a configuration cache problem however it is caught;
    // a missing record is still Gradle's to read, so a record written later is not missed.
    val text = if (!record.isFile || java.nio.file.Files.isReadable(record.toPath())) {
        project.providers.fileContents(project.objects.fileProperty().fileValue(record)).asText.orNull
    } else {
        null
    }
    val read = SelectionRecord.read(text)
    val unusable = when {
        // A trusted-map list makes a restored map directory unreviewed input, and the record in it is
        // outside the map's digest: only a record handed over by the run that wrote it is used.
        from.isEmpty() && settings.trustedMaps != null -> RefusalKind.COMPLEMENT_RECORD_MISMATCH to
            "the ${AgentContract.SELECTION_FILE} for ${test.path} in $where is not one the trusted-map list " +
            "vouches for, since a restored cache could have written it; with -P${Settings.TRUSTED_MAPS}, pass " +
            "the selecting run's own record as -P${Settings.COMPLEMENT}=<dir>"
        text == null && record.exists() -> RefusalKind.COMPLEMENT_NO_RECORD to
            "the ${AgentContract.SELECTION_FILE} for ${test.path} in $where cannot be read as a file"
        text == null -> RefusalKind.COMPLEMENT_NO_RECORD to
            "no ${AgentContract.SELECTION_FILE} for ${test.path} in $where: no selecting run that narrowed at a clean tree left one"
        read.failure() != null -> RefusalKind.COMPLEMENT_RECORD_MISMATCH to
            "the ${AgentContract.SELECTION_FILE} for ${test.path} in $where is unusable: ${read.failure()}"
        else -> null
    }
    // The record as an input: a new one must run the task again, and never find it up to date.
    test.inputs.property("yoriwake.complement", text?.let(::complementDigest) ?: "none")
    if (identity.strict) {
        // None of what it compares is an input of the task, whose earlier result would stand for a run that differs.
        test.outputs.upToDateWhen { false }
        // Nor may its result stand for a later complement without the setting.
        test.inputs.property("yoriwake.complementStampStrict", true)
        test.outputs.doNotCacheIf("complementStampStrict compares what is no input of the task") { true }
    }
    val leftAlone = declinedLeftAloneMarker(CoverageDecoder.recordsDir(mapDir))
    if (unusable != null) {
        val (kind, reason) = unusable
        refuse(test, kind, reason)
        test.doFirst(YORIWAKE_ACTION) {
            ChangeSetFile.complementRecord(mapDir).delete()
            if (declinedUnderDevelocity(test) || namedTestsLeftAlone(test, leftAlone)) return@doFirst
            test.logger.lifecycle("[yoriwake] ${test.path}: $reason, so every test runs and the map is recorded.")
        }
        return
    }
    // Everything the selecting run ran may be left out.
    allowAnEmptyRun(test, mapDir)
    val recorded = SelectionRecord.stampOf(read)
    val listed = read.ran().size
    // Held from configuration time: a task action may not reach Task.extensions under the
    // configuration cache.
    val jacoco = test.extensions.findByName("jacoco") as? JacocoTaskExtension
    val validated: String = text!!
    val rootDir = project.rootDir
    // A build directory outside the root holds build output the classpath stamp reads too, so the
    // last look compares it as well.
    val buildDirs = projectFacts(project, buildMemo).buildDirs.values.toList()
    val homes = dependencyHomes(project)
    test.doFirst(YORIWAKE_ACTION) {
        // Named here, not while configuring, as the change set is.
        val lastLook = LastLook.handOver(mapDir)
        val copy = ChangeSetFile.complementRecord(mapDir)
        copy.delete()
        LastLook.forget(mapDir)
        if (declinedUnderDevelocity(test) || namedTestsLeftAlone(test, leftAlone) || refusedAtExecution(test)) return@doFirst
        val mismatch = identity.observe(test, again = true).mismatchWith(recorded)
            ?: runCatching { copy.parentFile.mkdirs(); writeAtomically(copy, validated) }
                .exceptionOrNull()?.let { "its copy could not be written ($it)" }
            // The build's own doFirst actions run after this: the last look compares every file on
            // the classpath the stamp read again, its class files and a jar from elsewhere included.
            ?: when (val walk = runCatching {
                val text = TrackedText(rootDir, byBytes = lineEndingsStrict)
                ClasspathFiles.table(test.classpath.files, buildDirs, rootDir, homes, classes = true, text = text)
                    .plus(if (buildOutputStrict) ReadByPath.rows(ReadByPath.stamped(recorded.readByPath)) else emptyMap())
            }
                .getOrElse { ClasspathFiles.Walk.Refused(it.toString()) }) {
                is ClasspathFiles.Walk.Refused -> "the files on its classpath, which could not be digested (${walk.reason})"
                is ClasspathFiles.Walk.Found ->
                    runCatching {
                        LastLook.write(
                            mapDir, rootDir, buildDirs, classes = true, walk.digests, homes,
                            lineEndingsStrict = lineEndingsStrict,
                        )
                    }
                        .exceptionOrNull()?.let { "the files on its classpath, which could not be written to ${lastLook.name} ($it)" }
            }
        if (mismatch != null) {
            val reason = "the ${AgentContract.SELECTION_FILE} for ${test.path} in $where differs from this run in $mismatch"
            refuse(test, RefusalKind.COMPLEMENT_RECORD_MISMATCH, reason)
            test.logger.lifecycle("[yoriwake] ${test.path}: $reason, so every test runs and the map is recorded.")
            return@doFirst
        }
        test.systemProperty(AgentContract.COMPLEMENT_RECORD_PROPERTY, copy.absolutePath)
        applyCaptureDecision(
            test, mapDir, jacoco, observing = false,
            CaptureDecision(
                capture = false, fullRun = false, mapCurrent = false,
                reason = "leaving out the $listed tests the selecting run at ${recorded.commit?.take(12)} ran; nothing " +
                    "is instrumented, and the map and ${AgentContract.SELECTION_FILE} are left as they are.",
            ),
        )
    }
}

/**
 * Whether tests were named on this run, which then run whole and are captured by nothing; the decode
 * reads [leftAlone] and leaves the map as it is.
 */
private fun namedTestsLeftAlone(test: Test, leftAlone: File): Boolean {
    if (!declinedForNamedTests(test)) return false
    runCatching {
        leftAlone.parentFile.mkdirs()
        leftAlone.writeText(NAMED_TESTS_LEFT_ALONE + "\n")
    }
    return true
}

/** The selection record as one short value, standing in for it as a task input. */
private fun complementDigest(text: String): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

private const val NAMED_TESTS_LEFT_ALONE =
    "only the named tests run, so nothing is instrumented and the map is left alone."

private val NAMED_TESTS_REFUSALS = setOf(RefusalKind.TESTS_NAMED, RefusalKind.DECLINE_UNDETERMINED).map { it.token }

/** The kinds an action of the run itself decides; a later action leaves the run as they set it. */
private val EXECUTION_REFUSALS =
    setOf(
        RefusalKind.CHANGE_SET_STALE, RefusalKind.MAP_UNVERIFIED, RefusalKind.MAP_UNTRUSTED,
        RefusalKind.ENVIRONMENT_CHANGED, RefusalKind.ENVIRONMENT_UNRECORDED,
    )
        .map { it.token } + DEVELOCITY_REFUSALS + NAMED_TESTS_REFUSALS

/**
 * Whether this run declined selection because tests were named, or could not tell. [planned] is
 * the decline the run plan made at configuration: an undetermined one of its own is not about the
 * test filter.
 */
internal fun declinedForNamedTests(test: Test, planned: RefusalKind? = null): Boolean {
    val kind = test.systemProperties[REFUSED_KIND_PROPERTY]?.toString()
    return kind in NAMED_TESTS_REFUSALS && kind != planned?.token
}

/**
 * Declines selection on a task run with `--tests`: a developer who names tests expects every one of
 * them to run, so the filter Gradle applies decides alone. So does a run whose filter gained include
 * patterns after the build script ran, as an IDE's test launcher adds the tests it was asked for.
 * Decided at execution, from the filter itself: Gradle applies `--tests` after configuration, and a
 * test launcher's patterns after the configuration cache stored its entry. Registered after every
 * other selection action, so it runs before them, and each of them returns on it. A filter whose
 * patterns cannot be read declines too. [fromBuildScript] is the filter as the build script left it.
 */
internal fun TestTaskWiring.declineNamedTests(
    test: Test,
    mapDir: File,
    fromBuildScript: TestPatterns,
    observing: Boolean,
) {
    // Held from configuration time: a task action may not reach Task.extensions under the
    // configuration cache.
    val jacoco = test.extensions.findByName("jacoco") as? JacocoTaskExtension
    test.doFirst(YORIWAKE_ACTION) {
        if (declinedUnderDevelocity(test)) return@doFirst
        val (kind, reason) = readFilterVerdict(test, fromBuildScript).namedTestsDecline() ?: return@doFirst
        test.logger.lifecycle(
            "[yoriwake] ${test.path}: $reason, so selection is declined and every test the filter " +
                "matches runs."
        )
        refuse(test, kind, reason)
        // Listed beside any decline the run plan already made.
        val declined = test.systemProperties[DECLINES_PROPERTY]?.toString().orEmpty()
        test.systemProperty(DECLINES_PROPERTY, listOf(declined, kind.token).filter(String::isNotEmpty).joinToString(","))
        // Only part of the suite runs, so there is nothing to capture.
        applyCaptureDecision(
            test, mapDir, jacoco, observing,
            CaptureDecision(
                capture = false, fullRun = false, mapCurrent = false,
                reason = NAMED_TESTS_LEFT_ALONE,
            ),
        )
    }
}

private fun refusedAtExecution(test: Test) =
    test.systemProperties[REFUSED_KIND_PROPERTY]?.toString() in EXECUTION_REFUSALS

/** What `-Pyoriwake.trustedMaps` says of one map: [digest] is null when the list does not name it. */
internal class TrustedDigest(val digest: String?)

/**
 * The trusted-map list's entry for [mapDir], or null when no list was passed. Read through a
 * provider, so a reused configuration-cache entry sees a changed list. An unreadable list or a
 * malformed line fails the build: it is the caller's input.
 */
internal fun trustedDigest(project: Project, settings: Settings, mapDir: File): TrustedDigest? {
    val path = settings.trustedMaps ?: return null
    val flag = "-P${Settings.TRUSTED_MAPS}=$path"
    val file = File(path).let { if (it.isAbsolute) it else File(project.rootDir, path) }
    val text = project.providers.fileContents(project.objects.fileProperty().fileValue(file)).asText.orNull
        ?: throw InvalidUserDataException("[yoriwake] $flag: $file cannot be read.")
    val listed = try {
        MapProvenance.parseTrustedList(text, flag)
    } catch (malformed: IllegalArgumentException) {
        throw InvalidUserDataException(malformed.message.orEmpty())
    }
    return TrustedDigest(listed[mapDir.name])
}

/**
 * Runs the whole suite when the map is not one the trusted-map list vouches for: restored from a
 * cache the pull request could have written, its content is unreviewed. Registered after every
 * other selection action, so it runs first; registered only when a list was passed.
 */
private fun TestTaskWiring.refuseAnUnverifiedMap(
    project: Project,
    test: Test,
    mapDir: File,
    listed: String?,
    jacoco: JacocoTaskExtension?,
    observing: Boolean,
) {
    // Fingerprinted at execution, so a result cached under another verdict is never reused.
    val provenance = project.providers.of(MapProvenanceSource::class.java) {
        it.parameters.mapDir.set(mapDir.absolutePath)
        listed?.let { digest -> it.parameters.listed.set(digest) }
    }
    test.inputs.property("yoriwake.mapProvenance", provenance)
    test.doFirst(YORIWAKE_ACTION) {
        // A declined run leaves the map exactly as it was: no check, no clear.
        if (refusedAtExecution(test)) return@doFirst
        val (kind, reason) = MapProvenance.verify(mapDir, listed).refusal ?: return@doFirst
        // First, as a map no recording finished is on no list either.
        SelectingStep.sayUnfinished(GradleSelectingHost(test, jacoco, mapDir), mapDir)
        // Optimistic mode never writes the map, so it leaves the untrusted one to a safe run to replace.
        val optimistic = test.systemProperties[AgentContract.MODE_PROPERTY]?.toString() == Strictness.OPTIMISTIC.token()
        test.logger.lifecycle(
            "[yoriwake] ${test.path}: $reason, so the whole suite runs and " +
                (if (optimistic) "the map is left for a run without -P${Settings.MODE}=optimistic to record. " else "records a new map. ") +
                "A map narrows here only when -P${Settings.TRUSTED_MAPS} names its digest, as a " +
                "run on the default branch recorded it."
        )
        refuse(test, kind, reason)
        if (!optimistic) MapProvenance.clear(mapDir)
        runCatching { ChangeSetFile.of(mapDir).delete() }
        applyCaptureDecision(
            test, mapDir, jacoco, observing,
            decideCapture(mapDir, mapUsable = false, fullRun = true, learnable = emptySet()),
        )
    }
}

/**
 * Runs the whole suite when the test JVM's environment is not the one the map was recorded in, or
 * the map records none; see [EnvironmentFingerprint]. The capture it falls back to records the
 * environment as it is now, so the next run compares against it. Registered after the selecting
 * action, so it runs before it; the stale-change-set and provenance checks run earlier still.
 */
private fun TestTaskWiring.refuseAChangedEnvironment(
    test: Test,
    mapDir: File,
    rules: EnvironmentFingerprint.Rules,
    jacoco: JacocoTaskExtension?,
    observing: Boolean,
    strictStart: StrictStart,
) {
    test.doFirst(YORIWAKE_ACTION) {
        if (refusedAtExecution(test)) return@doFirst
        SelectingStep.refuseAChangedEnvironment(
            GradleSelectingHost(test, jacoco, mapDir), mapDir, environmentView(test, strict = strictStart), rules, observing,
        )
    }
}

/**
 * Runs the whole suite when the tree the tests will see, or the map, is not the one the change set
 * was computed from: a task earlier in this build, another build in the same checkout, or a
 * continuous build's later cycle, may have changed either after configuration. Registered after the
 * other selection actions, so it runs before them; only the provenance check, registered after it,
 * runs earlier.
 */
private fun TestTaskWiring.refuseAStaleChangeSet(
    project: Project,
    test: Test,
    mapDir: File,
    against: String,
    stamp: String?,
    paths: List<String>,
    jacoco: JacocoTaskExtension?,
    buildMemo: BuildMemo?,
    observing: Boolean,
    notReadByTests: List<String>,
    ideStateStrict: Boolean,
): ChangeSetCheck {
    // Plain values: a task action may not touch Project or its providers under the configuration
    // cache, so git is asked directly.
    val rootDir = project.rootDir
    val facts = projectFacts(project, buildMemo)
    val excluded = facts.excludedPaths
    val buildOutput = facts.buildOutput
    val sourceDirs = facts.sourceDirPaths
    // The same git call as the change set's own, answered from the build's memo.
    val configuredTracked = listOfNotNull(against, stamp)
        .map { ChangeDetection.trackedPaths(project.providers, rootDir, it, buildMemo) }
        .takeUnless { null in it }?.flatMap { it.orEmpty() }
    val check = ChangeSetCheck(rootDir, mapDir, against, stamp, paths, configuredTracked, excluded, buildOutput, notReadByTests, ideStateStrict)
    test.doFirst(YORIWAKE_ACTION) {
        // A provenance refusal already runs everything over a cleared map, which has no drift to compare.
        if (refusedAtExecution(test)) {
            return@doFirst
        }
        // Before anything here or in a later action reads the map: each test JVM compares it with the
        // map it reads. Set by an action, so it is no input of the task.
        test.systemProperty(AgentContract.CHANGE_SET_MAP_PROPERTY, FilterRule.mapIdentity(mapDir))
        val stale = check.stale() ?: return@doFirst
        val (reason, now) = stale
        test.logger.lifecycle("[yoriwake] ${test.path}: $reason, so the whole suite runs.")
        refuse(test, RefusalKind.CHANGE_SET_STALE, reason)
        // Never read under a refusal; deleted so a previous run's file is not mistaken for this one's.
        runCatching { ChangeSetFile.of(mapDir).delete() }
        if (now != null) {
            ForcingPaths.lines(test.path, ForcingPaths.classify(rootDir, mapDir, now - stale.configured, sourceDirs, against))
                .forEach { test.logger.lifecycle("[yoriwake] ${test.path}: $it") }
        }
        applyCaptureDecision(
            test, mapDir, jacoco, observing,
            decideCapture(
                mapDir,
                mapUsable = runCatching {
                    io.github.zeuspizza.yoriwake.agent.select.MapReader.read(mapDir).isUsable
                }.getOrDefault(false),
                fullRun = true,
                learnable = ChangeDetection.split(now ?: stale.configured, rootDir).classPrefixes,
                // The change set says nothing of what moved since another map's capture.
                ageKnown = !stale.otherMap,
            ),
        )
    }
    return check
}

/** Whether the tree and the map are the ones a build's change set was computed from, asked as a task runs. */
internal class ChangeSetCheck(
    private val rootDir: File,
    private val mapDir: File,
    private val against: String,
    private val stamp: String?,
    private val paths: List<String>,
    /** What git tracked of the change as the build was configured; null when it could not say. */
    private val configuredTracked: List<String>?,
    private val excluded: List<String>,
    /** What git lists as untracked is no change under these. */
    private val buildOutput: List<String>,
    private val notReadByTests: List<String>,
    private val ideStateStrict: Boolean,
) {
    /** Why they are not, with the change set [now], null when it cannot be told, beside the one [configured]. */
    data class Stale(val reason: String, val now: Set<String>?, val configured: Set<String>, val otherMap: Boolean)

    /** Null when they are. */
    fun stale(): Stale? {
        // The change set holds the diff from the capture commit of the map this build was configured
        // from. Another commit's map lacks its own; the same commit's is judged by the drift below.
        val found = readCaptureStamp(mapDir)
        // With no map then, one that names no commit is another map as well.
        val otherMap = found != stamp ||
            (stamp == null && File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).isFile)
        // The same union as at configuration: the diffs from the widened base and the capture
        // commit, and the drift.
        val listed = runCatching {
            val (tracked, untracked, listing) = TREES.ask(listOfNotNull(rootDir.path, against, stamp, "\u0000") + excluded + "\u0000" + buildOutput) {
                askGit()
            }
            if (tracked == null || untracked == null) return@runCatching null
            val drift = WorkingTree.driftOver(rootDir, mapDir, listing) as? WorkingTree.Drift.Moved
                ?: return@runCatching null
            val trackedThen = configuredTracked ?: return@runCatching null
            // Tracked at either time: a revert after configuration leaves it only in the first.
            Pair(tracked + trackedThen, tracked + untracked + drift.paths)
        }.getOrNull()
        // Build output and Gradle's state are written by the build itself between configuration and
        // now, such as a Kotlin session marker in an unignored `.kotlin/`; they are not a change.
        // A tracked path is never such noise, whatever directory it sits in.
        val buildState = WorkingTree.buildState(rootDir, excluded)
        val tracked = listed?.first.orEmpty().toSet()
        // What is no change to selection is no change here either, tracked or not; under
        // ideStateStrict a tracked IDE file is one.
        val declared = NotRead.declared(notReadByTests)
        val isNoise = { path: String ->
            (path !in tracked && buildState(path)) || (!ideStateStrict && NotRead.isIdeState(path)) || declared(path)
        }
        val configured = paths.filterNot(isNoise).toSet()
        // Another map's own diff is not in either set, so equal sets would say nothing.
        val now = listed?.second?.takeUnless { otherMap }?.filterNot(isNoise)?.toSet()
        if (now == configured) return null
        val reason = when {
            otherMap -> "the map changed after this build was configured (captured at " +
                "${stamp?.take(12) ?: "no commit"} then, ${found?.take(12) ?: "no commit"} now)"
            now == null -> "the change set could not be computed again when the task ran"
            else -> "the working tree changed after this build was configured " +
                "(${(now - configured).size + (configured - now).size} paths)"
        }
        return Stale(reason, now, configured, otherMap)
    }

    /** [stale], under way while the caller does something else. */
    fun asked(): Future<Stale?> = beside(::stale)

    /** Its questions side by side: every test task waits for the answers, and starting git takes longer than any of them. */
    private fun askGit(): Triple<List<String>?, List<String>?, List<String>?> {
        val direct = ChangeDetection.directRunner(rootDir)
        val top = beside { direct.run(TOP) }
        val git = ChangeDetection.Runner { if (it == TOP) top.get() else direct.run(it) }
        val tracked = listOfNotNull(against, stamp).distinct().map { base -> beside { ChangeDetection.trackedPaths(git, rootDir, base) } }
        val untracked = beside { ChangeDetection.untrackedPaths(git, buildOutput) }
        val answers = ConcurrentHashMap<List<String>, FutureTask<String?>>()
        val asking = { arguments: List<String> -> answers.computeIfAbsent(arguments) { beside { ChangeDetection.rawGit(rootDir, it) } } }
        // Told what it asks first, each question is under way when the listing waits for one.
        WorkingTree.askGit(excluded) { asking(it); "" }
        val listing = WorkingTree.listing(rootDir, excluded) { asking(it).get() }
        return Triple(tracked.map { it.get() }.takeUnless { null in it }?.flatMap { it.orEmpty() }, untracked.get(), listing)
    }

    private fun <T> beside(question: () -> T) =
        FutureTask(question).also { task -> Thread(task, "yoriwake asks git").apply { isDaemon = true }.start() }

    private companion object {
        val TOP = listOf("rev-parse", "--show-toplevel")

        /** What git finds changed: from the bases, untracked, and beside HEAD. */
        val TREES = AskedTogether<List<String>, Triple<List<String>?, List<String>?, List<String>?>>()
    }
}

/**
 * The declaration a selecting run applies, or null when no changed path matches [entries] or,
 * with [defaults] on, [PathIgnore.DEFAULTS], and none lies in a project outside its `src`, which
 * [LooseFiles] judges by the declaration too: a build with nothing to leave out asks git nothing
 * more. Plain values, read at configuration: a task action may not touch Project. A path outside
 * the root that git could not place is treated as outside, so it is kept. With [untrackedUnread] on,
 * any changed path may match, which only the run's action can tell. [looseSources] is asked only when
 * a changed path is a class source under no `src`; null turns `loose-source` off.
 */
internal fun pathIgnoreDeclaration(
    project: Project,
    entries: List<String>,
    defaults: Boolean,
    sourceDirs: List<String>,
    against: List<String>,
    paths: List<String>,
    buildMemo: BuildMemo?,
    untrackedUnread: Boolean = false,
    looseSources: () -> LooseSources? = { null },
): PathIgnore.Declaration? {
    val probe = pathIgnoreProbe(project, entries, defaults, sourceDirs, buildMemo)
        .let { if (untrackedUnread) it.withUntrackedUnread() else it }.withLooseSources(LooseSources.forChange(project.rootDir, paths, looseSources))
    if (paths.none { untrackedUnread || probe.matches(it) || probe.mayBeLoose(it) }) return null
    val outside = against.map { ChangeDetection.outsideRoot(project.providers, project.rootDir, it, buildMemo) }
    return probe.withOutsideRoot(if (null in outside) paths.toSet() else outside.flatMap { it.orEmpty() }.toSet())
}

/**
 * The declaration a selecting run applies, before the paths git reports outside the root are known:
 * what `yoriwakeDoctor` judges the defaults by.
 */
internal fun pathIgnoreProbe(
    project: Project,
    entries: List<String>,
    defaults: Boolean,
    sourceDirs: List<String>,
    buildMemo: BuildMemo?,
): PathIgnore.Declaration {
    val facts = projectFacts(project, buildMemo)
    return PathIgnore.Declaration(
        entries,
        project.rootDir,
        sourceDirs,
        buildLogicDirs(project),
        emptySet(),
        if (defaults) PathIgnore.DEFAULTS else emptyList(),
        moduleDirs = facts.moduleDirs.keys.toList(),
        includedBuildDirs = if (defaults) includedBuildDirs(project) else null,
        sourceSetNames = facts.sourceSetNames,
        nodeStrict = pathIgnoreNodeStrict(project),
    )
}

/**
 * The files among [inputs] under [rootDir] that neither are nor lie under one of [owned] (the test
 * task's classpath and test classes directories), root-relative. Gradle registers a directory input
 * as the files in it, so containment, not equality, decides. The [COVERAGE_AGENT_JARS] are left out.
 */
internal fun extraTaskInputs(rootDir: File, inputs: Set<File>, owned: Set<File>): List<String> {
    val root = rootDir.absoluteFile.normalize()
    val ownedDirs = owned.map { it.absoluteFile.normalize() }
    return inputs.map { it.absoluteFile.normalize() }
        .filter { file -> file.startsWith(root) && ownedDirs.none { file.startsWith(it) } }
        .map { it.relativeTo(root).invariantSeparatorsPath }
        .filterNot { path -> COVERAGE_AGENT_JARS.any { it.matches(path) } }
        .sorted()
}

/**
 * The agent jars yoriwake and Kover put in a project's build directory, wherever that is, which Gradle
 * then lists among the test task's inputs. Each is unpacked from a released dependency, so it carries
 * no file of the repository to a test.
 */
private val COVERAGE_AGENT_JARS = listOf(JacocoSwap.AGENT_JAR, "kover/kover-jvm-agent")
    .map { Regex("(.*/)?${Regex.escape(it)}-\\d[^/]*\\.jar") }

/** Whether [path] names a file a build reads as its own build logic, which a changed one may be judged by its effect. */
private fun buildFileName(path: String): Boolean = path.substringAfterLast('/').let { name ->
    name.endsWith(".gradle") || name.endsWith(".gradle.kts") || name.endsWith(".versions.toml") || name == "gradle.properties"
}

/**
 * The root-relative directories an `includeBuild` names in the settings file of this build or of a
 * build it includes, at any depth, `pluginManagement` blocks included: Gradle reports none of the
 * latter to a project plugin. Null when a settings file names a build by anything but a literal.
 */
internal fun includedBuildDirs(project: Project): List<String>? {
    val root = project.rootDir.absoluteFile.normalize()
    val found = mutableSetOf<String>()
    val queue = ArrayDeque(listOf(root) + buildLogicDirs(project).map { File(root, it) })
    val seen = mutableSetOf<File>()
    while (queue.isNotEmpty()) {
        val build = queue.removeFirst().absoluteFile.normalize()
        if (!seen.add(build)) continue
        for (name in BuildFileReach.SETTINGS) {
            val settings = File(build, name).takeIf(File::isFile) ?: continue
            val named = runCatching { PathIgnore.includedBuilds(settings.readText()) }.getOrNull() ?: return null
            named.forEach { written ->
                val dir = File(written).let { if (it.isAbsolute) it else File(build, written) }.absoluteFile.normalize()
                if (dir.startsWith(root) && dir != root) found += dir.relativeTo(root).invariantSeparatorsPath
                queue += dir
            }
        }
    }
    return found.sorted()
}

/** The project's `pathIgnoreNodeStrict`, false where the plugin's extension is absent. */
internal fun pathIgnoreNodeStrict(project: Project): Boolean =
    project.extensions.findByType(io.github.zeuspizza.yoriwake.gradle.YoriwakeExtension::class.java)
        ?.pathIgnoreNodeStrict?.getOrElse(false) ?: false

/** The root-relative directories of the builds this one includes, which hold build logic. */
internal fun buildLogicDirs(project: Project): List<String> =
    runCatching { project.gradle.includedBuilds.map { it.projectDir } }.getOrDefault(emptyList())
        .let { ForcingPaths.sourceDirs(project.rootDir, it) }

/**
 * Each changed path an entry matches, by name and content, read through a provider so a reused
 * configuration-cache entry sees the file change.
 */
internal fun ignoredContentDigest(project: Project, declaration: PathIgnore.Declaration, paths: List<String>): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    // Each switch only when on, so a build without it keeps the key it had. What `untracked-unread`
    // leaves out is not in by content: a log that only grew must not run the task again.
    (declaration.entries + "\u0000" + declaration.defaults + "\u0000" +
        listOfNotNull("node-strict".takeIf { declaration.nodeStrict }, "untracked-unread".takeIf { declaration.untrackedUnread }) +
        listOfNotNull("loose-source".takeIf { declaration.looseSources != null }))
        .forEach { digest.update(it.toByteArray(Charsets.UTF_8)); digest.update(0) }
    digest.addContents(project, paths.filter(declaration::matches))
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** Adds each of [paths] with its content or, for a directory git lists as one path, that directory's state. */
private fun java.security.MessageDigest.addContents(project: Project, paths: List<String>) {
    val memo = BuildMemo.of(project)
    paths.sorted().forEach { path ->
        val file = File(project.rootDir, path)
        val content = when {
            file.isFile -> {
                val state = {
                    project.providers.of(ChangedFileSource::class.java) { it.parameters.file.set(file.path) }
                }
                (memo?.provider("changed-file\u0000${file.path}", state) ?: state()).get().toByteArray(Charsets.UTF_8)
            }
            file.isDirectory -> {
                val state = {
                    project.providers.of(IgnoredDirectorySource::class.java) {
                        it.parameters.rootDir.set(project.rootDir.path)
                        it.parameters.path.set(path)
                    }
                }
                (memo?.provider("ignored-directory\u0000${project.rootDir.path}\u0000$path", state) ?: state()).get().toByteArray(Charsets.UTF_8)
            }
            else -> null
        }
        update(path.toByteArray(Charsets.UTF_8))
        update(0)
        update(content?.let { java.security.MessageDigest.getInstance("SHA-256").digest(it) } ?: ByteArray(0))
        update(0)
    }
}

/**
 * Under `ideStateStrict`, which of the changed IDE files a diff from [against] reports: one git starts
 * to track becomes a change without its name or content moving. Its content is an input of its own
 * ([changedContentInputs]).
 */
internal fun ideStateDigest(project: Project, paths: List<String>, against: List<String>, buildMemo: BuildMemo?): String {
    val ide = paths.filter(NotRead::isIdeState).sorted()
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    if (ide.isNotEmpty()) {
        val tracked = against.flatMapTo(mutableSetOf()) {
            ChangeDetection.trackedPaths(project.providers, project.rootDir, it, buildMemo).orEmpty()
        }
        ide.forEach { path ->
            digest.update(path.toByteArray(Charsets.UTF_8))
            digest.update(if (path in tracked) 1 else 0)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** A list setting as a suffix of the change set's key; null when it is empty, which leaves the key as it was. */
private fun listKey(name: String, entries: List<String>): String? {
    if (entries.isEmpty()) return null
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    entries.distinct().sorted().forEach { digest.update(it.toByteArray(Charsets.UTF_8)); digest.update(0) }
    return ":$name-" + digest.digest().joinToString("") { "%02x".format(it) }
}

/** The names [paths] declare, told once per build for every test task with the same change set. */
private fun changedNames(project: Project, paths: List<String>, buildMemo: BuildMemo?): ChangedNamesSource.Names {
    val create = {
        project.providers.of(ChangedNamesSource::class.java) {
            it.parameters.rootDir.set(project.rootDir.path)
            it.parameters.paths.set(paths)
        }
    }
    val key = (listOf("changed-names", project.rootDir.path) + paths).joinToString("\u0000")
    return ChangedNamesSource.Names.decode((buildMemo?.provider(key, create) ?: create()).get())
}

/**
 * Applies [decideCapture] to this run: instrument, or make instrumenting impossible by clearing
 * the records directory. Turning JaCoCo off with the listener on would record every test as
 * covering nothing.
 *
 * An [observing] run runs every test and captures as a recording run does, whatever the decision
 * says a selecting run would do.
 */
private fun applyCaptureDecision(
    test: Test,
    mapDir: File,
    jacoco: JacocoTaskExtension?,
    observing: Boolean,
    decided: CaptureDecision,
) = SelectingStep.applyCapture(GradleSelectingHost(test, jacoco, mapDir), mapDir, observing, decided)

/**
 * A selecting run's answers on a Gradle `Test` task: its console, its system properties, and its own
 * JaCoCo extension, held from configuration time as the configuration cache requires.
 */
private class GradleSelectingHost(
    private val test: Test,
    private val jacoco: JacocoTaskExtension?,
    private val mapDir: File,
    private val rootDir: File? = null,
    private val buildDirs: Collection<String> = emptyList(),
    private val homes: Map<String, File> = emptyMap(),
    private val stampedFiles: List<String> = emptyList(),
    private val normalization: RuntimeNormalization? = null,
    private val lineEndingsStrict: Boolean = false,
    /** Notes the paths the run counts; see [KeptSources]. */
    private val noteCounted: (Set<String>) -> Unit = {},
) : SelectingStep.Host {
    override val name: String get() = test.path

    override fun lifecycle(line: String) = test.logger.lifecycle(line)

    override fun warn(line: String) = test.logger.warn(line)

    override fun refuse(kind: RefusalKind, reason: String) = refuse(test, kind, reason)

    override fun property(name: String, value: String) {
        test.systemProperty(name, value)
    }

    // The build's own doFirst actions run after this one: the last look compares again.
    override fun handOver(compared: Map<String, String>, leftOutUnder: Map<String, String>): Boolean =
        runCatching {
            LastLook.write(
                mapDir, requireNotNull(rootDir), buildDirs, classes = false, compared, homes,
                stamped = stampedFiles, normalization = normalization, lineEndingsStrict = lineEndingsStrict,
                leftOutUnder = leftOutUnder,
            )
        }.isSuccess

    override fun counted(changed: Collection<String>, counted: Set<String>) {
        if (test.systemProperties[SELECT_PROPERTY]?.toString() == "true") noteCounted(counted)
    }

    override fun captureNothingButKeep(everyTest: Boolean): Boolean {
        val kind = test.systemProperties[REFUSED_KIND_PROPERTY]?.toString()
        val selects = kind == null && test.systemProperties[SELECT_PROPERTY]?.toString() == "true"
        // Off on the task already: there is nothing to keep.
        val kept = jacoco?.isEnabled == true && CarryWiring.keepsAgent(test, mapDir, everyTest && kind !in NAMED_TESTS_REFUSALS, selects, optimistic)
        if (!everyTest && selects) CarryWiring.narrows(test, jacoco?.takeIf { kept })
        if (!kept) captureNothing() else test.systemProperty(RECORDS_DIR_PROPERTY, "")
        return kept
    }

    override fun captureNothing() {
        test.systemProperty(RECORDS_DIR_PROPERTY, "")
        runCatching {
            JacocoScoping.switchOff(test, jacoco)
        }.onFailure {
            // Costs speed, not correctness. `warn`, because Gradle hides `info`.
            test.logger.warn(
                "[yoriwake] ${test.path}: could not switch instrumentation off ($it), so this run still " +
                    "pays the instrumentation toll while capturing nothing."
            )
        }
    }

    override fun flag(name: String) = "-P$name"

    override val explain: String get() = ForcingPaths.explainTask(test.path)

    override val fetchMaps: String get() = FetchMapTask.COMMAND

    // The property the wiring set for the test JVM, so the two cannot disagree.
    override val optimistic: Boolean
        get() = test.systemProperties[AgentContract.MODE_PROPERTY]?.toString() == Strictness.OPTIMISTIC.token()
}

/** [WorkingTree.drift] through a value source; one that could not be obtained is unlisted. */
private fun worktreeDrift(project: Project, mapDir: File, buildMemo: BuildMemo?): WorkingTree.Drift {
    val excluded = projectFacts(project, buildMemo).excludedPaths
    val listed = WorkingTree.configuredListing(project.rootDir, excluded, buildMemo) {
        ChangeDetection.cachedRawGit(project.providers, project.rootDir, buildMemo, it)
    }
    return WorkingTree.decode(
        runCatching {
            project.providers.of(WorkingTreeDriftSource::class.java) {
                it.parameters.rootDir.set(project.rootDir.absolutePath)
                it.parameters.mapDir.set(mapDir.absolutePath)
                // Left unset for an unlisted tree, which the source reads as exactly that.
                listed?.let { joined -> it.parameters.listed.set(joined) }
            }.get()
        }.getOrNull()
    )
}

private fun widenBaseToMapAge(
    project: Project,
    mapDir: File,
    base: ChangeDetection.Base,
    buildMemo: BuildMemo?,
): MapAge {
    val stampFile = project.objects.fileProperty()
        .fileValue(File(mapDir, CoverageDecoder.CAPTURE_COMMIT_FILE))
    // Validated as a sha before it reaches git, through the same helper as the capture
    // decision; see [validCaptureStamp].
    val stamp = validCaptureStamp(project.providers.fileContents(stampFile).asText.orNull)
    // Whether a map exists, through a provider so a configuration-cache entry is invalidated
    // when one appears.
    val versionFile = project.objects.fileProperty()
        .fileValue(File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE))
    val mapPresent = project.providers.fileContents(versionFile).asText.isPresent
    // Through providers as well: the next build after the map is recorded again must not reuse the answer.
    val recorded = { name: String ->
        project.providers.fileContents(project.objects.fileProperty().fileValue(File(mapDir, name))).asText.orNull
    }
    val dropped = droppedInclude(recorded(AgentContract.SCOPE_FILE), recorded(AgentContract.EFFECTIVE_SCOPE_FILE))
    return widenToMapAge(base, stamp, mapPresent, dropped) { a, b ->
        ChangeDetection.commonAncestor(project.providers, project.rootDir, a, b, buildMemo)
    }
}
