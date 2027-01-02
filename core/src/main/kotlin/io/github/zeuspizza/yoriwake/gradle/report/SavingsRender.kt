package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import io.github.zeuspizza.yoriwake.gradle.report.RunHistory.Run
import java.io.File
import java.math.BigDecimal
import java.math.MathContext
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/** What a savings report was asked for. */
internal class SavingsRequest(
    val mapDir: File,
    /** The build's own root. */
    val rootDir: File,
    val task: String,
    val days: Int,
    /** Directories that hold runs of other checkouts, such as a CI system's artifacts. */
    val others: List<File>,
    val now: Long = System.currentTimeMillis(),
) {
    companion object {
        const val DAYS = 30
        const val MOST_DAYS = 3650

        /** The days asked for, [DAYS] when none were; null when [given] is no such number. */
        fun daysOf(given: String?): Int? = if (given == null) DAYS else given.trim().toIntOrNull()?.takeIf { it in 1..MOST_DAYS }
    }
}

/** The savings report of a task, a Markdown and a JSON file; see [Savings]. */
internal object SavingsRender {

    /** Where the report goes beneath a module's build directory. */
    const val DIR = "reports/yoriwake/savings"

    /** The rows of a list of failures whose cause is not known, in the Markdown; the JSON holds all. */
    private const val TOP = 50

    /** [name] as a file name, told apart from those of [others] that would be the same file. */
    fun fileOf(name: String, others: Collection<String>): String {
        fun plain(of: String) = of.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return if (others.any { it != name && plain(it).equals(plain(name), ignoreCase = true) }) MapLocation.sanitize(name) else plain(name)
    }

    /** Writes both files and answers the line to print. */
    fun write(asked: SavingsRequest, markdown: File, json: File): String {
        val since = asked.now - Duration.ofDays(asked.days.toLong()).toMillis()
        val read = RunHistory.read(RunHistory.dirFor(asked.mapDir), asked.others, RunHistory.ownerOf(asked.mapDir, asked.rootDir), since)
        val missing = asked.others.filterNot(File::isDirectory)
        val time = if (read.runs.none { it.leftOut.isNotEmpty() }) null else runCatching { LeftOutTime.read(asked.mapDir) }.getOrNull()
        val savings = Savings.of(read.runs, read.own, time)
        markdown.parentFile.mkdirs()
        writeAtomically(markdown, markdown(asked, savings, read, missing))
        writeAtomically(json, json(asked, savings, read, missing))
        val of = if (read.runs.isEmpty()) "no runs of the last ${asked.days} days to report on; " else ""
        return "${asked.task}: ${of}savings report written to $markdown"
    }

    /**
     * What a selecting run of [task] says of the [tests] tests it left out, which take [time]; null where the map has no
     * duration for any. Test time alone, never worded as what a build gained. [command] writes the report over many runs.
     */
    fun line(task: String, tests: Int, time: LeftOutTime.Sum, buildFilter: Boolean, command: String): String? {
        if (time.timed == 0) return null
        val untimed = if (time.untimed == 0) "" else " (${time.untimed} of them ${if (time.untimed == 1) "has" else "have"} no duration in the map)"
        val filtered = if (buildFilter) " The build's own filter may have dropped some of them anyway." else ""
        return "[yoriwake] $task: the ${if (tests == 1) "test" else "$tests tests"} left out would take ${if (time.nanos < 1_000_000) "" else "about "}${duration(time.nanos)} of test time$untimed: " +
            "an estimate from the map's durations, added up, and not how much sooner the build ended.$filtered " +
            "yoriwake's own work is not taken off. The last ${SavingsRequest.DAYS} days: $command"
    }

