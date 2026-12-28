package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.LineTable
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCoverage.Claim
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCoverage.Gate
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCoverage.ModuleReport
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCoverage.Report
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCoverage.State
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCoverage.Status
import java.io.File

/** What the changed-coverage report writes and prints: JSON for a tool, markdown for a pull request, lines for the console. */
internal object ChangedCoverageRender {

    const val JSON_FILE = "changed-coverage.json"
    const val MARKDOWN_FILE = "changed-coverage.md"

    private const val SHORT = 12
    private const val LISTED_LINES = 20
    private const val FIRST_TESTS = 3

    /** Judges [build] and writes the report to [dir]. Null, told to [warn], when that failed: no reason to fail a build whose tests passed. */
    fun run(dir: File, pluginVersion: String?, say: (String) -> Unit, warn: (String) -> Unit, build: () -> ChangedCoverage.Build): Report? = runCatching {
        clear(dir)
        ChangedCoverage.of(build()).also { write(dir, it, pluginVersion) }
    }.onSuccess { report -> console(report, dir).forEach { say("[yoriwake] $it") } }
        .onFailure { warn("[yoriwake] the changed coverage report could not be written: $it") }.getOrNull()

    fun write(dir: File, report: Report, pluginVersion: String?) {
        dir.mkdirs()
        writeAtomically(File(dir, MARKDOWN_FILE), markdown(report))
        writeAtomically(File(dir, JSON_FILE), json(report, pluginVersion))
    }

    /** Removes an earlier report, so that none stands for a run that failed to write its own. */
    fun clear(dir: File) = listOf(JSON_FILE, MARKDOWN_FILE).forEach { File(dir, it).delete() }

    fun json(report: Report, pluginVersion: String?): String = buildString {
        append("{\n")
        append("  \"schemaVersion\": 1,\n")
        append("  \"pluginVersion\": ${Json.string(pluginVersion)},\n")
        append("  \"status\": ${Json.string(report.status.token)},\n")
        append("  \"reason\": ${Json.string(report.reason)},\n")
        append("  \"commit\": ${Json.string(report.head)},\n")
        append("  \"base\": ${Json.string(report.base)},\n")
        append("  \"testTasks\": ")
        append(list("  ", report.tasks.map { task ->
            "{\"task\": ${Json.string(task.task)}, \"recordedAt\": ${Json.string(task.commit)}, \"atHead\": ${task.atHead}, " +
                "\"problem\": ${Json.string((task.problem ?: task.withheld)?.token)}}"
        }))
        append(",\n  \"addedTests\": ${Json.strings(report.addedTests)},\n  \"modules\": ")
        append(list("  ", report.modules.map { module(it, report.status) }))
        append("\n}\n")
    }

    private fun module(module: ModuleReport, status: Status): String = buildString {
        append("{\"module\": ${Json.string(module.name)},\n")
        append("     \"lines\": {${State.values().joinToString(", ") { state -> "${Json.string(state.token)}: ${module.count { it.state == state }}" }}},\n")
        append("     \"gate\": ${gate(module, status)},\n")
        append("     \"files\": ")
        append(list("     ", module.files.map { file ->
            val claims = file.claims.entries.map { (claim, lines) ->
                "{\"state\": ${Json.string(claim.state.token)}, \"reason\": ${Json.string(claim.reason?.token)}, \"atHead\": ${claim.atHead}, " +
                    "\"lines\": ${Json.string(LineTable.ranges(lines))}, \"methods\": ${Json.strings(file.methods.getValue(claim))}}"
            }
            val classes = file.reaching.map { reached ->
                "{\"class\": ${Json.string(reached.className)}, \"reachingTests\": ${list("          ", reached.tasks.map(::tests))}}"
            }
            "{\"path\": ${Json.string(file.path)}, \"compiled\": ${!file.unread},\n       \"claims\": ${list("       ", claims)},\n" +
                "       \"classes\": ${list("       ", classes)}}"
        }))
        append("}")
    }

    private fun tests(of: ChangedCoverage.TaskTests): String =
        "{\"task\": ${Json.string(of.task)}, \"mapCommit\": ${Json.string(of.commit)}, \"count\": ${of.count}, \"tests\": " +
            of.ids.joinToString(", ", "[", "]") { id -> "{\"id\": ${Json.string(id)}, \"changed\": ${Json.string(of.changed[id])}}" } + "}"

    private fun gate(module: ModuleReport, status: Status): String {
        val verdict = module.gate(status) ?: return "null"
        return "{\"verdict\": ${Json.string(verdict.token)}, \"threshold\": ${module.threshold}, \"counted\": ${module.counted}, \"notCounted\": ${notCounted(module)}}"
    }

    /** The lines the gate says nothing of: what no recorded test ran before the change, and what cannot be told. */
    private fun notCounted(module: ModuleReport) = module.count { it.state == State.UNJUDGED || it.state.negative && !it.atHead }

