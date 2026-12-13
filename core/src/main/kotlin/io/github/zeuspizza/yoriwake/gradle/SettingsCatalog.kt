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
     * [Entry.replayNote] as the reason it is no row ([LISTED]).
     */
    enum class Replay { SELECTION, RECORDING, LISTED }

    /** What a build must have for the setting to change its selection, so the replay judges it. */
    enum class Applies { ANY_BUILD, PLAIN_JUNIT4, NOT_ISOLATED }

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
     * wherever it is offered. [bypass] marks a mode that drops the safe rule itself, which is never
     * offered. [mavenReplayNote] is why the replay on Maven lists a setting it judges on Gradle.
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
        /** Null for a setting the replay neither judges nor lists: an action, not a choice of selection. */
        val replay: Replay? = null,
        val applies: Applies = Applies.ANY_BUILD,
        val replayNote: String? = null,
        val mavenReplayNote: String? = null,
    ) {
        /** The setting's name in the replay's table: [name], or [OPTIMISTIC] for the mode. */
        val replayName: String
            get() = if (property == SettingNames.MODE) OPTIMISTIC else name

        /** Whether `yoriwakeReplay --per-setting` can judge the setting: it is a row, not only listed. */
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
        extension = "narrowPlainRunners", agentProperty = AgentContract.NARROW_PLAIN_RUNNERS_PROPERTY,
        cost = "whole plain JUnit 4 classes are left out, judged by the runner JUnit picks for each",
        replay = Replay.SELECTION, applies = Applies.PLAIN_JUNIT4,
        mavenReplayNote = "not on Maven: plain JUnit 4 is not selected on Maven",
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
    val pathIgnoreDefaults = extensionOnly("pathIgnoreDefaults", Type.Flag, true, Read.SELECTING, keysDigest = true)
    val pathIgnoreNodeStrict = extensionOnly("pathIgnoreNodeStrict", Type.Flag, false, Read.SELECTING, keysDigest = true)
    val stampedFiles = extensionOnly("stampedFiles", Type.Names, emptyList(), Read.SELECTING)
    val stampedConstants = extensionOnly("stampedConstants", Type.Names, emptyList(), Read.SELECTING)
    /** Deprecated for [pathIgnore]. */
    val notReadByTests = extensionOnly("notReadByTests", Type.Names, emptyList(), Read.SELECTING)
    val dependsOn = extensionOnly("dependsOn", Type.Names, emptyList(), Read.SELECTING)
    val environmentInclude = extensionOnly("environmentInclude", Type.Names, emptyList(), Read.ALWAYS)
    val systemPropertyIgnore = extensionOnly("systemPropertyIgnore", Type.Names, emptyList(), Read.ALWAYS)

    /**
     * Every entry. The order up to [replay] is the replay table's and the doctor's: a reorder
     * changes what they print.
     */
    val ENTRIES: List<Entry<*>> = listOf(
        select, observe, complement, fullRun, base, mode, enabled, trial, alwaysRun, trustedMaps,
        isolatedCapture, isolatedCaptureForks, isolatedCaptureBudget, recordSequentially, narrowPlainRunners,
        narrowDependencies, narrowLineOnlyChanges, measureToll, instrumentedSeconds, uninstrumentedSeconds, replay,
        fullRunBranches, fullRunEveryBuilds, fullRunEveryDays, largeChangeThreshold, pathIgnore, pathIgnoreDefaults,
        pathIgnoreNodeStrict, stampedFiles, stampedConstants, notReadByTests, dependsOn, environmentInclude,
        systemPropertyIgnore,
    )

    /** The entry whose `-P` key is [property]. */
    fun of(property: String): Entry<*>? = ENTRIES.firstOrNull { it.property == property }

    /** The entry named [name]. */
    fun named(name: String): Entry<*>? = ENTRIES.firstOrNull { it.name == name }

    private fun <T> extensionOnly(name: String, type: Type<T>, default: T, read: Read, keysDigest: Boolean = false) =
        Entry(name, type, default, property = null, narrowing = false, read, extension = name, mavenElement = name, keysDigest = keysDigest)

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