    fun markdown(asked: SavingsRequest, savings: Savings, read: RunHistory.Read, missing: List<File>): String = buildString {
        append("# What selection left out of ${code(asked.task)}\n\n")
        missing.forEach { append("${code(it.path)} is no directory, so no runs were read from it.\n\n") }
        if (read.unreadable > 0) append("${count(read.unreadable, "file")} could not be read as a run and ${if (read.unreadable == 1) "is" else "are"} not counted.\n\n")
        if (savings.runs.isEmpty()) {
            append("No run of this task is kept from the last ${asked.days} days. yoriwake keeps one each time the task runs its tests.\n")
            return@buildString
        }
        val elsewhere = savings.runs.size - read.own.size
        append("${count(savings.runs.size, "run")} from ${day(savings.runs.first().at)} to ${day(savings.runs.last().at)}")
        if (elsewhere > 0) append(", $elsewhere of them from other checkouts")
        append(", of the last ${asked.days} days asked for. Runs from before the first are not kept here, or there were none.\n\n")

        append("## Failures in tests selection had left out\n\n")
        foundIn(savings)
        unexplainedIn(savings, elsewhere)
        append("## Runs\n\n| Runs | How many |\n|---|---|\n")
        kinds(savings).forEach { (what, runs) -> append("| $what | $runs |\n") }
        append('\n')
        if (savings.fullCauses.isNotEmpty()) {
            append("Why runs asked to select ran every test: ")
            append(savings.fullCauses.entries.sortedByDescending { it.value }.joinToString(", ") { "${code(it.key)} ${it.value}" }).append(".\n\n")
        }
        if (savings.failedSelecting.isNotEmpty()) {
            val tests = savings.failedSelecting.flatMapTo(HashSet()) { it.failed }.size
            append("${count(savings.failedSelecting.size, "selecting run")} failed, over ${count(tests, "different test or set-up", "different tests or set-ups")}.\n\n")
        }
        append("## Tests left out\n\n")
        if (savings.narrowed.isEmpty()) {
            append("No selecting run is known to have left out a test.\n\n")
        } else {
            append("${count(savings.narrowed.size, "selecting run")} left out ${savings.leftOut} tests and ran ${savings.ranBeside}, a test counted once per run.\n\n")
            timeOf(savings)
        }
        append("## What these figures do not show\n\n")
        limits(savings).forEach { append("- $it\n") }
    }

    private fun StringBuilder.foundIn(savings: Savings) {
        val checked = "Of ${count(savings.narrowed.size, "selecting run")} that left tests out, ${savings.checked} had some of them run at the same state, by a run none of whose failures can be missing" +
            (if (savings.checked == 0) "." else ": ${savings.checkedRanAgain} of ${savings.checkedLeftOut}.") +
            " Of the others nothing is known."
        if (savings.found.isEmpty()) {
            if (savings.narrowed.isEmpty()) append("No selecting run is known to have left out a test, so none could be found.\n\n")
            else if (savings.checked == 0) append("Not known. $checked A complement run of the same commit, or a run of every test there, would tell.\n\n")
            else append("None found. $checked\n\n")
            return
        }
        append("${savings.missed} found")
        if (savings.flaky > 0) append(", and ${savings.flaky} more that failed and passed at the same state, as a flaky test does")
        append(". Each failed at the state at which selection had left it out. A test that is flaky, or that already failed ")
        append("before the change, looks the same.\n\n")
        append("| Test | Left out by | Failed in | Same state by |\n|---|---|---|---|\n")
        for (each in savings.found) {
            append("| ${name(each.id, each.tests)}${if (each.alsoPassed) ", passed there too" else ""} | ${runOf(each.leftOutBy.first())}")
            if (each.leftOutBy.size > 1) append(" and ${each.leftOutBy.size - 1} more")
            append(" | ${runOf(each.foundBy)} | ${
                when (each.match) {
                    Savings.Match.COMPLEMENT -> "completing that run"
                    Savings.Match.SAME_COMMIT -> "commit, system and Java version; class path and configuration were not compared"
                }
            } |\n")
        }
        append("\n$checked\n\n")
    }

    private fun StringBuilder.unexplainedIn(savings: Savings, elsewhere: Int) {
        append("## Failures whose cause is not known\n\n")
        if (savings.unexplained.isEmpty()) append("None.") else {
            append("Each failed in a run at another state than the one that had left it out, so another change, another machine or ")
            append("selection may be the reason.\n\n| Test | Left out by | Failed in | |\n|---|---|---|---|\n")
            for (each in savings.unexplained.take(TOP)) {
                append("| ${name(each.id, each.tests)} | ${runOf(each.leftOutBy)} | ${runOf(each.foundBy)} | ")
                append(
                    when {
                        each.doubt == Savings.Doubt.NOT_COMPARABLE -> "same commit, but another system, Java version, class path or configuration"
                        each.passedIn != null -> "passed in between: ${runOf(each.passedIn)}"
                        else -> ""
                    }
                ).append(" |\n")
            }
            if (savings.unexplained.size > TOP) append("\n${savings.unexplained.size - TOP} more are in the JSON file.")
        }
        if (savings.foundSelecting.isNotEmpty()) {
            append("\n\n${count(savings.foundSelecting.size, "more failure")} of a test left out before first showed in a run that named or selected ")
            append("that test; the JSON file lists ${if (savings.foundSelecting.size == 1) "it" else "them"}.")
        }
        if (elsewhere > 0) append("\n\nRuns of other checkouts are compared only at one commit: their order says nothing of which change came first.")
        append("\n\n")
    }

