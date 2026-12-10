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
    )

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
        ),
        Entry(DISABLED, narrowing = false, Read.ALWAYS),
        Entry(TRIAL, narrowing = false, Read.RECORDING),
        Entry(ALWAYS_RUN, narrowing = false, Read.SELECTING),
        Entry(SettingNames.TRUSTED_MAPS, narrowing = false, Read.SELECTING),
        Entry(
            SettingNames.ISOLATED_CAPTURE, narrowing = true, Read.RECORDING,
            cost = "a map recorded with a fresh test JVM per class no longer selects the order-dependent " +
                "tests a shared map selected by accident",
        ),
        Entry(SettingNames.ISOLATED_CAPTURE_FORKS, narrowing = false, Read.RECORDING),
        Entry(
            SettingNames.ISOLATED_CAPTURE_BUDGET, narrowing = true, Read.RECORDING,
            cost = "the classes it records in their own JVMs no longer select the order-dependent tests " +
                "a shared map selected by accident",
        ),
        Entry(
            SettingNames.RECORD_SEQUENTIALLY, narrowing = true, Read.RECORDING, extension = "recordSequentially",
            cost = "the map is recorded one test at a time, so a failure that shows only when tests run in " +
                "parallel is outside what it can see",
        ),
        Entry(
            NARROW_PLAIN_RUNNERS, narrowing = true, Read.SELECTING, extension = "narrowPlainRunners",
            cost = "whole plain JUnit 4 classes are left out, judged by the runner JUnit picks for each",
        ),
        Entry(
            SettingNames.NARROW_DEPENDENCIES, narrowing = true, Read.SELECTING, extension = "narrowDependencies",
            cost = "a build file whose only change is a version literal runs only the tests whose JVM reached " +
                "a jar the bump moved, not every test",
        ),
        Entry(
            SettingNames.NARROW_LINE_ONLY_CHANGES, narrowing = true, Read.SELECTING,
            extension = "narrowLineOnlyChanges",
            cost = "an edit that moves only line information (a comment, a blank line) no longer runs every " +
                "test that executes the class, only those that could have seen its line numbers",
        ),
        Entry(SettingNames.MEASURE_TOLL, narrowing = false, Read.ALWAYS),
        Entry(SettingNames.INSTRUMENTED_SECONDS, narrowing = false, Read.ALWAYS),
        Entry(SettingNames.UNINSTRUMENTED_SECONDS, narrowing = false, Read.ALWAYS),
    )

    fun of(property: String): Entry? = ENTRIES.firstOrNull { it.property == property }

    // The settings whose names live in the plugin's own `Settings` rather than in [SettingNames].
    const val DISABLED = "yoriwake.disabled"
    const val TRIAL = "yoriwake.trial"
    const val ALWAYS_RUN = "yoriwake.alwaysRun"
    const val NARROW_PLAIN_RUNNERS = "yoriwake.narrowPlainRunners"
}
