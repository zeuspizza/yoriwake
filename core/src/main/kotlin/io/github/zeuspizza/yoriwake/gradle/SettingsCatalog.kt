package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.change.LargeChange

/**
 * Every user-facing setting of the plugin and the Maven plugin, declared once: its forms on each
 * host, its type and default, and whether it narrows, a narrowing one making a run select fewer
 * tests than the safe rule would. `yoriwakeDoctor` reads the mark to decide which block a setting
 * may be offered in, so a setting added without an entry cannot be offered as a plain
 * recommendation by being forgotten; the replay, the query's variants and the tests that hold each
 * host's readers and the docs to the catalog read the rest.
 */
internal object SettingsCatalog {

    /** When a run reads the setting. */
    enum class Read { SELECTING, RECORDING, ALWAYS }

    /**
     * How `yoriwakeReplay --per-setting` measures the setting: decided from the walk's maps
     * ([SELECTION]), from a map it records once at the start ([RECORDING]), or listed only, with
     * [Entry.replayNote] as the reason it is no row ([LISTED]). A setting that closes a gap by
     * leaving less out through `pathIgnore` is decided from the walk's maps too ([CLOSING]), at its
     * closing value: a row of its own, for what closing the gap costs, never in a combined row or a
     * recommendation.
     */
    enum class Replay { SELECTION, RECORDING, LISTED, CLOSING }

    /** What a build must have for the setting to change its selection, so the replay judges it. */
    enum class Applies { ANY_BUILD, PLAIN_JUNIT4, NOT_ISOLATED }

    /** Where a gap's evidence is read: each test task's facts, or the build's (its CI files). */
    enum class Level { TASK, BUILD }

    /**
     * A known case where the default skips a test that should run, which [Entry] closes when set to
     * [value]. [token] names the gap in `doctor.json` and the contract, [why] says which test is
     * skipped without it, [shown] is how the closing value prints in the line to add, [cost] what
     * closing it takes. A null [value] stands for any value given (a file the user names).
     */
    class Gap<out T>(
        val token: String,
        val why: String,
        val value: T,
        val shown: String,
        val cost: String,
        val level: Level,
        /** [why] on Maven, where the default leaves out less than on Gradle. */
        val whyOnMaven: String = why,
    ) {
        /** Whether [current], the setting's resolved value, already closes the gap. */
        fun closed(current: @UnsafeVariance T): Boolean = if (value == null) current != null else current == value
    }

    /** A setting's value type, as a build script or a POM assigns it. */
    sealed class Type<out T>(val kotlinName: String) {
        object Flag : Type<Boolean>("Boolean")
        object Count : Type<Int>("Int")
        object Text : Type<String>("String")
        object Names : Type<List<String>>("List<String>")
    }

    /**
     * One user-facing setting, declared once with every form it takes and the facts the lists and
     * checks built on the catalog need.
     *
     * [name] is the extension property where there is one, else the `-P` key without `yoriwake.`.
     * [property] is the `-P` key, null for a setting only the extension sets; for [enabled] it is
     * `yoriwake.disabled`, which turns the setting off. [extension] is the `yoriwake { }` property,
     * [mavenElement] the element of the Maven plugin's `<configuration>` and [mavenProperty] its `-D`
     * key, each null where the host has no such form. [agentProperty] is the test JVM's system
     * property that carries the setting's value to the agent, where the setting is passed as one.
     * [keysDigest] marks a setting the declared-path digest of a selecting run's task input reads;
     * [keysMap] one that decides where a task's map is kept (none today).
     *
     * [cost] says what a narrowing setting can skip, in a sentence that stands before its line
     * wherever it is offered; [stampedFiles] and [systemPropertyIgnore], lists the doctor offers
     * entries for, have one too. [bypass] marks a mode that drops the safe rule itself, which is never
     * offered. [mavenReplayNote] is why the replay on Maven lists a setting it judges on Gradle.
     * [closes] is the gap the setting closes, which the doctor offers it for where the build shows it.
     * [notOnMaven] is why the Maven plugin has no form of a setting that closes a gap.
     */
    data class Entry<T>(
        val name: String,
        val type: Type<T>,
        val default: T,
        val property: String?,
        val narrowing: Boolean,
        val read: Read,
        val extension: String? = null,
        val mavenElement: String? = null,
        val mavenProperty: String? = null,
        val agentProperty: String? = null,
        val keysDigest: Boolean = false,
        val keysMap: Boolean = false,
        val cost: String? = null,
        val bypass: Boolean = false,
        /** Null for a setting the replay neither judges nor lists. */
        val replay: Replay? = null,
        val applies: Applies = Applies.ANY_BUILD,
        val replayNote: String? = null,
        val mavenReplayNote: String? = null,
        val closes: Gap<T>? = null,
        val notOnMaven: String? = null,
    ) {
        /** The setting's name in the replay's table: [name], or [OPTIMISTIC] for the mode. */
        val replayName: String
            get() = if (property == SettingNames.MODE) OPTIMISTIC else name

        /**
         * Whether `yoriwakeReplay --per-setting` can recommend the setting: neither only listed nor
         * a [Replay.CLOSING] row.
         */
        val judged: Boolean get() = replay == Replay.SELECTION || replay == Replay.RECORDING

        /** Whether the Maven plugin reads the setting at all. */
        val onMaven: Boolean get() = mavenElement != null || mavenProperty != null
    }