    private fun kinds(savings: Savings): List<Pair<String, Int>> {
        val byStatus = savings.runs.groupingBy { it.status }.eachCount()
        fun of(kind: RunStatus.Kind) = byStatus[kind.token] ?: 0
        val asked = savings.fullCauses.values.sum()
        return listOf(
            "Selecting, left tests out" to savings.narrowed.size,
            "Selecting, left nothing out" to savings.leftNothing.size,
            "Selecting, which tests were left out is not known" to savings.notKnown.size,
            "Asked to select, ran every test" to asked,
            "Every other run of every test" to of(RunStatus.Kind.FULL_RUN) - asked,
            "Completing a selecting run" to of(RunStatus.Kind.COMPLEMENT),
            "Of tests named or filtered for that run, in no figure here" to of(RunStatus.Kind.FILTERED),
            "In a mode that leaves out tests the safe rule runs, in no figure here" to of(RunStatus.Kind.BYPASS),
        ).filter { it.second > 0 }
    }

    private fun StringBuilder.timeOf(savings: Savings) {
        val time = savings.time
        if (time == null) {
            append("How long they take is not known: there is no map here that holds a duration.\n\n")
            return
        }
        val rest = time.notRun + time.notComparable
        append("An estimate: those tests take about **${duration(rest.nanos)}** of test time, added up over ")
        append("${count(savings.narrowed.size, "run")} as if each had run every test. It is the sum of the durations the map holds for them now.\n\n")
        if (time.notComparable.nanos > 0) {
            append("- ${duration(time.notComparable.nanos)} of it may have been spent all the same: it is of runs on a tree with changes, or not known to be clean, and of tests that a run at the same commit ran on another system, Java version or configuration.\n")
        }
        if (time.ranAgain.nanos > 0) append("- Not in it: ${duration(time.ranAgain.nanos)} of tests that another run ran at the same state.\n")
        val untimed = (rest + time.ranAgain).untimed
        if (untimed > 0) append("- Not in it: $untimed times a test the map holds no duration for.\n")
        val filtered = savings.narrowed.count { it.buildFilter }
        if (filtered > 0) append("- ${count(filtered, "of the runs", "of the runs")} had a filter of the build's own, which may have dropped some of these tests anyway.\n")
        append('\n')
    }

    private fun limits(savings: Savings): List<String> = listOfNotNull(
        "**Not how much sooner a build ended.** A test's duration is taken while its coverage is recorded, tests that run at once are added up, " +
            "and starting a test JVM, setting up a class and compiling are not in it. The build may have gained more or less.",
        "What yoriwake's own work took is not subtracted.",
        "Runs yoriwake had no part in are not here, nor runs of a task that was up to date or came from the build cache.",
        savings.notKnown.size.takeIf { it > 0 }?.let { "What ${count(it, "selecting run")} left out is not known, so no figure holds it." },
        "A failure nobody ran the test for cannot show here.",
    )