    private fun list(indent: String, items: List<String>): String =
        if (items.isEmpty()) "[]" else items.joinToString(",\n", "[\n", "\n$indent]") { "$indent  $it" }

    fun markdown(report: Report): String = buildString {
        append("## Changed code and the recorded tests\n")
        if (report.status != Status.JUDGED) {
            append("\nNot judged at ${short(report.head)}: ${text(report.reason.orEmpty())}.\n")
            return@buildString
        }
        val shown = report.modules.filter { it.files.isNotEmpty() }
        if (shown.isEmpty()) append("\nNo production code changed since ${short(report.base)}.\n")
        else {
            append("\nCompared with ${short(report.base)}, by the tests of ")
            append(report.tasks.joinToString(", ") { task ->
                code(task.task) + when {
                    task.commit == null || task.problem != null -> " (${text(task.problem!!.text)})"
                    task.atHead -> " (recorded at this commit)"
                    else -> " (recorded at ${short(task.commit)}, before this change)"
                }
            })
            append(".\n")
        }
        shown.forEach { append(module(it, report)) }
        if (shown.isNotEmpty() && report.addedTests.isNotEmpty() && report.tasks.any { !it.atHead }) {
            val count = report.addedTests.size
            append("\n$count test ${if (count == 1) "file this change adds is" else "files this change adds are"} not in a map recorded before it, so the lists above leave ")
            append("${if (count == 1) "it" else "them"} out: ")
            append(report.addedTests.take(report.cap).joinToString(", ") { code(it) } + if (count > report.cap) ", and ${count - report.cap} more" else "")
            append(".\n")
        }
    }

    private fun module(module: ModuleReport, report: Report): String = buildString {
        append("\n### ${code(module.name)}\n\n")
        module.gate(report.status)?.let { append("${verdict(module, it)}\n\n") }
        append("| Changed lines with code | |\n|---|---:|\n")
        append("| a recorded test executes | ${module.count { it.state == State.EXECUTED }} |\n")
        append("| no recorded test executes | ${module.count { it.state.negative }} |\n")
        append("| cannot be told | ${module.count { it.state == State.UNJUDGED }} |\n")
        for (atHead in listOf(true, false)) {
            val claims = module.files.flatMap { file -> file.claims.filterKeys { it.state.negative && it.atHead == atHead }.entries.map { Triple(file, it.key, it.value) } }
            if (claims.isEmpty()) continue
            append("\n**No recorded test executes** (${if (atHead) "recorded at this commit" else "recorded before this change"}):\n\n")
            for ((file, claim, lines) in claims) {
                append("- ${code(file.path)} ${LineTable.ranges(lines)}: ")
                append(
                    when (claim.state) {
                        State.CLASS_NOT_EXECUTED -> "no recorded test executes the class"
                        State.METHOD_NOT_ENTERED -> "no recorded test executes ${methods(file, claim)}"
                        else -> "in ${methods(file, claim)}"
                    },
                )
                append("\n")
            }
        }
        val reasons = module.files.flatMap { file -> file.claims.entries.filter { it.key.state == State.UNJUDGED } }
            .groupBy({ it.key.reason!! }, { it.value.size }).toSortedMap()
        if (reasons.isNotEmpty()) {
            append("\n**Cannot be told:**\n\n")
            reasons.forEach { (reason, counts) -> append("- ${counts.sum()}: ${text(reason.text)}\n") }
        }
        val unread = module.files.filter { it.unread }
        if (unread.isNotEmpty()) append("\nNo compiled class with line numbers was found for ${unread.joinToString(", ") { code(it.path) }}, so ${if (unread.size == 1) "it is" else "they are"} not judged.\n")
        append(reaching(module))
    }

    private fun methods(file: ChangedCoverage.FileReport, claim: Claim) = file.methods.getValue(claim).joinToString(", ") { code(it) }

    /** Which recorded tests execute each class. The commit is in the heading: they ran the class as it was there. */
    private fun reaching(module: ModuleReport): String = buildString {
        val rows = module.files.flatMap { file -> file.reaching.flatMap { reached -> reached.tasks.map { reached.className to it } } }
        for ((commit, of) in rows.groupBy { it.second.commit }.toSortedMap()) {
            append("\n**Recorded tests that executed each changed class at ${short(commit)}:**\n\n| Class | Test task | Tests | |\n|---|---|---:|---|\n")
            for ((name, tests) in of) {
                append("| ${cell(name)} | ${cell(tests.task)} | ${tests.count} | ")
                append(tests.ids.take(FIRST_TESTS).joinToString(", ") { test(it, tests, ::cell) } + if (tests.count > FIRST_TESTS) ", ..." else "")
                append(" |\n")
            }
            for ((name, tests) in of.filter { it.second.count > FIRST_TESTS }) {
                val some = if (tests.count > tests.ids.size) "the first ${tests.ids.size} of " else ""
                append("\n<details><summary>${html(name)}, ${html(tests.task)}: $some${tests.count} tests</summary>\n\n")
                tests.ids.forEach { append("- ${test(it, tests, ::code)}\n") }
                append("\n</details>\n")
            }
        }
    }

