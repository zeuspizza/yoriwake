package io.github.zeuspizza.yoriwake.gradle

/**
 * Every user-facing setting of the plugin, marked narrowing or not: a narrowing one makes a run
 * select fewer tests than the safe rule would. `yoriwakeDoctor` reads the mark to decide which
 * block a setting may be offered in, so a setting added without an entry cannot be offered as a
 * plain recommendation by being forgotten.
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

    /**
     * [extension] is the `yoriwake { }` property where the extension has one. [cost] says what a
     * narrowing setting can skip, in a sentence that stands before its line wherever it is offered.
     * [bypass] marks a mode that drops the safe rule itself, which is never offered.
     */
    data class Entry(
        val property: String,
        val narrowing: Boolean,
        val read: Read,
        val extension: String? = null,
        val cost: String? = null,
        val bypass: Boolean = false,
        /** Null for a setting the replay neither judges nor lists: an action, not a choice of selection. */
        val replay: Replay? = null,
        val applies: Applies = Applies.ANY_BUILD,
        val replayNote: String? = null,
    ) {
        /** The setting's name in the replay's table: the extension property where there is one. */
        val replayName: String
            get() = when (property) {
                SettingNames.MODE -> OPTIMISTIC
                else -> extension ?: property.removePrefix("yoriwake.")
            }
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
            entry.property in facts.alreadyOn -> "already on: the build turns it on, so the default row is this setting"
            entry.applies == Applies.PLAIN_JUNIT4 && !facts.plainJUnit4 ->
                "no test task runs plain JUnit 4, so it cannot change which tests run"
            entry.applies == Applies.NOT_ISOLATED && facts.isolated ->
                "the build already records every test class in its own JVM"
            else -> null
        }
        ReplaySetting(entry.replayName, replay, reason == null, reason)
    }

    val ENTRIES: List<Entry> = listOf(
        Entry(SettingNames.SELECT, narrowing = false, Read.SELECTING),
        Entry(SettingNames.OBSERVE, narrowing = false, Read.RECORDING),
        Entry(SettingNames.COMPLEMENT, narrowing = false, Read.SELECTING),
        Entry(SettingNames.FULL_RUN, narrowing = false, Read.SELECTING),
        Entry(SettingNames.BASE, narrowing = false, Read.SELECTING),
        Entry(
            SettingNames.MODE, narrowing = true, Read.SELECTING, bypass = true,
            cost = "drops the shared-JVM windows a change opens, so a test that reached the change only " +
                "through state an earlier test left behind is skipped",
            replay = Replay.SELECTION,
        ),
        Entry(DISABLED, narrowing = false, Read.ALWAYS),
        Entry(TRIAL, narrowing = false, Read.RECORDING),
        Entry(ALWAYS_RUN, narrowing = false, Read.SELECTING),
        Entry(SettingNames.TRUSTED_MAPS, narrowing = false, Read.SELECTING),
        Entry(
            SettingNames.ISOLATED_CAPTURE, narrowing = true, Read.RECORDING,
            cost = "a map recorded with a fresh test JVM per class no longer selects the order-dependent " +
                "tests a shared map selected by accident",
            replay = Replay.RECORDING, applies = Applies.NOT_ISOLATED,
        ),
        Entry(SettingNames.ISOLATED_CAPTURE_FORKS, narrowing = false, Read.RECORDING),
        Entry(
            SettingNames.ISOLATED_CAPTURE_BUDGET, narrowing = true, Read.RECORDING,
            cost = "the classes it records in their own JVMs no longer select the order-dependent tests " +
                "a shared map selected by accident",
            replay = Replay.RECORDING, applies = Applies.NOT_ISOLATED,
        ),
        Entry(
            SettingNames.RECORD_SEQUENTIALLY, narrowing = true, Read.RECORDING, extension = "recordSequentially",
            cost = "the map is recorded one test at a time, so a failure that shows only when tests run in " +
                "parallel is outside what it can see",
            replay = Replay.LISTED,
            replayNote = "not a row: it decides whether a build with in-JVM parallelism records at all, and the " +
                "replay records as the build is configured",
        ),
        Entry(
            NARROW_PLAIN_RUNNERS, narrowing = true, Read.SELECTING, extension = "narrowPlainRunners",
            cost = "whole plain JUnit 4 classes are left out, judged by the runner JUnit picks for each",
            replay = Replay.SELECTION, applies = Applies.PLAIN_JUNIT4,
        ),
        Entry(
            SettingNames.NARROW_DEPENDENCIES, narrowing = true, Read.SELECTING, extension = "narrowDependencies",
            cost = "a build file whose only change is a version literal runs only the tests whose JVM reached " +
                "a jar the bump moved, not every test",
            replay = Replay.SELECTION,
        ),
        Entry(
            SettingNames.NARROW_LINE_ONLY_CHANGES, narrowing = true, Read.SELECTING,
            extension = "narrowLineOnlyChanges",
            cost = "an edit that moves only line information (a comment, a blank line) no longer runs every " +
                "test that executes the class, only those that could have seen its line numbers",
            replay = Replay.SELECTION,
        ),
        Entry(SettingNames.MEASURE_TOLL, narrowing = false, Read.ALWAYS),
        Entry(SettingNames.INSTRUMENTED_SECONDS, narrowing = false, Read.ALWAYS),
        Entry(SettingNames.UNINSTRUMENTED_SECONDS, narrowing = false, Read.ALWAYS),
        Entry(SettingNames.REPLAY, narrowing = false, Read.ALWAYS),
    )

    fun of(property: String): Entry? = ENTRIES.firstOrNull { it.property == property }

    // The settings whose names live in the plugin's own `Settings` rather than in [SettingNames].
    const val DISABLED = "yoriwake.disabled"
    const val TRIAL = "yoriwake.trial"
    const val ALWAYS_RUN = "yoriwake.alwaysRun"
    const val NARROW_PLAIN_RUNNERS = "yoriwake.narrowPlainRunners"

    /** Optimistic mode's name in the replay's table and in a query's variants. */
    const val OPTIMISTIC = "optimistic"
}