    fun json(asked: SavingsRequest, savings: Savings, read: RunHistory.Read, missing: List<File>): String = buildString {
        fun field(name: String, value: String, last: Boolean = false) = append("  \"$name\": $value${if (last) "\n" else ",\n"}")
        fun obj(vararg fields: Pair<String, Any?>) = fields.joinToString(", ", "{ ", " }") { (name, value) -> "\"$name\": $value" }
        fun <T> rows(items: List<T>, row: (T) -> String) = if (items.isEmpty()) "[]" else items.joinToString(",\n", "[\n", "\n  ]") { "    " + row(it) }
        fun run(run: Run?) = if (run == null) "null" else obj(
            "at" to Json.string(Instant.ofEpochMilli(run.at).toString()), "status" to Json.string(run.status), "commit" to Json.string(run.commit),
            "clean" to run.clean, "platform" to Json.string(run.platform), "thisCheckout" to (run in read.own),
        )
        fun sum(sum: LeftOutTime.Sum) = obj("nanos" to sum.nanos, "tests" to sum.timed, "withoutDuration" to sum.untimed)
        fun unexplained(each: Savings.Unexplained) = obj(
            "id" to Json.string(each.id), "leftOutTests" to each.tests, "doubt" to Json.string(each.doubt.token),
            "leftOutBy" to run(each.leftOutBy), "failedIn" to run(each.foundBy), "passedIn" to run(each.passedIn),
        )
        append("{\n")
        field("version", "1")
        field("task", Json.string(asked.task))
        field("status", Json.string(if (savings.runs.isEmpty()) "no-runs" else "ok"))
        field("days", "${asked.days}")
        field("firstRun", Json.string(savings.runs.firstOrNull()?.let { Instant.ofEpochMilli(it.at).toString() }))
        field("lastRun", Json.string(savings.runs.lastOrNull()?.let { Instant.ofEpochMilli(it.at).toString() }))
        field("runs", "${savings.runs.size}")
        field("runsOfOtherCheckouts", "${savings.runs.size - read.own.size}")
        field("unreadable", "${read.unreadable}")
        field("noDirectory", Json.strings(missing.map { it.path }))
        field("foundAtSameState", rows(savings.found) { each ->
            obj(
                "id" to Json.string(each.id), "leftOutTests" to each.tests, "sameStateBy" to Json.string(each.match.token), "alsoPassed" to each.alsoPassed,
                "leftOutByRuns" to each.leftOutBy.size, "leftOutBy" to run(each.leftOutBy.first()), "failedIn" to run(each.foundBy),
            )
        })
        field("checked", obj("runs" to savings.checked, "leftOut" to savings.checkedLeftOut, "ranAgain" to savings.checkedRanAgain))
        field("causeNotKnown", rows(savings.unexplained, ::unexplained))
        field("firstSeenBySelection", rows(savings.foundSelecting, ::unexplained))
        field("byKind", RunStatus.Kind.entries.filter { it != RunStatus.Kind.NOT_SELECTABLE }.joinToString(", ", "{ ", " }") { kind ->
            "${Json.string(kind.token)}: ${savings.runs.count { it.status == kind.token }}"
        })
        field("selecting", obj("leftTestsOut" to savings.narrowed.size, "leftNothingOut" to savings.leftNothing.size,
            "notKnown" to savings.notKnown.size, "failed" to savings.failedSelecting.size))
        field("ranEveryTestBecause", savings.fullCauses.entries.joinToString(", ", "{ ", " }") { "${Json.string(it.key)}: ${it.value}" })
        field("testsLeftOut", "${savings.leftOut}")
        field("testsRunBeside", "${savings.ranBeside}")
        field("estimatedTestTime", savings.time?.let {
            obj("notRun" to sum(it.notRun), "notComparable" to sum(it.notComparable), "ranAgainAtSameState" to sum(it.ranAgain))
        } ?: "null", last = true)
        append("}\n")
    }

    private fun count(of: Int, one: String, many: String = "${one}s") = "$of ${if (of == 1) one else many}"

    private fun day(at: Long) = Instant.ofEpochMilli(at).atOffset(ZoneOffset.UTC).toLocalDate().toString()

    private fun runOf(run: Run) = "${day(run.at)}, ${run.commit?.take(10)?.let(::code) ?: "commit not known"}${when (run.clean) { true -> ""; false -> " with changes"; null -> ", tree not known to be clean" }}"

    private fun name(id: String, tests: Int) = code(TestNames.labelOf(id)) + if (tests > 1) " (stands for $tests tests)" else ""

    /** [text] as code within a table's cell; a test's name may hold anything. */
    private fun code(text: String): String {
        val line = text.map { if (it.isISOControl() || it == '\u2028' || it == '\u2029') ' ' else it }.joinToString("").trim()
        val short = (if (line.length <= 200) line else line.take(200) + "…").replace("|", "\\|").ifEmpty { return "(no name)" }
        val fence = "`".repeat((Regex("`+").findAll(short).maxOfOrNull { it.value.length } ?: 0) + 1)
        return if (fence.length == 1) "$fence$short$fence" else "$fence $short $fence"
    }

    /** To two significant figures, in the unit somebody would say it in. */
    fun duration(nanos: Long): String {
        val seconds = BigDecimal(nanos).movePointLeft(9)
        fun of(unit: Long, name: String) = "${seconds.divide(BigDecimal(unit), MathContext(2)).stripTrailingZeros().toPlainString()} $name"
        return when {
            nanos == 0L -> "0 s"
            nanos < 1_000_000 -> "under 1 ms"
            nanos < 1_000_000_000 -> "${BigDecimal(nanos).movePointLeft(6).round(MathContext(2)).stripTrailingZeros().toPlainString()} ms"
            nanos < 120_000_000_000 -> of(1, "s")
            nanos < 7_200_000_000_000 -> of(60, "min")
            else -> of(3600, "h")
        }
    }
}