    /** What the replay needs to know of the build to say which settings it judges. */
    class BuildFacts(
        /** Whether any test task runs plain JUnit 4. */
        val plainJUnit4: Boolean,
        /** Whether the build already records every test class in its own JVM. */
        val isolated: Boolean,
        /** The [Entry.property] of each setting the build already turns on. */
        val alreadyOn: Set<String>,
    )

    /** One catalog setting as the replay takes it: judged, or why not. */
    class ReplaySetting(val name: String, val replay: Replay, val judged: Boolean, val reason: String?)

    /**
     * Every setting the replay names, in catalog order, each judged or with its reason: one that
     * cannot change this build's selection, or one the build already turns on, which is then the
     * replay's default row. `yoriwakeDoctor` asks the same function.
     */
    fun replaySettings(facts: BuildFacts): List<ReplaySetting> = ENTRIES.mapNotNull { entry ->
        val replay = entry.replay ?: return@mapNotNull null
        val reason = when {
            replay == Replay.LISTED -> entry.replayNote
            entry.property?.let { it in facts.alreadyOn } == true -> "already on: the build turns it on, so the default row is this setting"
            entry.applies == Applies.PLAIN_JUNIT4 && !facts.plainJUnit4 ->
                "no test task runs plain JUnit 4, so it cannot change which tests run"
            entry.applies == Applies.NOT_ISOLATED && facts.isolated ->
                "the build already records every test class in its own JVM"
            else -> null
        }
        ReplaySetting(entry.replayName, replay, reason == null, reason)
    }

