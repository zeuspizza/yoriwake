package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.report.Doctor.Finding
import java.io.File
import java.util.Locale
import kotlin.math.roundToLong

/**
 * `--gap-history`: for each setting the doctor offers to close a gap, how often the gap's case came
 * up in the repository's recent commits ([CommitWindow], read from git alone), what the setting would
 * have cost on them (from the replay's per-commit decisions only, never estimated otherwise), whether
 * CI has a scheduled run that does not select, and the advice those figures give. "Came up" means a
 * commit's changed paths match the case, not that a failure was caught.
 */
internal object DoctorHistory {

    /** Maven's switch for it, where Gradle has `yoriwakeDoctor --gap-history`. */
    const val MAVEN_PROPERTY = "yoriwake.doctor.gapHistory"

    enum class Advice(val token: String) { ENABLE("enable"), OPTIONAL("optional"), CANNOT_TELL("cannot tell") }

    /** One task's decisions at a replayed commit: tests selected by each variant key, and each failure's selection by key. */
    class TaskStep(
        val selected: Map<String, Long>,
        val fullRun: Map<String, Boolean>,
        val failures: List<Map<String, Boolean>>,
        /** The tests the map knew at that commit. */
        val known: Long = 0,
    )

    private const val DEFAULT = QueryReport.Variant.DEFAULT

    /** One judged commit of the replay: its tasks' decisions, and its step's time per known test. */
    class Step(val commit: String, val tasks: Map<String, TaskStep>, val millisPerTest: Double?)

    /** What the replay costs a setting: over every commit it decided the setting at, and on those where the case came up. */
    data class Cost(
        val judged: Int,
        val extra: Long,
        /** The commits the case came up in that the replay decided the setting at, with each one's extra tests. */
        val cameUpExtra: List<Long>,
        val millis: Double?,
    )

    /** One offered setting's history: [cameUp] null when the case is [notPerCommit]. */
    data class History(
        val window: String,
        val size: Int,
        val cameUp: Set<String>?,
        val notPerCommit: String?,
        val cost: Cost?,
        val costNotMeasured: String?,
        val failureCommits: Int,
        val safetyNet: String,
        val advice: Advice,
        val reason: String,
    ) {
        /** The console's lines, which the wizard prints too. */
        fun lines(): List<String> = buildList {
            add(
                cameUp?.let { "came up in ${it.size} of ${this@History.size} commits ($window): the changed files matched the case, which is not a caught failure" }
                    ?: "not checked per commit: $notPerCommit",
            )
            add(costText())
            if (failureCommits > 0) {
                add("a failure the default skipped and the setting would have run came up in $failureCommits ${if (failureCommits == 1) "commit" else "commits"}")
            }
            add("safety net: $safetyNet")
            add("advice: ${advice.token}: $reason")
        }

        private fun costText(): String {
            val c = cost ?: return "cost not measured: $costNotMeasured"
            val came = cameUp
            val time = c.millis?.let { " (about ${duration(it)})" }.orEmpty()
            val whole = "cost: ${c.extra} more ${tests(c.extra)} over the ${c.judged} judged commits$time"
            if (came == null || came.isEmpty()) return whole
            val sum = c.cameUpExtra.sum()
            val judgedOn = if (c.cameUpExtra.size < came.size) "; judged on ${c.cameUpExtra.size} of the ${came.size} commits it came up in" else ""
            val median = if (c.cameUpExtra.isEmpty()) "" else " (median ${median(c.cameUpExtra)})"
            return "$whole, $sum on the commits it came up in$median$judgedOn"
        }

        fun json(): String = buildString {
            append("{\"window\": ").append(Json.string(window))
            append(", \"commits\": ").append(size)
            append(", \"cameUp\": ").append(cameUp?.size?.toString() ?: "null")
            append(", \"notPerCommit\": ").append(Json.string(notPerCommit))
            append(", \"extraTests\": ").append(cost?.extra?.toString() ?: "null")
            append(", \"extraTestsCameUp\": ").append(cost?.let { c -> cameUp?.let { c.cameUpExtra.sum().toString() } } ?: "null")
            append(", \"judgedCommits\": ").append(cost?.judged?.toString() ?: "null")
            append(", \"costNotMeasured\": ").append(Json.string(costNotMeasured))
            append(", \"failuresCaught\": ").append(failureCommits)
            append(", \"safetyNet\": ").append(Json.string(safetyNet))
            append(", \"advice\": ").append(Json.string(advice.token))
            append(", \"lines\": ").append(Json.strings(lines()))
            append("}")
        }
    }

