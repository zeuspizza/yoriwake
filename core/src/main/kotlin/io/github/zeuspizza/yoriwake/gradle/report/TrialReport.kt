package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.NotRead
import java.io.File
import java.security.MessageDigest

/**
 * The trial's verdict: for each test task, whether this run left evidence that the plugin applied
 * and recorded coverage, read from the files the run wrote rather than from what was configured.
 * A build where nothing was configured must not look like one where everything was.
 */
internal object TrialReport {

    const val PAYLOAD_VERSION = 1
    const val JSON_FILE = "trial.json"
    const val MARKDOWN_FILE = "trial.md"

    /** Beside the map: the tests and failures the task's last trial run counted. */
    const val RUN_FILE = "trial-run"

    /** Beside the map: the test class files the task's doctor found in this trial run. */
    const val CLASSES_FILE = "trial-classes"

    /** Beside the map: each test the task's last trial run reported, `result \t class \t name` per line. */
    const val TESTS_FILE = "trial-tests"

    enum class State(val token: String) {
        RECORDED("recorded"),
        DECLINED("declined"),
        NOT_RECORDED("not-recorded"),
        NO_TESTS("no-tests"),
    }

    /** Why a task is `not-recorded`: the first piece of evidence it lacks, in the order checked. */
    enum class Reason(val token: String) {
        NOT_WIRED("not-wired"),
        NOT_RUN("not-run"),
        NO_MAP("no-map"),
        NO_COVERAGE("no-coverage"),
        STALE_STAMP("stale-stamp"),
        NO_DOCTOR("no-doctor"),
    }

    /** What the run left for one test task. "Fresh" means written after the trial started. */
    data class Evidence(
        val task: String,
        /** Whether the init script applied the plugin to the task's project; on Maven, whether the build listed it. */
        val configured: Boolean,
        /** The decline token the plugin reported when it wired the task, on Maven. */
        val declined: String? = null,
        val taskFactsFresh: Boolean = false,
        /** The Develocity decline token `task-facts` carries, when this run declined. */
        val develocity: String? = null,
        val doctorFresh: Boolean = false,
        /** Test class files the doctor counted in this run; null when it wrote none. */
        val testClasses: Int? = null,
        /** The doctor's decline token, when it found the task declined at configuration. */
        val doctorDecline: String? = null,
        val doctorFindings: List<String> = emptyList(),
        val mapExists: Boolean = false,
        val coverageRecords: Int = 0,
        val captureCommit: String? = null,
        val head: String? = null,
        val tests: Int? = null,
        val failures: Int? = null,
    )

    data class Row(val evidence: Evidence, val state: State, val reason: String?)

    /** [host] words a changed tree: Maven's trial builds HEAD in a worktree, so the checkout changed beside it. */
    data class Verdict(val rows: List<Row>, val changedPaths: List<String>, val host: Doctor.Host = Doctor.Host.GRADLE) {
        fun count(state: State) = rows.count { it.state == state }

        /** Null when the trial passes, otherwise why it fails, the first reason first. */
        val failure: String? get() = when {
            changedPaths.isNotEmpty() && host == Doctor.Host.MAVEN ->
                "the checkout changed during the trial (a test writing by absolute path, or an edit made meanwhile): " +
                    changedPaths.joinToString(", ")
            changedPaths.isNotEmpty() -> "the trial changed the working tree: ${changedPaths.joinToString(", ")}"
            rows.any { it.state == State.NOT_RECORDED } ->
                "${count(State.NOT_RECORDED)} task(s) not recorded: " +
                    rows.filter { it.state == State.NOT_RECORDED }.joinToString(", ") { "${it.evidence.task} ${it.reason}" }
            count(State.RECORDED) == 0 && rows.any { it.state == State.DECLINED } ->
                "no task recorded; declined: " +
                    rows.filter { it.state == State.DECLINED }.joinToString(", ") { "${it.evidence.task} ${it.reason}" }
            count(State.RECORDED) == 0 -> "no task recorded"
            else -> null
        }

        val buildLine: String get() =
            "${count(State.RECORDED)} recorded, ${count(State.DECLINED)} declined, " +
                "${count(State.NOT_RECORDED)} not recorded, ${count(State.NO_TESTS)} no tests"

        val lastLine: String get() = failure?.let { "TRIAL: FAIL ($it)" } ?: "TRIAL: PASS"
    }

    /**
     * Declines first, since a task declined at configuration writes no `task-facts`; then each
     * piece of evidence in turn, the first missing one naming the reason.
     */
    fun classify(e: Evidence): Row {
        if (!e.configured) return Row(e, State.NOT_RECORDED, Reason.NOT_WIRED.token)
        e.declined?.let { return Row(e, State.DECLINED, it) }
        e.develocity?.let { return Row(e, State.DECLINED, it) }
        e.doctorDecline?.let { return Row(e, State.DECLINED, it) }
        // A task with no test classes is skipped and runs no action of its own, though its decode may
        // still write that it has none; one that had classes but did not run (its compile or another
        // dependency failed) is not a pass.
        if (e.doctorFresh && e.testClasses == 0 && (e.tests ?: 0) == 0) return Row(e, State.NO_TESTS, null)
        if (!e.taskFactsFresh) return Row(e, State.NOT_RECORDED, Reason.NOT_RUN.token)
        if (e.tests == 0) return Row(e, State.NO_TESTS, null)
        val missing = when {
            !e.mapExists -> Reason.NO_MAP
            e.coverageRecords == 0 -> Reason.NO_COVERAGE
            e.captureCommit == null || e.captureCommit != e.head -> Reason.STALE_STAMP
            !e.doctorFresh -> Reason.NO_DOCTOR
            else -> null
        }
        return if (missing != null) Row(e, State.NOT_RECORDED, missing.token) else Row(e, State.RECORDED, null)
    }