    val select = Entry(
        "select", Type.Flag, false, SettingNames.SELECT, narrowing = false, Read.SELECTING,
        mavenProperty = SettingNames.SELECT, agentProperty = AgentContract.SELECT_PROPERTY,
    )
    val observe = Entry(
        "observe", Type.Flag, false, SettingNames.OBSERVE, narrowing = false, Read.RECORDING,
        mavenProperty = SettingNames.OBSERVE, agentProperty = AgentContract.OBSERVE_PROPERTY,
    )
    /** Off, the build's own record (bare or `true`), or a directory holding a saved copy of one. */
    val complement = Entry<String?>(
        "complement", Type.Text, null, SettingNames.COMPLEMENT, narrowing = false, Read.SELECTING,
        mavenProperty = SettingNames.COMPLEMENT,
    )
    val fullRun = Entry(
        "fullRun", Type.Flag, false, SettingNames.FULL_RUN, narrowing = false, Read.SELECTING,
        mavenProperty = SettingNames.FULL_RUN,
    )
    val base = Entry<String?>(
        "base", Type.Text, null, SettingNames.BASE, narrowing = false, Read.SELECTING,
        mavenProperty = SettingNames.BASE,
    )
    /** `safe` or `optimistic`; the agent is passed only `optimistic`. */
    val mode = Entry(
        "mode", Type.Text, "safe", SettingNames.MODE, narrowing = true, Read.SELECTING, bypass = true,
        mavenProperty = SettingNames.MODE, agentProperty = AgentContract.MODE_PROPERTY,
        cost = "drops the shared-JVM windows a change opens, so a test that reached the change only " +
            "through state an earlier test left behind is skipped",
        replay = Replay.SELECTION,
    )
    /** On by default; Gradle turns it off with `-Pyoriwake.disabled`, Maven with `-Dyoriwake.enabled=false`. */
    val enabled = Entry(
        "enabled", Type.Flag, true, DISABLED, narrowing = false, Read.ALWAYS,
        extension = "enabled", mavenElement = "enabled", mavenProperty = ENABLED,
    )
    val trial = Entry("trial", Type.Flag, false, TRIAL, narrowing = false, Read.RECORDING)
    val alwaysRun = Entry(
        "alwaysRun", Type.Names, emptyList(), ALWAYS_RUN, narrowing = false, Read.SELECTING,
        extension = "alwaysRun", mavenElement = "alwaysRun", mavenProperty = ALWAYS_RUN,
        agentProperty = AgentContract.ALWAYS_RUN_PROPERTY,
    )
    val trustedMaps = Entry<String?>(
        "trustedMaps", Type.Text, null, SettingNames.TRUSTED_MAPS, narrowing = false, Read.SELECTING,
        mavenProperty = SettingNames.TRUSTED_MAPS,
        closes = Gap(
            "restored-map-unvetted",
            "a pull request can save a crafted map that its later runs restore, and that map can list any test as " +
                "passing and skip it",
            null, "<file>",
            "a list of the map digests your default-branch runs record, kept where a pull request cannot write it, " +
                "passed on pull-request runs only",
            Level.BUILD,
        ),
    )
    val isolatedCapture = Entry(
        "isolatedCapture", Type.Flag, false, SettingNames.ISOLATED_CAPTURE, narrowing = true, Read.RECORDING,
        mavenProperty = SettingNames.ISOLATED_CAPTURE,
        cost = "a map recorded with a fresh test JVM per class no longer selects the order-dependent " +
            "tests a shared map selected by accident",
        replay = Replay.RECORDING, applies = Applies.NOT_ISOLATED,
    )
    /** A count of test JVMs or `cores`. */
    val isolatedCaptureForks = Entry<String?>(
        "isolatedCaptureForks", Type.Text, null, SettingNames.ISOLATED_CAPTURE_FORKS, narrowing = false, Read.RECORDING,
        mavenProperty = SettingNames.ISOLATED_CAPTURE_FORKS,
    )
    /** A budget such as `2x`. */
    val isolatedCaptureBudget = Entry<String?>(
        "isolatedCaptureBudget", Type.Text, null, SettingNames.ISOLATED_CAPTURE_BUDGET, narrowing = true, Read.RECORDING,
        mavenProperty = SettingNames.ISOLATED_CAPTURE_BUDGET,
        cost = "the classes it records in their own JVMs no longer select the order-dependent tests " +
            "a shared map selected by accident",
        replay = Replay.RECORDING, applies = Applies.NOT_ISOLATED,
        mavenReplayNote = "records shared on Maven: recording within a budget is Gradle's alone so far",
    )
    val recordSequentially = Entry(
        "recordSequentially", Type.Flag, false, SettingNames.RECORD_SEQUENTIALLY, narrowing = true, Read.RECORDING,
        extension = "recordSequentially", mavenElement = "recordSequentially", mavenProperty = SettingNames.RECORD_SEQUENTIALLY,
        cost = "the map is recorded one test at a time, so a failure that shows only when tests run in " +
            "parallel is outside what it can see",
        replay = Replay.LISTED,
        replayNote = "not a row: it decides whether a build with in-JVM parallelism records at all, and the " +
            "replay records as the build is configured",
    )
    val narrowPlainRunners = Entry(
        "narrowPlainRunners", Type.Flag, false, NARROW_PLAIN_RUNNERS, narrowing = true, Read.SELECTING,
        extension = "narrowPlainRunners", mavenElement = "narrowPlainRunners", mavenProperty = NARROW_PLAIN_RUNNERS,
        agentProperty = AgentContract.NARROW_PLAIN_RUNNERS_PROPERTY,
        cost = "whole plain JUnit 4 classes are left out, judged by the runner JUnit picks for each",
        replay = Replay.SELECTION, applies = Applies.PLAIN_JUNIT4,
        mavenReplayNote = "not judged on Maven: the replay's query does not leave out plain JUnit 4 classes",
    )
    val narrowDependencies = Entry(
        "narrowDependencies", Type.Flag, false, SettingNames.NARROW_DEPENDENCIES, narrowing = true, Read.SELECTING,
        extension = "narrowDependencies", mavenElement = "narrowDependencies", mavenProperty = SettingNames.NARROW_DEPENDENCIES,
        cost = "a build file whose only change is a version literal runs only the tests whose JVM reached " +
            "a jar the bump moved, not every test",
        replay = Replay.SELECTION,
        mavenReplayNote = "not judged on Maven: the replay's query judges no dependency bump, so a POM's change " +
            "runs every test either way",
    )
    val narrowLineOnlyChanges = Entry(
        "narrowLineOnlyChanges", Type.Flag, false, SettingNames.NARROW_LINE_ONLY_CHANGES, narrowing = true, Read.SELECTING,
        extension = "narrowLineOnlyChanges", mavenElement = "narrowLineOnlyChanges",
        mavenProperty = SettingNames.NARROW_LINE_ONLY_CHANGES,
        cost = "an edit that moves only line information (a comment, a blank line) no longer runs every " +
            "test that executes the class, only those that could have seen its line numbers",
        replay = Replay.SELECTION,
    )
    val testWrittenPathsUnread = Entry(
        "testWrittenPathsUnread", Type.Flag, false, SettingNames.TEST_WRITTEN_PATHS_UNREAD, narrowing = true, Read.SELECTING,
        extension = "testWrittenPathsUnread", mavenElement = "testWrittenPathsUnread",
        mavenProperty = SettingNames.TEST_WRITTEN_PATHS_UNREAD, keysDigest = true,
        cost = "an untracked file the recording saw and no test read, such as a log the tests write, no longer runs " +
            "every test when it changes, so a test that only asks whether it exists or how big it is, that reads it " +
            "only once it is there, that reads it in another module, or that it reaches through the build, a " +
            "container or a server is skipped",
        replay = Replay.SELECTION,
    )
    val looseSourcesUnread = Entry(
        "looseSourcesUnread", Type.Flag, false, SettingNames.LOOSE_SOURCES_UNREAD, narrowing = true, Read.SELECTING,
        extension = "looseSourcesUnread", mavenElement = "looseSourcesUnread",
        mavenProperty = SettingNames.LOOSE_SOURCES_UNREAD, keysDigest = true,
        cost = "a tracked source file in no source set, such as a `.jbang/` script, that no class or build script " +
            "names no longer runs every test when it changes, only the tests from the first read of it on, so a test " +
            "that only asks whether it exists or how big it is, or that it reaches through a convention " +
            "plugin, a container or a server is skipped",
        replay = Replay.SELECTION,
    )
    /** Unlike the other flags, a build that sets it to `false` is not overridden by the command line. */
    val failFastOrder = Entry(
        "failFastOrder", Type.Flag, false, SettingNames.FAIL_FAST_ORDER, narrowing = false, Read.SELECTING,
        extension = "failFastOrder", mavenElement = "failFastOrder", mavenProperty = SettingNames.FAIL_FAST_ORDER,
        agentProperty = AgentContract.FAIL_FAST_ORDER_PROPERTY,
    )
    /** On by default: a line after a run of tests named by hand, which changes nothing. */
    val namedTestsHint = Entry(
        "namedTestsHint", Type.Flag, true, SettingNames.NAMED_TESTS_HINT, narrowing = false, Read.ALWAYS,
        extension = "namedTestsHint", mavenElement = "namedTestsHint", mavenProperty = SettingNames.NAMED_TESTS_HINT,
    )
    /** Unset by default: the changed-coverage report then judges, and never fails the build. */
    val maxUncoveredChangedLines = Entry<Int?>(
        "maxUncoveredChangedLines", Type.Count, null, SettingNames.MAX_UNCOVERED_CHANGED_LINES, narrowing = false, Read.ALWAYS,
        extension = "maxUncoveredChangedLines", mavenElement = "maxUncoveredChangedLines", mavenProperty = SettingNames.MAX_UNCOVERED_CHANGED_LINES,
    )
    /** Off by default: it changes the numbers of the build's own coverage report. */
    val carryCoverage = Entry(
        "carryCoverage", Type.Flag, false, SettingNames.CARRY_COVERAGE, narrowing = false, Read.ALWAYS,
        extension = "carryCoverage", mavenElement = "carryCoverage", mavenProperty = SettingNames.CARRY_COVERAGE,
    )
    /** Off by default: it changes the counts a dashboard or a gate reads from the build's JUnit XML report. */
    val reportDeselected = Entry(
        "reportDeselected", Type.Flag, false, SettingNames.REPORT_DESELECTED, narrowing = false, Read.ALWAYS,
        extension = "reportDeselected", mavenElement = "reportDeselected", mavenProperty = SettingNames.REPORT_DESELECTED,
    )
    val measureToll = Entry(
        "audit.measureToll", Type.Flag, false, SettingNames.MEASURE_TOLL, narrowing = false, Read.ALWAYS,
        mavenProperty = SettingNames.MEASURE_TOLL,
    )
    val instrumentedSeconds = Entry<String?>(
        "audit.instrumentedSeconds", Type.Text, null, SettingNames.INSTRUMENTED_SECONDS, narrowing = false, Read.ALWAYS,
        mavenProperty = SettingNames.INSTRUMENTED_SECONDS,
    )
    val uninstrumentedSeconds = Entry<String?>(
        "audit.uninstrumentedSeconds", Type.Text, null, SettingNames.UNINSTRUMENTED_SECONDS, narrowing = false, Read.ALWAYS,
        mavenProperty = SettingNames.UNINSTRUMENTED_SECONDS,
    )
    val replay = Entry(
        "replay", Type.Flag, false, SettingNames.REPLAY, narrowing = false, Read.ALWAYS,
        mavenProperty = SettingNames.REPLAY,
    )