    /** What every history of one doctor run reads: the window, the replay's steps or why none, the safety net. */
    class Inputs(
        val window: CommitWindow.Window,
        val steps: List<Step>?,
        val replayUnread: String?,
        val safetyNet: String,
        val host: Doctor.Host,
    ) {
        companion object {
            /**
             * The inputs from the replay in [replayDir] that [DoctorReplay.window] judged usable
             * ([replay]), the commits [git] lists, and the CI files at [root]; null when git listed
             * none. [Inputs.replayUnread] says why no replay is read.
             */
            fun read(
                git: io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection.Runner,
                replayDir: File,
                replay: Pair<String, Int>?,
                root: File,
                host: Doctor.Host,
            ): Inputs? {
                val window = CommitWindow.read(git, replay?.first, replay?.second) ?: return null
                val steps = if (window.replay) steps(replayDir, replay) else null
                val unread = when {
                    !window.replay -> "no usable replay in $replayDir"
                    steps == null -> "the replay in $replayDir kept no decision per commit"
                    else -> null
                }
                return Inputs(window, steps, unread, safetyNet(Doctor.ciFiles(root, host), selectionOn(root, host)), host)
            }
        }
    }

    /** [closes] each with its history, on [evidence] by gap token, the cost over the replay's [tasks]. */
    fun closes(closes: List<Finding>, evidence: Map<String, DoctorGaps.Evidence>, tasks: Set<String>, inputs: Inputs): List<Finding> =
        closes.map { f ->
            f.copy(history = of(f, f.gap?.let { evidence[it]?.roots }, inputs.window, inputs.steps, inputs.replayUnread, tasks, inputs.safetyNet, inputs.host))
        }

    /**
     * The history of [entry] offered on the evidence [roots] (null for a gap with no per-commit
     * condition), over [window], with the cost [steps] give it for [tasks] (the replay's names of the
     * tasks that offered it). [replayUnread] says why no replay is read, when none is.
     */
    fun of(
        entry: Finding,
        roots: List<String>?,
        window: CommitWindow.Window,
        steps: List<Step>?,
        replayUnread: String?,
        tasks: Set<String>,
        safetyNet: String,
        host: Doctor.Host,
    ): History {
        val gap = entry.gap.orEmpty()
        val condition = DoctorGaps.CONDITIONS[gap]
        val matched = if (condition == null || roots == null) null else window.commits.filter { commit ->
            condition.matched(DoctorGaps.Evidence("", roots = roots), commit.paths).isNotEmpty()
        }.mapTo(LinkedHashSet()) { it.sha }
        // Where only a part of the evidence names its place, none found there says nothing of the rest.
        val cameUp = matched?.takeUnless { it.isEmpty() && DoctorGaps.UNTOLD_ROOT in roots.orEmpty() }
        val notPerCommit = when {
            cameUp != null -> null
            matched != null -> "a commit's paths do not show what the build's own actions read as they run"
            else -> DoctorGaps.NOT_PER_COMMIT[gap] ?: "the gap has no per-commit condition"
        }
        val name = entry.setting.orEmpty()
        val closing = SettingsCatalog.ENTRIES.firstOrNull { it.name == name }?.replay == SettingsCatalog.Replay.CLOSING
        val command = if (host == Doctor.Host.MAVEN) DoctorReplay.MAVEN_COMMAND else DoctorReplay.COMMAND
        val key = "walk/$name"
        val decided = steps?.filter { step -> tasks.any { task -> step.tasks[task]?.selected?.containsKey(key) == true } }
        val (cost, unmeasured) = when {
            !closing -> null to "no replay decides $name, whose cost shows only in a run"
            steps == null -> null to "${replayUnread ?: "no usable replay"}; run $command"
            decided.isNullOrEmpty() -> null to "the replay did not decide $name for these tasks; run $command again"
            else -> cost(decided, tasks, name, cameUp) to null
        }
        val failures = decided.orEmpty().count { step ->
            tasks.any { task ->
                step.tasks[task]?.failures.orEmpty().any { it["walk/$DEFAULT"] == false && it[key] == true }
            }
        }
        val (advice, reason) = advice(cameUp, notPerCommit, window, host)
        return History(window.label, window.size, cameUp, notPerCommit, cost, unmeasured, failures, safetyNet, advice, reason)
    }