    /** Records in `coverage.tsv` that name at least one class. */
    fun coverageRecords(mapDir: File): Int {
        val file = File(mapDir, AgentContract.COVERAGE_FILE)
        if (!file.isFile) return 0
        return runCatching {
            file.useLines { lines -> lines.count { line -> line.split('\t').getOrNull(2)?.isNotBlank() == true } }
        }.getOrDefault(0)
    }

    /** The finding tokens of the task's own `doctor.json` section, not the build's. */
    fun doctorFindings(doctorJson: String): List<Pair<String, String>> {
        val findings = doctorJson.substringAfter("\"findings\":", "").substringBefore("\"recommended\":")
        return Regex(""""token": "([^"]*)", "severity": "([^"]*)"""").findAll(findings)
            .map { it.groupValues[1] to it.groupValues[2] }.toList()
    }

    /**
     * The doctor marks a task it configures as `supported`; without it the task is declined, and
     * its first blocking finding is why. A task with no tests is neither: the doctor says only that.
     */
    fun doctorDecline(findings: List<Pair<String, String>>): String? {
        if (findings.isEmpty() || findings.any { it.first == Doctor.Token.SUPPORTED.token }) return null
        return findings.firstOrNull { it.second == Doctor.Severity.BLOCKS.token }?.first
            ?: "declined".takeIf { findings.none { it.first == Doctor.Token.NO_TESTS.token } }
    }

    /**
     * The working tree as git sees it: each `git status --porcelain` line, and a content hash of the
     * path it names, so a file already dirty that changes again is noticed too. Null when git cannot
     * answer. An untracked file of Kotlin's own state is left out: its compiler daemon writes one
     * while any build runs, so it is no change the trial made.
     */
    fun snapshot(git: ChangeDetection.Runner, root: File): Map<String, String>? {
        val lines = git.run(listOf("status", "--porcelain", "--untracked-files=all")) ?: return null
        return lines.filterNot { it.startsWith("?? ") && NotRead.isKotlinState(it.drop(3).trim('"')) }.associate { line ->
            val path = line.drop(3).substringAfter(" -> ").trim('"')
            line to hash(File(root, path))
        }
    }

    /** Paths whose status line or content differs between [before] and [after]. */
    fun changedPaths(before: Map<String, String>, after: Map<String, String>): List<String> =
        (before.keys + after.keys)
            .filter { before[it] != after[it] }
            .map { it.drop(3).substringAfter(" -> ").trim('"') }
            .distinct()
            .sorted()

    private fun hash(file: File): String = runCatching {
        if (!file.isFile) return "absent"
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }.getOrDefault("unreadable")

    /** One line per task, then the build line and the verdict; no share, no time, no saving. */
    fun lines(verdict: Verdict): List<String> = buildList {
        verdict.rows.forEach { row ->
            val e = row.evidence
            val tests = e.tests?.let { t -> " ($t tests" + (e.failures?.takeIf { it > 0 }?.let { ", $it failed" } ?: "") + ")" } ?: ""
            add("${e.task}: ${row.state.token}${row.reason?.let { " $it" } ?: ""}$tests")
        }
        if (verdict.rows.any { (it.evidence.failures ?: 0) > 0 }) {
            add("Failing tests are the build's own; a task that recorded them is still recorded.")
        }
        add(verdict.buildLine)
        add(verdict.lastLine)
    }

    fun json(verdict: Verdict): String = buildString {
        append("{\n")
        append("  \"version\": ").append(PAYLOAD_VERSION).append(",\n")
        append("  \"host\": ").append(Json.string(verdict.host.name.lowercase())).append(",\n")
        append("  \"pass\": ").append(verdict.failure == null).append(",\n")
        append("  \"failure\": ").append(Json.string(verdict.failure)).append(",\n")
        append("  \"changedPaths\": ").append(Json.strings(verdict.changedPaths)).append(",\n")
        append("  \"tasks\": [")
        verdict.rows.forEachIndexed { i, row ->
            val e = row.evidence
            append(if (i == 0) "\n" else ",\n")
            append("    {\"task\": ").append(Json.string(e.task))
            append(", \"state\": ").append(Json.string(row.state.token))
            append(", \"reason\": ").append(Json.string(row.reason))
            append(", \"tests\": ").append(e.tests?.toString() ?: "null")
            append(", \"testsFailed\": ").append(e.failures?.toString() ?: "null")
            append(", \"coverageRecords\": ").append(e.coverageRecords)
            append(", \"captureCommit\": ").append(Json.string(e.captureCommit))
            append(", \"doctorFindings\": ").append(Json.strings(e.doctorFindings))
            append("}")
        }
        append(if (verdict.rows.isEmpty()) "]\n" else "\n  ]\n")
        append("}\n")
    }

    fun markdown(verdict: Verdict): String = buildString {
        append("# yoriwake trial\n\n")
        append("| Task | State | Reason | Tests | Failed |\n|---|---|---|---|---|\n")
        verdict.rows.forEach { row ->
            val e = row.evidence
            append("| `${e.task}` | ${row.state.token} | ${row.reason ?: ""} | ${e.tests ?: ""} | ${e.failures ?: ""} |\n")
        }
        append("\n").append(verdict.buildLine).append("\n\n").append(verdict.lastLine).append("\n")
    }

    fun write(dir: File, verdict: Verdict) {
        dir.mkdirs()
        writeAtomically(File(dir, JSON_FILE), json(verdict))
        writeAtomically(File(dir, MARKDOWN_FILE), markdown(verdict))
    }
}
