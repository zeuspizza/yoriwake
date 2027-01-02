package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import java.io.File
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong

// The lines and the `doctor.json` object of the table of settings. Nothing here but names of settings
// and test tasks: no path, no value of a setting, no text of an error.

/** What a build says of its first recording when the table cannot be had. */
internal fun SettingsTable.unavailable(host: Doctor.Host, where: SettingsTable.Where = SettingsTable.Where.HERE) =
    "First recording done. The table of what each setting would change could not be worked out here" + when (where) {
        SettingsTable.Where.HERE -> "; see ${doctor(host)}"
        else -> "."
    }

/** What the doctor says instead. */
internal const val NO_SETTINGS_TABLE = "The table of what each setting would change could not be worked out from this build's maps."

/** What a build whose tests take too little time to gain from a setting says of its first recording. */
internal fun SettingsTable.small(host: Doctor.Host, tests: Int, seconds: Double, configured: Boolean, where: SettingsTable.Where) =
    "First recording done: ${tests(tests)}, ${duration(seconds)}. ${tooLittle(configured)}" + when (where) {
        SettingsTable.Where.HERE -> " The settings: ${doctor(host)}"
        SettingsTable.Where.INCLUDED_BUILD -> " $IN_ITS_OWN_BUILD"
        SettingsTable.Where.TRIAL -> ""
    }

private fun tooLittle(configured: Boolean) = "That is too little to gain from a setting; keep ${if (configured) "your settings" else "the defaults"}."

private fun doctor(host: Doctor.Host) =
    if (host == Doctor.Host.MAVEN) DoctorReplay.MAVEN_COMMAND.substringBefore(" -D${SettingNames.REPLAY}") else "./gradlew yoriwakeDoctor"

/** An included build's task has another path, and its doctor another command, from the build that includes it. */
private const val IN_ITS_OWN_BUILD = "These tests are an included build's: run ./gradlew yoriwakeDoctor in its own directory for what to try."

/** A trial's recording lies outside the build, which may not have yoriwake at all. */
private const val AFTER_A_TRIAL = "What to try comes with the first recording once yoriwake is in the build: this trial's is not kept for it."

/**
 * [table]'s lines, after a first recording ([recording]) or in the doctor, whose table says every
 * setting where the other counts the rare ones. Commands only where they work as printed. [ci] is the
 * build's CI configuration, which only the doctor reads.
 */
internal fun SettingsTable.lines(
    table: SettingsTable.Table,
    recording: Boolean,
    where: SettingsTable.Where = SettingsTable.Where.HERE,
    ci: List<Doctor.CiFile>? = null,
): List<String> = buildList {
    val size = "${tests(table.tests)}, ${duration(table.seconds)}"
    if (recording) {
        add("First recording done: this full test run ($size) is what yoriwake learns from. What each")
        add("setting would change here, estimated from it, for a typical edit to one class:")
    } else {
        add("What each setting would change here, estimated from the last full test run that recorded")
        add("($size), for a typical edit to one class:")
    }
    val shown = table.rows.filter { !recording || where != SettingsTable.Where.HERE || it.name !in SettingsTable.RARE }
    val rare = table.rows.size - shown.size
    val cells = listOf(listOf("Setting", "Tests run per edit", "Can it miss a failing test?", "What it costs")) +
        shown.map { row ->
            val cost = row.cost?.replaceFirst("the full run", if (recording) "this full run" else "the full run") ?: "-"
            listOf(row.name, text(row.tests), row.canSkip.text, cost)
        } + listOfNotNull(
            listOf(
                "$rare more, for rare cases", "cannot be estimated", SettingsTable.CanSkip.YES.text,
                "no extra time; see ${doctor(table.host)}",
            ).takeIf { rare > 0 },
        )
    // A cell as wide as its column still ends one space before the next.
    val widths = listOf(27, 22, 34).mapIndexed { i, least -> maxOf(least, cells.maxOf { it[i].length } + 1) }
    cells.forEach { row -> add("  " + widths.indices.joinToString("") { row[it].padEnd(widths[it]) } + row.last()) }
    if (table.leftOut.isNotEmpty()) add("Not counted, as no map of it can be read: ${table.leftOut.joinToString()}")
    when (where) {
        SettingsTable.Where.HERE -> {
            addAll(advice(table))
            if (table.advice in WORTH_A_TRY && table.rows.any { it.name == SettingsCatalog.isolatedCapture.name }) {
                addAll(Doctor.nightlyIsolation(ci))
            }
        }
        SettingsTable.Where.TRIAL -> add(AFTER_A_TRIAL)
        SettingsTable.Where.INCLUDED_BUILD -> add(IN_ITS_OWN_BUILD)
    }
}

/** The advice that leaves a setting to try; the rest says to keep what is on. */
private val WORTH_A_TRY = setOf(SettingsTable.Advice.TRY_BUDGET, SettingsTable.Advice.MEASURE, SettingsTable.Advice.CANNOT_TELL)