    private fun cost(steps: List<Step>, tasks: Set<String>, name: String, cameUp: Set<String>?): Cost {
        val key = "walk/$name"
        val default = "walk/$DEFAULT"
        var extra = 0L
        var millis: Double? = 0.0
        val onCameUp = mutableListOf<Long>()
        steps.forEach { step ->
            val more = tasks.sumOf { task ->
                val t = step.tasks[task] ?: return@sumOf 0L
                val closed = t.selected[key] ?: return@sumOf 0L
                // A full run under the default runs every test anyway: nothing more to pay.
                if (t.fullRun[default] == true) 0L else (closed - (t.selected[default] ?: closed)).coerceAtLeast(0)
            }
            extra += more
            millis = step.millisPerTest?.let { per -> millis?.plus(per * more) }
            if (cameUp != null && step.commit in cameUp) onCameUp += more
        }
        return Cost(steps.size, extra, onCameUp, millis)
    }

    /** The advice and its reason, from the occurrence alone; the safety net is stated beside it. */
    private fun advice(cameUp: Set<String>?, notPerCommit: String?, window: CommitWindow.Window, host: Doctor.Host): Pair<Advice, String> = when {
        cameUp == null -> Advice.CANNOT_TELL to "not checked per commit ($notPerCommit)"
        cameUp.isNotEmpty() -> Advice.ENABLE to "the case came up in ${cameUp.size} of ${window.size} commits"
        window.replay && window.size < CommitWindow.FALLBACK && (window.history ?: Int.MAX_VALUE) > window.size ->
            Advice.CANNOT_TELL to "0 of ${window.size} commits, too few to rule it out; replay more commits: " +
                (if (host == Doctor.Host.MAVEN) "${DoctorReplay.MAVEN_COMMAND} -D${SettingNames.REPLAY}.commits=<N>" else "${DoctorReplay.COMMAND} --commits <N>")
        else -> Advice.OPTIONAL to "the case came up in none of ${window.size} commits"
    }

    /**
     * The safety net CI has: a file that runs the build on a schedule and names no selection; none
     * where [selectionOn] names a file that turns selection on for every build.
     */
    fun safetyNet(ci: List<Doctor.CiFile>?, selectionOn: String?): String {
        if (ci == null) return "the CI files could not be read"
        val scheduled = ci.filter { it.scheduled && it.runsBuild && !it.selects }
        return when {
            scheduled.isEmpty() -> "none found in the CI files (no scheduled run without selection)"
            selectionOn != null ->
                "${scheduled.joinToString(", ") { it.path }} ${if (scheduled.size == 1) "runs" else "run"} on a schedule, " +
                    "but selection is on in $selectionOn: not a safety net"
            else -> "${scheduled.joinToString(", ") { it.path }} ${if (scheduled.size == 1) "runs" else "run"} the build on a " +
                "schedule without selecting, which runs what selection skipped, later than the pull request"
        }
    }

    /** The file at [root] that turns selection on for every build, when one does: Gradle's root properties, Maven's config. */
    fun selectionOn(root: File, host: Doctor.Host): String? {
        val (name, pattern) = when (host) {
            Doctor.Host.GRADLE -> "gradle.properties" to Regex("""(?m)^\s*${Regex.escape(SettingNames.SELECT)}\s*[=:]\s*true\s*$""")
            Doctor.Host.MAVEN -> ".mvn/maven.config" to Regex("""-D${Regex.escape(SettingNames.SELECT)}(=true)?(\s|$)""")
        }
        val file = File(root, name)
        return name.takeIf { file.isFile && runCatching { pattern.containsMatchIn(file.readText()) }.getOrDefault(false) }
    }