    // The settings only the extension and the Maven plugin's <configuration> set: no -P or -D form.
    val fullRunBranches = extensionOnly("fullRunBranches", Type.Names, emptyList(), Read.SELECTING)
    val fullRunEveryBuilds = extensionOnly<Int?>("fullRunEveryBuilds", Type.Count, null, Read.SELECTING)
    val fullRunEveryDays = extensionOnly<Int?>("fullRunEveryDays", Type.Count, null, Read.SELECTING)
    val largeChangeThreshold = extensionOnly("largeChangeThreshold", Type.Count, LargeChange.DEFAULT_THRESHOLD, Read.SELECTING)
    val pathIgnore = extensionOnly("pathIgnore", Type.Names, emptyList(), Read.SELECTING, keysDigest = true)
    val pathIgnoreDefaults = extensionOnly(
        "pathIgnoreDefaults", Type.Flag, true, Read.SELECTING, keysDigest = true, replay = Replay.CLOSING,
        closes = Gap(
            "nested-build-run",
            "a test that runs a build kept beside this one in a process of its own, as a plugin's functional test " +
                "runs a sample, is skipped when only that build's files changed",
            false, "false",
            "every default goes, so a change to documentation, docs-site sources, API dumps or CI configuration " +
                "runs the tests that reach it again",
            Level.TASK,
        ),
    )
    val pathIgnoreNodeStrict = extensionOnly(
        "pathIgnoreNodeStrict", Type.Flag, false, Read.SELECTING, keysDigest = true, replay = Replay.CLOSING,
        closes = Gap(
            "node-script-reads",
            "a test that runs `node` on a script of a Node project kept beside the build, which then reads a " +
                "changed file there, is skipped",
            true, "true",
            "a change to that Node project runs this task's tests whenever a compiled class names `node`, as " +
                "an identifier such as `nodeId` does",
            Level.TASK,
        ),
    )
    val stampedFiles = extensionOnly(
        "stampedFiles", Type.Names, emptyList(), Read.SELECTING,
        cost = "a file the build writes onto the test class path holds the commit id, so after a new commit the tests " +
            "that read it run, and in a shared test JVM every test after them; the line leaves that file's content " +
            "out of the change, and a test whose result depends on it is skipped when only that changed",
    )
    val stampedConstants = extensionOnly("stampedConstants", Type.Names, emptyList(), Read.SELECTING)
    /** Deprecated for [pathIgnore]. */
    val notReadByTests = extensionOnly("notReadByTests", Type.Names, emptyList(), Read.SELECTING)
    val dependsOn = extensionOnly("dependsOn", Type.Names, emptyList(), Read.SELECTING)
    val environmentInclude = extensionOnly("environmentInclude", Type.Names, emptyList(), Read.ALWAYS)
    val systemPropertyIgnore = extensionOnly(
        "systemPropertyIgnore", Type.Names, emptyList(), Read.ALWAYS,
        cost = "a system property of the test JVM holds the commit id, so a selecting run after a new commit runs " +
            "every test; the line leaves the properties it matches, here those named below, out of the comparison, and a " +
            "test whose result depends on one of them is skipped when only they changed. Another property that " +
            "moves with each build still runs every test",
    )
    val secretNames = extensionOnly("secretNames", Type.Names, emptyList(), Read.ALWAYS)

