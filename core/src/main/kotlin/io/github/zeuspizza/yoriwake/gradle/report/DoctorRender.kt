package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import io.github.zeuspizza.yoriwake.gradle.report.Doctor.Finding
import java.io.File

// The doctor's console lines and `doctor.json`. The opt-ins block always stands apart from the
// recommended settings, and each opt-in's cost is printed before its line.

/** The heading and first sentence of the block of settings that run fewer tests. */
internal const val OPT_INS_HEADING = "Opt-ins that run fewer tests"
internal const val OPT_INS_LEAD =
    "Off by default, because never skipping a test that should run outranks skipping more. Each runs " +
        "fewer tests than the safe rule; add one only if you accept what it can skip."

/** How many of an opt-in's details the console names; `doctor.json` holds every one. */
private const val OPT_IN_DETAILS = 20
internal const val RECOMMENDED_HEADING = "Recommended settings"

/** The heading and first sentence of the block of settings that close a known gap. */
internal const val CLOSES_HEADING = "Settings that close a known gap"
internal const val CLOSES_LEAD =
    "Off by default; each makes a run keep a test the default can skip, at the cost it names. Add one " +
        "where the evidence matches your tests."

/** What `strict`, set by [line], turns on: the [covers] settings offered, [among] others printed with it or before. */
internal fun strictSentence(line: String, covers: List<String>, among: Boolean = true): String =
    "${if (among) "Or set" else "Set"} $line: it turns on ${covers.dropLast(1).joinToString { "`$it`" }} and `${covers.last()}` where the build " +
        "does not set them itself, and every other setting that closes a known gap, each at its cost, later " +
        "releases' included."

/**
 * A closing setting's lines under [CLOSES_HEADING], each indented by [indent], with [strict] (the
 * line that turns on `strict`) named once after the lead when given. [offered] are the closes of the task,
 * those another task printed among them: they decide what `strict` is said to turn on.
 */
private fun closesLines(
    closes: List<Finding>,
    indent: String,
    heading: String = CLOSES_HEADING,
    strict: String? = null,
    offered: List<Finding> = closes,
): List<String> = buildList {
    if (closes.isEmpty() && strict == null) return@buildList
    add("$indent$heading")
    if (closes.isNotEmpty()) add("$indent  $CLOSES_LEAD")
    strict?.let {
        add("$indent  ${strictSentence(it, Doctor.strictCovers(offered), among = closes.isNotEmpty())}")
        DoctorHistory.strictLine(offered)?.let { h -> add("$indent    $h") }
    }
    closes.forEach { c ->
        add("$indent  ${c.sentence}")
        c.details.forEach { add("$indent      $it") }
        c.remedy?.let { add("$indent      costs: $it") }
        c.line?.let { add("$indent    $it") }
        c.history?.let { h -> h.lines().forEach { add("$indent      history: $it") } }
    }
}

private fun marker(f: Finding) = when (f.severity) {
    Doctor.Severity.BLOCKS -> "BLOCKS"
    Doctor.Severity.WIDENS -> "widens"
    Doctor.Severity.NARROWS -> "narrows"
    Doctor.Severity.INFO -> "ok"
}

private fun findingLines(f: Finding): List<String> = buildList {
    add("${marker(f).padEnd(7)} ${f.sentence}")
    f.details.forEach { add("        $it") }
    f.remedy?.let { add("        -> $it") }
}

internal fun Doctor.buildLines(build: Doctor.Build): List<String> = buildList {
    add("Build")
    build.findings.forEach { addAll(findingLines(it).map { "  $it" }) }
    if (build.recommended.isNotEmpty()) {
        add("$RECOMMENDED_HEADING (build)")
        build.recommended.forEach { r ->
            add("  ${r.sentence}")
            r.line?.let { add("    $it") }
        }
    }
    addAll(closesLines(build.closes, "", "$CLOSES_HEADING (build)"))
}

/** [offered] are the task's closes, where [report] holds only those no other task printed. */
internal fun Doctor.lines(report: Doctor.Report, offered: List<Finding> = report.closes): List<String> = buildList {
    add(report.task)
    report.findings.forEach { addAll(findingLines(it).map { "  $it" }) }
    if (report.recommended.isNotEmpty()) {
        add("  $RECOMMENDED_HEADING")
        report.recommended.forEach { r ->
            add("    ${r.sentence}")
            r.line?.let { add("      $it") }
        }
    }
    addAll(closesLines(report.closes, "  ", strict = report.strict, offered = offered))
    if (report.optIns.isNotEmpty()) {
        add("  $OPT_INS_HEADING")
        add("    $OPT_INS_LEAD")
        report.optIns.forEach { o ->
            add("    ${o.sentence}")
            o.details.take(OPT_IN_DETAILS).forEach { add("        $it") }
            if (o.details.size > OPT_IN_DETAILS) add("        and ${o.details.size - OPT_IN_DETAILS} more, all in ${Doctor.DOCTOR_FILE}")
            o.line?.let { add("      if you accept that: $it") }
        }
    }
}