    private fun test(id: String, of: ChangedCoverage.TaskTests, show: (String) -> String): String =
        show(nameOf(id)) + of.changed[id]?.let { " ($it in this change)" }.orEmpty()

    private val METHOD = Regex("""\[(?:method|test-template|test-factory|feature|test):([^\]]*)]""")

    /** `dev.demo.AlphaTest.adds()` for a JUnit Platform id that names a class and a method, else the id itself. */
    internal fun nameOf(id: String): String {
        val owner = CoverageDecoder.ownersOf(id).firstOrNull() ?: return id
        val method = METHOD.findAll(id).lastOrNull() ?: return id
        return "$owner.${method.groupValues[1]}${id.substring(method.range.last + 1).trimStart('/').let { if (it.isEmpty()) "" else " $it" }}"
    }

    private fun verdict(module: ModuleReport, gate: Gate): String {
        val counted = "No recorded test executes ${lines(module.counted)} at this commit, ${module.threshold} allowed."
        val rest = notCounted(module).let { if (it == 0) "" else " $it more ${if (it == 1) "is" else "are"} not counted: recorded before this change, or cannot be told." }
        return when (gate) {
            Gate.FAILED -> "**Coverage gate: failed.** $counted$rest"
            Gate.PASSED -> "**Coverage gate: passed.** $counted$rest"
            Gate.NOT_EVALUATED -> "**Coverage gate: not evaluated.** $NOTHING_AT_HEAD.$rest"
        }
    }

    private const val NOTHING_AT_HEAD = "No changed line could be judged at this commit, which takes a run that records every test"

    private fun lines(count: Int) = "$count changed ${if (count == 1) "line" else "lines"}"

    /** What the run prints, without the prefix. */
    fun console(report: Report, dir: File): List<String> = buildList {
        if (report.status != Status.JUDGED) {
            add("changed coverage was not judged: ${report.reason}")
        } else {
            for (module in report.modules.filter { it.files.isNotEmpty() }) {
                add(
                    "${module.name}: of ${lines(module.lines)} with code, recorded tests execute ${module.count { it.state == State.EXECUTED }} and do not execute " +
                        "${module.count { it.state.negative }}; ${module.count { it.state == State.UNJUDGED }} cannot be told",
                )
            }
            if (report.modules.all { it.files.isEmpty() }) add("no production code changed since ${report.base?.take(SHORT)}")
        }
        report.modules.filter { it.gate(report.status) == Gate.NOT_EVALUATED }.forEach { module ->
            add("${module.name}: the coverage gate was not evaluated: " + if (report.status != Status.JUDGED) "${report.reason}" else NOTHING_AT_HEAD.replaceFirstChar(Char::lowercase))
        }
        add("changed coverage report: ${File(dir, MARKDOWN_FILE)}")
    }

    /** What fails the build, or null when no module is over its threshold. */
    fun failure(report: Report): String? {
        val failed = report.modules.filter { it.gate(report.status) == Gate.FAILED }.ifEmpty { return null }
        return failed.joinToString("\n") { module ->
            val lines = module.files.flatMap { file ->
                file.claims.filterKeys { it.state.negative && it.atHead }.flatMap { (claim, lines) -> lines.map { "${file.path}:$it (${claim.state.token})" } }
            }
            "[yoriwake] ${module.name}: no recorded test executes ${lines(module.counted)} at this commit, and maxUncoveredChangedLines allows ${module.threshold}:\n" +
                lines.take(LISTED_LINES).joinToString("\n") { "  $it" } + (if (lines.size > LISTED_LINES) "\n  and ${lines.size - LISTED_LINES} more" else "") +
                notCounted(module).let { if (it == 0) "" else "\n  $it more ${if (it == 1) "is" else "are"} not counted: recorded before this change, or cannot be told." }
        }
    }

    private fun short(commit: String?): String = commit?.let { "`${it.take(SHORT)}`" } ?: "an unknown commit"

    /** Text of our own, or git's, as prose. */
    private fun text(value: String) = value.replace(CONTROL, " ").replace("<", "&lt;").removeSuffix(".")

    private val CONTROL = Regex("""\p{Cntrl}+""")

    /** Anything a change's author named, as one code span: with a fence longer than any run of backticks in it. */
    internal fun code(value: String): String {
        val plain = value.replace(CONTROL, " ")
        val fence = "`".repeat((Regex("`+").findAll(plain).maxOfOrNull { it.value.length } ?: 0) + 1)
        val space = if (plain.startsWith("`") || plain.endsWith("`")) " " else ""
        return "$fence$space$plain$space$fence"
    }

    /** [code] in a table, where a bar ends the cell even in a code span. */
    private fun cell(value: String) = code(value).replace("|", "\\|")

    private fun html(value: String) = value.replace(CONTROL, " ").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("@", "&#64;")
}