    // The settings that close a known gap and are off by default: each runs more tests than the default.
    val loadedClassesStrict = Entry(
        "loadedClassesStrict", Type.Flag, false, SettingNames.LOADED_CLASSES_STRICT, narrowing = false, Read.ALWAYS,
        extension = "loadedClassesStrict", mavenElement = "loadedClassesStrict", mavenProperty = SettingNames.LOADED_CLASSES_STRICT,
        closes = Gap(
            "outside-process-loads",
            "a class of the build that only a process outside the test JVMs loads, such as a server the tests start " +
                "and call, is in no test JVM's loaded classes, so a change to it, or adding one it finds, runs no test",
            true, "true",
            "no run trusts the list of the classes the test JVMs loaded, so a change to a class no test executes " +
                "runs every test instead of none",
            Level.TASK,
        ),
    )

    val normalizationStrict = Entry(
        "normalizationStrict", Type.Flag, false, SettingNames.NORMALIZATION_STRICT, narrowing = false, Read.SELECTING,
        extension = "normalizationStrict",
        closes = Gap(
            "normalization-ignored",
            "a classpath file or jar manifest attribute the build's runtime classpath normalization ignores is no " +
                "change, so a test that reads and asserts on it is skipped when only it changed",
            true, "true",
            "a change to a file or attribute the normalization ignores runs the tests that read it, or every test " +
                "when the map cannot say which; `stampedFiles` still leaves out what it lists",
            Level.TASK,
        ),
        notOnMaven = "Maven has no runtime classpath normalization to honour",
    )
    val nativeReviewedStrict = Entry(
        "nativeReviewedStrict", Type.Flag, false, SettingNames.NATIVE_REVIEWED_STRICT, narrowing = false, Read.RECORDING,
        extension = "nativeReviewedStrict", mavenElement = "nativeReviewedStrict", mavenProperty = SettingNames.NATIVE_REVIEWED_STRICT,
        agentProperty = AgentContract.NATIVE_REVIEWED_STRICT_PROPERTY,
        closes = Gap(
            "native-reviewed-reads",
            "a reviewed native library handed the path of a class file, a jar or a file the build generates as data, " +
                "or reached by reflection past what its review covers, can depend on a changed class or file with no " +
                "load or read the capture sees",
            true, "true",
            "every native library load counts as unreviewed, so each test JVM that loads one runs every test after " +
                "that load whenever anything changes, from the next recording on",
            Level.TASK,
        ),
    )
    val editedTestClassStrict = Entry(
        "editedTestClassStrict", Type.Flag, false, SettingNames.EDITED_TEST_CLASS_STRICT, narrowing = false, Read.SELECTING,
        extension = "editedTestClassStrict", mavenElement = "editedTestClassStrict", mavenProperty = SettingNames.EDITED_TEST_CLASS_STRICT,
        closes = Gap(
            "test-class-handed-out",
            "an edited test class that a dependency's listener, filter or class orderer is handed during discovery, " +
                "or that a dependency's class names, can change another test with no call the capture sees",
            true, "true",
            "an edit to a test class runs every test of its JVM, not only its own tests and those after them",
            Level.TASK,
        ),
    )
    val otherModulesStrict = Entry(
        "otherModulesStrict", Type.Flag, false, SettingNames.OTHER_MODULES_STRICT, narrowing = false, Read.SELECTING,
        extension = "otherModulesStrict", mavenElement = "otherModulesStrict", mavenProperty = SettingNames.OTHER_MODULES_STRICT,
        closes = Gap(
            "other-module-reads",
            "a test that reaches another module's source, build script or other file without naming its path " +
                "(by joined names, a tree walk, the repository root, or a value a build script or settings helper " +
                "read from it) is skipped when only that file changed",
            true, "true",
            "a change to another module's file counts for this task's tests even where none of them can load or name " +
                "it, so a change in one module runs the tests of every module that judges it",
            Level.TASK,
            whyOnMaven = "a test that reaches another module's POM, or a file under its `src/`, without naming its path " +
                "(by joined names, a tree walk or the repository root) is skipped when only that file changed",
        ),
    )
    val secondEditStrict = Entry(
        "secondEditStrict", Type.Flag, false, SettingNames.SECOND_EDIT_STRICT, narrowing = false, Read.SELECTING,
        extension = "secondEditStrict",
        closes = Gap(
            "second-edit",
            "a test that ran and reads another module's Java, Kotlin, Groovy or Scala source without naming its path is not run " +
                "again after a second edit of that source in the same checkout, with no commit between: Gradle finds the task up to date",
            true, "true",
            "in one checkout, each further edit of another module's source runs this task again where a test of it runs " +
                "whatever changed: on 100 small modules that each have such a test, 19.9 s an edit instead of 2.6 s. A fresh " +
                "checkout, as in CI, pays nothing more, nor does a module in which no test runs",
            Level.TASK,
        ),
        notOnMaven = "Maven runs its tests on every build and finds none up to date",
    )
    val ideStateStrict = Entry(
        "ideStateStrict", Type.Flag, false, SettingNames.IDE_STATE_STRICT, narrowing = false, Read.ALWAYS,
        extension = "ideStateStrict", mavenElement = "ideStateStrict", mavenProperty = SettingNames.IDE_STATE_STRICT,
        closes = Gap(
            "ide-state-reads",
            "a test that reads a committed file under `.idea`, `.vscode` or `.fleet`, or a committed `*.iml` file, is " +
                "skipped when only that file changed",
            true, "true",
            "a change to a committed IDE file, such as a shared run configuration or the code style, is judged as any " +
                "other file's: it runs the tests recorded reading it, or every test when the map cannot say which",
            Level.TASK,
        ),
    )
    val lineEndingsStrict = Entry(
        "lineEndingsStrict", Type.Flag, false, SettingNames.LINE_ENDINGS_STRICT, narrowing = false, Read.ALWAYS,
        extension = "lineEndingsStrict", mavenElement = "lineEndingsStrict", mavenProperty = SettingNames.LINE_ENDINGS_STRICT,
        closes = Gap(
            "line-endings-converted",
            "a test that asserts the exact bytes of a text resource on its classpath is skipped when the map or " +
                "selection record comes from a checkout with other line endings",
            true, "true",
            "a map from a checkout with other line endings runs the tests recorded reading each text resource git " +
                "converts, or every test when the map cannot say which, and a selection record from one is not used; a map " +
                "recorded without the setting runs every test once; " +
                "or pin the files a test reads byte for byte with `eol=` in `.gitattributes`",
            Level.TASK,
        ),
    )
    val javaAgentStrict = Entry(
        "javaAgentStrict", Type.Flag, false, SettingNames.JAVA_AGENT_STRICT, narrowing = false, Read.ALWAYS,
        extension = "javaAgentStrict", mavenElement = "javaAgentStrict", mavenProperty = SettingNames.JAVA_AGENT_STRICT,
        closes = Gap(
            "java-agent-unobserved",
            "a Java agent yoriwake does not know that rewrites a JDK method can make it call or read what the capture does " +
                "not see, so a test that depends on it is skipped",
            true, "true",
            "every selecting run of this task runs the whole suite while such an agent is attached; the reviewed releases " +
                "of Mockito's, Byte Buddy's and Kover's agents do not count; a map recorded without the setting runs every test once",
            Level.TASK,
        ),
    )
    val nestedLauncherStrict = Entry(
        "nestedLauncherStrict", Type.Flag, false, SettingNames.NESTED_LAUNCHER_STRICT, narrowing = false, Read.ALWAYS,
        extension = "nestedLauncherStrict", mavenElement = "nestedLauncherStrict", mavenProperty = SettingNames.NESTED_LAUNCHER_STRICT,
        agentProperty = AgentContract.NESTED_LAUNCHER_STRICT_PROPERTY,
        closes = Gap(
            "nested-launcher-unseen",
            "with JUnit Platform listeners switched off, a launcher a test starts is filtered like the task's own, so " +
                "tests it should run are skipped",
            true, "true",
            "with listeners switched off, every selecting run of this task runs the whole suite; a pattern that spares " +
                "`io.github.zeuspizza.yoriwake.*` keeps them selecting; a map recorded without the setting runs every test once",
            Level.TASK,
        ),
    )
    val wrappedActionsStrict = Entry(
        "wrappedActionsStrict", Type.Flag, false, SettingNames.WRAPPED_ACTIONS_STRICT, narrowing = false, Read.ALWAYS,
        extension = "wrappedActionsStrict",
        closes = Gap(
            "wrapped-task-actions",
            "what a build that wraps every action of the test task sets or writes after yoriwake's last action is not " +
                "seen, so a test that depends on it is skipped",
            true, "true",
            "every selecting run of this task runs the whole suite while its actions are wrapped; a map recorded " +
                "without the setting runs every test once",
            Level.TASK,
        ),
        notOnMaven = "Surefire and Failsafe have no list of actions a build can wrap",
    )
    val buildOutputStrict = Entry(
        "buildOutputStrict", Type.Flag, false, SettingNames.BUILD_OUTPUT_STRICT, narrowing = false, Read.ALWAYS,
        extension = "buildOutputStrict", mavenElement = "buildOutputStrict", mavenProperty = SettingNames.BUILD_OUTPUT_STRICT,
        closes = Gap(
            "build-output-read-by-path",
            "a test that opens a generated file under a build directory by its path, off the test classpath, is skipped " +
                "when only that file changed",
            true, "true",
            "each such file is read again before every selecting run's tests; the tests that read one written while the " +
                "map's tests ran, such as a scratch file a test leaves under the build directory, run on every selecting run; on " +
                "Gradle, results of a test task whose tests read such files leave the build cache; a map recorded without the setting runs every test once",
            Level.TASK,
        ),
    )
    val aliasReadsStrict = Entry(
        "aliasReadsStrict", Type.Flag, false, SettingNames.ALIAS_READS_STRICT, narrowing = false, Read.ALWAYS,
        extension = "aliasReadsStrict", mavenElement = "aliasReadsStrict", mavenProperty = SettingNames.ALIAS_READS_STRICT,
        closes = Gap(
            "inner-alias-reads",
            "a test that reads a generated classpath file through a mount or drive alias of a directory inside the " +
                "project is skipped when only that file changed",
            true, "true",
            "while recording, each directory a test JVM reads a file in is compared once with the directories of the " +
                "build's classpath output; a map recorded without the setting runs every test once",
            Level.TASK,
        ),
    )
    val jvmArgumentsStrict = Entry(
        "jvmArgumentsStrict", Type.Flag, false, SettingNames.JVM_ARGUMENTS_STRICT, narrowing = false, Read.ALWAYS,
        extension = "jvmArgumentsStrict", mavenElement = "jvmArgumentsStrict", mavenProperty = SettingNames.JVM_ARGUMENTS_STRICT,
        closes = Gap(
            "jvm-arguments",
            "a test whose behaviour depends on a JVM option (heap, module opens, garbage collector) or on " +
                "`JAVA_TOOL_OPTIONS` is skipped when only that option changed outside a build file",
            true, "true",
            "a change to any option of the test JVM, or to a variable the JVM takes options from, runs every test " +
                "once, and so does the first run after it is turned on",
            Level.TASK,
        ),
    )
    val zoneAndLocaleStrict = Entry(
        "zoneAndLocaleStrict", Type.Flag, false, SettingNames.ZONE_AND_LOCALE_STRICT, narrowing = false, Read.ALWAYS,
        extension = "zoneAndLocaleStrict", mavenElement = "zoneAndLocaleStrict", mavenProperty = SettingNames.ZONE_AND_LOCALE_STRICT,
        closes = Gap(
            "machine-zone-and-locale",
            "a test whose result depends on the time zone or locale is skipped on a machine in another one than " +
                "the map was recorded in, where the build sets neither for the test JVM",
            true, "true",
            "a selecting run on a machine in another time zone or locale than the recording's runs every test, " +
                "and so does the first run after it is turned on",
            Level.TASK,
        ),
    )
    val environmentReadsStrict = Entry(
        "environmentReadsStrict", Type.Flag, false, SettingNames.ENVIRONMENT_READS_STRICT, narrowing = false, Read.ALWAYS,
        extension = "environmentReadsStrict", mavenElement = "environmentReadsStrict", mavenProperty = SettingNames.ENVIRONMENT_READS_STRICT,
        closes = Gap(
            "environment-reads",
            "a test switched by an environment variable that environmentInclude does not list is skipped when " +
                "only that variable changed",
            true, "true",
            "a change to any variable a test reads by name runs every test, on every build for one whose value " +
                "differs between builds, and so does the first run after it is turned on",
            Level.TASK,
        ),
    )
    val doFirstEnvironmentStrict = Entry(
        "doFirstEnvironmentStrict", Type.Flag, false, SettingNames.DO_FIRST_ENVIRONMENT_STRICT, narrowing = false, Read.ALWAYS,
        extension = "doFirstEnvironmentStrict",
        closes = Gap(
            "dofirst-environment",
            "a test switched by a system property, variable or JVM option the build sets in the test task's own " +
                "doFirst is skipped when only that value changed outside a build file",
            true, "true",
            "a value a doFirst action sets that differs between builds, such as a timestamp or a free port, runs " +
                "every test on every build until systemPropertyIgnore leaves it out, and the first run after it is " +
                "turned on runs every test",
            Level.TASK,
        ),
        notOnMaven = "a Maven test execution has no actions of its own that run before it",
    )
    val complementStampStrict = Entry(
        "complementStampStrict", Type.Flag, false, SettingNames.COMPLEMENT_STAMP_STRICT, narrowing = false, Read.SELECTING,
        extension = "complementStampStrict", mavenElement = "complementStampStrict", mavenProperty = SettingNames.COMPLEMENT_STAMP_STRICT,
        closes = Gap(
            "complement-unstamped",
            "a test the selecting run ran is left out of the complement run even when a variable it reads, its working " +
                "directory or an untracked file it reads by path differs between the two",
            true, "true",
            "a complement whose variables read by tests, working directory or untracked files read by path differ from the " +
                "selecting run's runs every test, and so does one where a test may have read every file, or writes a file " +
                "another reads; set it on both runs",
            Level.BUILD,
        ),
    )
    val attributeReadsStrict = Entry(
        "attributeReadsStrict", Type.Flag, false, SettingNames.ATTRIBUTE_READS_STRICT, narrowing = false, Read.ALWAYS,
        extension = "attributeReadsStrict", mavenElement = "attributeReadsStrict", mavenProperty = SettingNames.ATTRIBUTE_READS_STRICT,
        agentProperty = AgentContract.ATTRIBUTE_READS_STRICT_PROPERTY,
        closes = Gap(
            "file-attribute-reads",
            "a test that only asks a class or classpath file's size, time or existence, such as a class-size budget, " +
                "is skipped when that file changes",
            true, "true",
            "a test that asks after a project file runs when that file changes, each such query costs the recording a " +
                "check of its caller, and a map recorded without the setting runs every test once",
            Level.TASK,
        ),
    )
    val jdkInternalsStrict = Entry(
        "jdkInternalsStrict", Type.Flag, false, SettingNames.JDK_INTERNALS_STRICT, narrowing = false, Read.ALWAYS,
        extension = "jdkInternalsStrict", mavenElement = "jdkInternalsStrict", mavenProperty = SettingNames.JDK_INTERNALS_STRICT,
        agentProperty = AgentContract.JDK_INTERNALS_STRICT_PROPERTY,
        closes = Gap(
            "jdk-loader-internals",
            "a test that reaches a class through the JDK's class- or library-loading internals by reflection, or through " +
                "a class defined into a JDK package, is skipped when that class changes",
            true, "true",
            "a test that is let into those internals runs, with every test after it in its JVM, whenever a class changes, " +
                "and a map recorded without the setting runs every test once",
            Level.TASK,
        ),
    )
    /** Turns on every setting in [COVERED_BY_STRICT] the build does not set itself. */
    val strict = Entry(
        "strict", Type.Flag, false, SettingNames.STRICT, narrowing = false, Read.ALWAYS,
        extension = "strict", mavenElement = "strict", mavenProperty = SettingNames.STRICT,
    )