/**
 * The doctors one build prints. What reads the same for several tasks is printed in full for the
 * first of them and named for the others, so a build of many modules does not repeat it;
 * `doctor.json` holds every task's whole report. A blocker's sentence is printed for every task.
 */
internal class DoctorConsole {
    private val said = HashSet<Any>()

    /** [report]'s lines as this build prints them. */
    @Synchronized
    fun lines(report: Doctor.Report): List<String> = buildList {
        val (blocks, others) = report.findings.partition { it.severity == Doctor.Severity.BLOCKS }
        val (repeated, fresh) = others.partition { !said.add(it) }
        val (known, closes) = report.closes.partition { !said.add(it) }
        val (knownRecommended, recommended) = report.recommended.partition { !said.add(it) }
        val (knownOptIns, optIns) = report.optIns.partition { !said.add(it) }
        // The task's own closes decide, not those left to print: what `strict` turns on may be printed already.
        val strict = report.strict?.takeIf(said::add)
        addAll(
            Doctor.lines(
                report.copy(
                    findings = report.findings.filter { it in blocks || it in fresh },
                    recommended = recommended,
                    closes = closes, optIns = optIns, strict = strict,
                ),
                offered = report.closes,
            ),
        )
        if (repeated.isEmpty() && known.isEmpty() && knownOptIns.isEmpty() && knownRecommended.isEmpty()) return@buildList
        val (ok, notOk) = repeated.partition { it.severity == Doctor.Severity.INFO }
        if (notOk.isNotEmpty()) add("  The same as for another task: ${notOk.map { it.token }.distinct().joinToString()}")
        if (ok.isNotEmpty()) add("  ok      ${ok.size} more ${if (ok.size == 1) "check" else "checks"}, the same as for another task")
        val settings = (known + knownOptIns).mapNotNull { it.setting ?: it.sentence.substringBefore(" narrows:").takeIf { _ -> it in knownOptIns } }
        if (knownRecommended.isNotEmpty()) add("  $RECOMMENDED_HEADING: the same as for another task")
        if (settings.isNotEmpty()) add("  Settings offered here too, as for another task: ${settings.distinct().joinToString { "`$it`" }}")
        add("  All of it: ${Doctor.DOCTOR_FILE} beside this task's map")
    }
}

/**
 * `--gap-history`'s lines for [title] (a task, or the build): each offered setting and its history,
 * and under `strict` the sum of the gaps it closes, when the doctor offers it.
 */
internal fun historyLines(title: String, closes: List<Finding>, strict: Boolean): List<String> = buildList {
    if (closes.none { it.history != null }) return@buildList
    add("$title: how often each gap's case came up recently, and what closing it costs")
    if (strict) DoctorHistory.strictLine(closes)?.let { add("  strict: $it") }
    closes.forEach { c ->
        val h = c.history ?: return@forEach
        add("  ${c.setting} (${c.gap})")
        h.lines().forEach { add("    $it") }
    }
}

/** [f] as a `doctor.json` object; [shownBy], when given, the tasks that showed a close in the map root's file. */
internal fun json(f: Finding, shownBy: Collection<String>? = null) = buildString {
    append("{\"token\": ").append(Json.string(f.token))
    append(", \"severity\": ").append(Json.string(f.severity.token))
    append(", \"source\": ").append(Json.string(f.source.token))
    append(", \"sentence\": ").append(Json.string(f.sentence))
    append(", \"remedy\": ").append(Json.string(f.remedy))
    append(", \"details\": ").append(Json.strings(f.details))
    append(", \"line\": ").append(Json.string(f.line))
    append(", \"setting\": ").append(Json.string(f.setting))
    append(", \"gap\": ").append(Json.string(f.gap))
    shownBy?.let { append(", \"shownBy\": ").append(Json.strings(it)) }
    f.history?.let { append(", \"history\": ").append(it.json()) }
    append("}")
}

private fun array(findings: List<Finding>) =
    if (findings.isEmpty()) "[]" else findings.joinToString(",\n    ", "[\n    ", "\n  ]") { json(it) }

/** Writes `doctor.json` beside the map: every finding as data, the build's included. */
internal fun Doctor.write(mapDir: File, build: Doctor.Build, report: Doctor.Report) {
    val text = buildString {
        append("{\n")
        append("  \"version\": ").append(Doctor.PAYLOAD_VERSION).append(",\n")
        append("  \"task\": ").append(Json.string(report.task)).append(",\n")
        append("  \"build\": ").append(array(build.findings)).append(",\n")
        append("  \"buildRecommended\": ").append(array(build.recommended)).append(",\n")
        append("  \"buildCloses\": ").append(array(build.closes)).append(",\n")
        append("  \"findings\": ").append(array(report.findings)).append(",\n")
        append("  \"recommended\": ").append(array(report.recommended)).append(",\n")
        append("  \"closes\": ").append(array(report.closes)).append(",\n")
        append("  \"optIns\": ").append(array(report.optIns)).append("\n")
        append("}\n")
    }
    mapDir.mkdirs()
    writeAtomically(File(mapDir, Doctor.DOCTOR_FILE), text)
}