private fun advice(table: SettingsTable.Table): List<String> {
    val share = (table.rows.first().tests as? SettingsTable.Tests.Share)?.share ?: 1.0
    val many = when {
        share >= 0.9 -> "nearly all run"
        share >= 0.5 -> "most run"
        else -> "many run"
    }
    val process = "Your tests share one Java process${if (table.tasks > 1) " per test task" else ""}, through which an edit may affect any of them, so $many."
    val measure = if (table.host == Doctor.Host.MAVEN) {
        listOf("    ${DoctorReplay.MAVEN_COMMAND}", "It runs your last ${DoctorReplay.DEFAULT_COMMITS} commits with each setting and takes ${atLeast(table)}.")
    } else {
        listOf("    ${DoctorReplay.COMMAND}  (your last ${DoctorReplay.DEFAULT_COMMITS} commits with each setting; ${atLeast(table)})")
    }
    val configured = table.rows.first().name != SettingsTable.AS_IT_IS
    return when (table.advice) {
        SettingsTable.Advice.TRY_BUDGET -> listOf(
            "Worth trying: ${SettingsTable.BUDGET}. $process",
            "This gives the test classes that gain most a process of their own while recording. You may skip many more tests, or hardly",
            "any: only trying shows it. Do this full run once more with it, then run with -P${SettingNames.SELECT} as usual; each of",
            "those runs says how many tests it ran:",
            "    ${table.command}",
            "To measure instead of trying: ${measure.single().trim()}",
        )
        SettingsTable.Advice.MEASURE -> listOf(
            process, "Which setting helps, this recording cannot tell. Keep the defaults, or measure it once:",
        ) + measure
        SettingsTable.Advice.CANNOT_TELL -> listOf(
            "This recording cannot tell which setting would help. Keep the defaults, or measure it once:",
        ) + measure
        SettingsTable.Advice.KEEP -> listOf(
            "Keep ${if (configured) "your settings" else "the defaults"} for now: this recording shows no setting that would clearly skip more tests without a risk.",
        )
        SettingsTable.Advice.SMALL -> listOf(tooLittle(configured))
        SettingsTable.Advice.OFF_THE_PLATFORM -> listOf(
            "Your tests do not run on the JUnit Platform, and yoriwake runs all such tests after any edit" +
                (if (table.rows.size > 1) " unless narrowPlainRunners is on." else "."),
        )
        SettingsTable.Advice.STARTS_NEXT -> listOf(
            "The setting that records test classes in a process of their own is on, and this map was recorded without it: it starts",
            // A selecting run records in shared JVMs, one that has to run every test included.
            "with the next full run without ${table.host.flag}${SettingNames.SELECT}.",
        )
    }
}

private fun tests(count: Int) = String.format(Locale.ROOT, "%,d", count) + if (count == 1) " test" else " tests"

private fun text(tests: SettingsTable.Tests) = when (tests) {
    is SettingsTable.Tests.Share -> if (tests.share in 0.0..0.005) "under 1%" else "${(tests.share * 100).roundToInt()}%"
    // Down, as it is a lower end.
    is SettingsTable.Tests.AtLeast -> floor(tests.share * 100 + 1e-9).toInt().let { (if (it == 0) "under 1%" else "$it%") + ", or far more" }
    is SettingsTable.Tests.Words -> tests.text
}

/** [seconds] as a person says it, to the second. */
private fun duration(seconds: Double): String {
    val all = maxOf(1, seconds.roundToLong())
    return when {
        all < 60 -> "$all s"
        all < 3600 -> "${all / 60} min" + (all % 60).let { if (it == 0L) "" else " $it s" }
        else -> "${all / 3600} h" + (all % 3600 / 60).let { if (it == 0L) "" else " $it min" }
    }
}

/** How long a replay takes, rounded down: it also builds each commit, which no recording says the time of. */
private fun atLeast(table: SettingsTable.Table): String {
    val minutes = table.replayAtLeastSeconds / 60
    return when {
        minutes < 1 -> "a few minutes"
        minutes == 1L -> "at least 1 minute"
        minutes < 10 -> "at least $minutes minutes"
        minutes < 60 -> "at least ${minutes / 10 * 10} minutes"
        minutes < 120 -> "at least 1 hour"
        else -> "at least ${minutes / 60} hours" + if (table.replayAsks) ", and it asks before going on past two" else ""
    }
}

/** [table] as the root `doctor.json`'s `settingsTable`. */
internal fun SettingsTable.json(table: SettingsTable.Table): String = buildString {
    fun number(value: Double, digits: Int) = String.format(Locale.ROOT, "%.${digits}f", value)
    append("{\"tests\": ").append(table.tests)
    append(", \"testSeconds\": ").append(number(table.seconds, 1))
    append(", \"classes\": ").append(table.classes)
    append(", \"rows\": ").append(
        table.rows.joinToString(",\n      ", "[\n      ", "\n    ]") { row ->
            val share = when (val tests = row.tests) {
                is SettingsTable.Tests.Share -> number(tests.share, 4)
                is SettingsTable.Tests.AtLeast -> number(tests.share, 4)
                is SettingsTable.Tests.Words -> "null"
            }
            "{\"name\": ${Json.string(row.name)}, \"basis\": ${Json.string(row.tests.basis.token)}, \"share\": $share, " +
                "\"canSkip\": ${Json.string(row.canSkip.token)}, \"cost\": ${Json.string(row.cost)}, \"line\": ${Json.string(row.line)}}"
        },
    )
    append(", \"recommended\": ").append(Json.string(SettingsTable.BUDGET.takeIf { table.advice == SettingsTable.Advice.TRY_BUDGET }))
    append(", \"replayAtLeastSeconds\": ").append(table.replayAtLeastSeconds)
    append(", \"leftOut\": ").append(Json.strings(table.leftOut)).append("}")
}

/** Puts [table] into the root [file] the doctor of this build wrote, which has none until every task was looked at. */
internal fun SettingsTable.addTo(file: File, table: SettingsTable.Table) {
    val text = file.takeIf(File::isFile)?.readText() ?: return
    if (NO_TABLE_YET in text) writeAtomically(file, text.replace(NO_TABLE_YET, "\"settingsTable\": ${json(table)}"))
}

/** The root `doctor.json`'s table before [addTo], and where a replay measured the settings. */
internal const val NO_TABLE_YET = "\"settingsTable\": null"