    /**
     * Every entry, in the order the replay table and the doctor list them: a reorder changes what
     * they print.
     */
    val ENTRIES: List<Entry<*>> = listOf(
        select, observe, complement, fullRun, base, mode, enabled, trial, alwaysRun, trustedMaps,
        isolatedCapture, isolatedCaptureForks, isolatedCaptureBudget, recordSequentially, narrowPlainRunners,
        narrowDependencies, narrowLineOnlyChanges, testWrittenPathsUnread, looseSourcesUnread, failFastOrder, namedTestsHint, maxUncoveredChangedLines, carryCoverage, reportDeselected,
        measureToll, instrumentedSeconds, uninstrumentedSeconds, replay,
        fullRunBranches, fullRunEveryBuilds, fullRunEveryDays, largeChangeThreshold, pathIgnore, pathIgnoreDefaults,
        pathIgnoreNodeStrict, stampedFiles, stampedConstants, notReadByTests, dependsOn, environmentInclude,
        systemPropertyIgnore, secretNames, loadedClassesStrict, normalizationStrict, nativeReviewedStrict,
        editedTestClassStrict, otherModulesStrict, secondEditStrict, ideStateStrict, lineEndingsStrict, javaAgentStrict,
        nestedLauncherStrict, wrappedActionsStrict, buildOutputStrict, aliasReadsStrict,
        jvmArgumentsStrict, zoneAndLocaleStrict, environmentReadsStrict, doFirstEnvironmentStrict,
        complementStampStrict, attributeReadsStrict, jdkInternalsStrict, strict,
    )