    /** The judged steps of the replay's rows (`replay.jsonl`) in [dir]; null when it holds none, or rows of another chain than [replay]. */
    fun steps(dir: File, replay: Pair<String, Int>? = null): List<Step>? = runCatching {
        val file = File(dir, "replay.jsonl")
        if (!file.isFile) return null
        val lines = file.readLines()
        // A replay that started afresh and stopped leaves rows of another chain than replay.json's.
        if (replay != null) {
            val key = (lines.firstOrNull()?.let(Json::parse) as? Map<*, *>)?.get("key") as? Map<*, *> ?: return null
            if (key["chainLast"] != replay.first || (key["commits"] as? Number)?.toInt() != replay.second) return null
        }
        lines.drop(1).filter(String::isNotBlank).mapNotNull { line ->
            val row = Json.parse(line) as? Map<*, *> ?: return@mapNotNull null
            if ((row["step"] as? Number)?.toLong() == 0L || row["state"] != "judged") return@mapNotNull null
            val commit = row["commit"] as? String ?: return@mapNotNull null
            val tasks = (row["tasks"] as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }.mapNotNull { task ->
                val decisions = task["decisions"] as? Map<*, *> ?: return@mapNotNull null
                val path = task["task"] as? String ?: return@mapNotNull null
                val selected = LinkedHashMap<String, Long>()
                val full = LinkedHashMap<String, Boolean>()
                var known = 0L
                decisions.forEach { (k, v) ->
                    val d = v as? Map<*, *> ?: return@forEach
                    (d["selected"] as? Number)?.let { selected[k as String] = it.toLong() }
                    full[k as String] = d["fullRun"] == true
                    if (k == "walk/$DEFAULT") known = (d["known"] as? Number)?.toLong() ?: 0L
                }
                val failures = (task["failures"] as? List<*>).orEmpty().mapNotNull { f ->
                    ((f as? Map<*, *>)?.get("selectedBy") as? Map<*, *>)?.entries?.associate { (k, v) -> k as String to (v == true) }
                }
                path to TaskStep(selected, full, failures, known)
            }.toMap()
            val known = tasks.values.sumOf { it.known }
            val millis = (row["millis"] as? Number)?.toDouble()
            Step(commit, tasks, if (millis != null && known > 0) millis / known else null)
        }.takeIf { it.isNotEmpty() }
    }.getOrNull()

    /**
     * The history line under `strict`: the sum of the came-up counts of the settings it covers among
     * [closes], each gap's commits counted once for that gap.
     */
    fun strictLine(closes: List<Finding>): String? {
        val covered = Doctor.strictCovers(closes).toSet()
        val histories = closes.filter { it.setting in covered }.mapNotNull { it.history }
        if (histories.isEmpty()) return null
        val counted = histories.mapNotNull { it.cameUp?.size }
        val unchecked = histories.count { it.cameUp == null }
        val first = histories.first()
        return "history: the gaps it closes came up ${counted.sum()} times in ${first.size} commits (${first.window}; the sum of " +
            "the gaps' counts, so a commit two gaps share counts twice)" +
            if (unchecked > 0) "; $unchecked of them not checked per commit" else ""
    }

    private fun tests(n: Long) = if (n == 1L) "test" else "tests"

    private fun median(values: List<Long>): Long {
        val sorted = values.sorted()
        val n = sorted.size
        return if (n % 2 == 1) sorted[n / 2] else ((sorted[n / 2 - 1] + sorted[n / 2]) / 2.0).roundToLong()
    }

    private fun duration(millis: Double): String =
        if (millis < 60_000) "${(millis / 1000).roundToLong()} s" else String.format(Locale.ROOT, "%.0f min", millis / 60_000)
}