    /**
     * The settings [strict] turns on: every one that closes a known gap with a value of its own. A
     * setting whose closing needs the user's input, such as a file, has none and is left out.
     */
    val COVERED_BY_STRICT: List<Entry<*>> = ENTRIES.filter { it.closes?.value != null }

    /**
     * The settings in force, of a run that decides under [mode] and with [lineOnly] as its
     * `narrowLineOnlyChanges`, that may leave out a test that reached a changed class, by the name a query's
     * variants use. Every other narrowing setting decides which changes count or how the map is
     * recorded, so a class that did change still runs every test that reached it.
     */
    fun narrowings(mode: String, lineOnly: Boolean): List<String> =
        listOfNotNull(OPTIMISTIC.takeIf { mode != this.mode.default }, narrowLineOnlyChanges.name.takeIf { lineOnly })

    /** [entry]'s value when it is not given: its closing value under [strict], else its default. */
    fun <T> unset(entry: Entry<T>, strict: Boolean): T =
        if (strict && entry in COVERED_BY_STRICT) entry.closes!!.value else entry.default

    /** The entry whose `-P` key is [property]. */
    fun of(property: String): Entry<*>? = ENTRIES.firstOrNull { it.property == property }

    private fun <T> extensionOnly(
        name: String, type: Type<T>, default: T, read: Read, keysDigest: Boolean = false, closes: Gap<T>? = null,
        replay: Replay? = null, cost: String? = null,
    ) = Entry(
        name, type, default, property = null, narrowing = false, read, extension = name, mavenElement = name,
        keysDigest = keysDigest, cost = cost, closes = closes, replay = replay,
    )

    // The settings whose names live in the plugin's own `Settings` rather than in [SettingNames].
    const val DISABLED = "yoriwake.disabled"
    const val TRIAL = "yoriwake.trial"
    const val ALWAYS_RUN = "yoriwake.alwaysRun"
    const val NARROW_PLAIN_RUNNERS = "yoriwake.narrowPlainRunners"
    /** Maven's switch, where Gradle has [DISABLED]. */
    const val ENABLED = "yoriwake.enabled"

    /** Optimistic mode's name in the replay's table and in a query's variants. */
    const val OPTIMISTIC = "optimistic"
}
