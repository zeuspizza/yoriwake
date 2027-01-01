package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.SelectionSummary
import io.github.zeuspizza.yoriwake.agent.select.Verdict
import io.github.zeuspizza.yoriwake.gradle.report.SharedJvmAdvice
import java.io.File

/**
 * One task's decision record out of every test JVM's: each writes its own part and replaces
 * [AgentContract.DECISIONS_FILE], so with several test JVMs that file holds whichever wrote last.
 */
internal object DecisionParts {

    /** What the task's test JVMs decided together. */
    class Merged(
        val jvms: Int,
        /** Why the record does not hold the whole task; null when nothing says it does not. */
        val partial: String?,
        /** Whether part of it is missing: of [partial], all but tests that two test JVMs decided. */
        val incomplete: Boolean,
        private val tally: Map<String, Int>,
        private val pins: Pins?,
        private val unmatchedPins: List<String>,
        private val plain: Plain?,
        private val uncovered: String?,
        private val order: String?,
        /**
         * What the task ran and why, for [SharedJvmAdvice], or on an observing run what a selecting one would
         * have run; null when the record does not hold the whole task.
         */
        val sharedJvm: SharedJvmAdvice.Counts?,
        internal val text: String,
    ) {
        /** The task's one summary line, or null when no test was counted. */
        fun line(taskPath: String): String? = SelectionSummary.tally(taskPath, jvms, tally)
            ?.let { if (partial == null) it else "$it. Partial: $partial." }

        /** How many tests an always-run entry kept, or null when none did. */
        fun pinnedLine(taskPath: String): String? =
            pins?.let { SelectionSummary.pinned(taskPath, it.pinned, it.patterns, it.unreadable, it.firstUnreadable) }

        /** What a run that narrowed plain JUnit 4 left out, or null on any other. */
        fun plainLine(taskPath: String): String? =
            plain?.let { SelectionSummary.plain(taskPath, it.leftOut, it.whole, it.first) }

        /** Which changed classes ran every test for want of coverage, and why each was not left out; null when none did. */
        fun uncoveredLine(taskPath: String): String? = uncovered?.let { SelectionSummary.uncovered(taskPath, it) }

        /** Whether the tests ran in fail-fast order, and why not; null when the run was not asked to. */
        fun orderLine(taskPath: String): String? = order?.let { SelectionSummary.order(taskPath, it) }

        /**
         * The always-run entries no test JVM matched, or null when each matched somewhere, or may have:
         * in a test JVM whose record is missing.
         */
        fun unmatchedPinsLine(taskPath: String): String? =
            unmatchedPins.takeIf { it.isNotEmpty() && partial == null }?.let { SelectionSummary.unmatchedPins(taskPath, it) }
    }

    internal class Pins(val pinned: Int, val patterns: Int, val unreadable: Int, val firstUnreadable: String)

    internal class Plain(val leftOut: Int, val whole: Map<String, Int>, val first: Map<String, String>)

    private class Part(val jvm: String, val notes: List<List<String>>, val rows: List<String>, val marked: List<String>) {
        fun note(key: String): List<String>? = notes.firstOrNull { it[0] == key }?.drop(1)
    }

    /** What starts each kind of line written after the rows, in the order the agent writes them. */
    private val MARKED = listOf(
        AgentContract.RULES_LINE_PREFIX, AgentContract.REACHED_BY_LINE_PREFIX,
        AgentContract.OBSERVATION_LINE_PREFIX, AgentContract.RAN_LINE_PREFIX, AgentContract.LEFT_OUT_NAME_LINE_PREFIX,
    )

    /** Notes that repeat within one record, so every distinct one is kept. */
    private val REPEATED = setOf(AgentContract.DEPENDS_ON_TAG_NOTE, AgentContract.NATIVE_TEST_IDS_NOTE)

    /** Repeated notes ending in whether something matched, which holds once one test JVM says so. */
    private val MATCHED = setOf(AgentContract.DEPENDS_ON_TESTS_NOTE, AgentContract.ALWAYS_RUN_NOTE)

    /** Notes saying how the run went, or would have gone. */
    private val OUTCOMES = setOf(AgentContract.OUTCOME_NOTE, AgentContract.OBSERVED_OUTCOME_NOTE)

    /** Counted by each writer, as `<token>=<count>` pairs. */
    private val COUNTED = setOf(AgentContract.TALLY_NOTE, AgentContract.CLASS_RUNS_WHOLE_NOTE)

    /**
     * Writes the parts in [mapDir] as one [AgentContract.DECISIONS_FILE] and returns what they say
     * together; null when no test JVM wrote one, and when none can be read whole, which [warn] says
     * and which leaves the file as the last test JVM wrote it. [token] is the run's, when known: a
     * part naming another is left out.
     */
    fun merge(mapDir: File, token: String?, warn: (String) -> Unit): Merged? {
        val merged = read(mapDir, token, warn) ?: return null
        runCatching { writeAtomically(File(mapDir, AgentContract.DECISIONS_FILE), merged.text) }.onFailure {
            warn("could not write ${AgentContract.DECISIONS_FILE} for the whole task ($it), so it may hold one test JVM's tests")
        }
        return merged
    }

    /**
     * Whether a test JVM's part in [mapDir] notes that yoriwake left out a test the build's own filters
     * let through. A part that cannot be read says no; an earlier run's are deleted before the tests start.
     */
    fun leftOutOfTheBuild(mapDir: File): Boolean = partsIn(mapDir).any { file ->
        runCatching { parse(file, HashMap()).note(AgentContract.LEFT_OUT_OF_THE_BUILD_NOTE) }.getOrNull() == listOf("1")
    }

    /** The test JVMs that left a part in [mapDir]. */
    fun jvmsIn(mapDir: File): Set<String> = partsIn(mapDir).mapTo(HashSet(), ::jvmOf)

    /** From `<jvm>-<writer>` in a part's name. */
    private fun jvmOf(part: File) = part.name.removePrefix("${AgentContract.DECISIONS_FILE}.").substringBeforeLast('-')

    private fun partsIn(mapDir: File): List<File> = mapDir.listFiles { file ->
        file.name.startsWith("${AgentContract.DECISIONS_FILE}.") && file.name.endsWith(AgentContract.DECISIONS_PART_SUFFIX)
    }.orEmpty().toList()

    /** As [merge], writing nothing. */
    fun read(mapDir: File, token: String?, warn: (String) -> Unit): Merged? {
        // As the test JVMs ended: a retry's round follows the one it repeats.
        val files = partsIn(mapDir).map { it to it.lastModified() }.sortedWith(compareBy({ it.second }, { it.first.name })).map { it.first }
        if (files.isEmpty()) return null
        val problems = mutableListOf<String>()
        // Each test JVM notes the same change set, which is large on a long branch: one copy is kept.
        val shared = HashMap<String, List<String>>()
        val parts = files.mapNotNull { file ->
            val part = runCatching { parse(file, shared) }.getOrNull()
            val problem = when {
                part == null -> "could not be read"
                part.note(AgentContract.ROWS_NOTE)?.firstOrNull() != part.rows.size.toString() -> "was cut short"
                token != null && part.note(AgentContract.RUN_TOKEN_NOTE)?.firstOrNull() != token -> "was not written by this run"
                else -> null
            }
            if (problem != null) problems += "${file.name} $problem"
            part.takeIf { problem == null }
        }
        if (parts.isEmpty()) {
            warn("could not merge ${AgentContract.DECISIONS_FILE}, which may hold one test JVM's tests: ${problems.joinToString("; ")}")
            return null
        }
        if (parts.distinctBy { it.note(AgentContract.RUN_TOKEN_NOTE) }.size > 1) problems += "its test JVMs name different runs"
        val jvms = parts.distinctBy { it.jvm }.size
        val workers = CoverageDecoder.jvmCount(
            File(mapDir, AgentContract.RAW_DIR)
                .listFiles { file -> file.isDirectory && file.name.startsWith(AgentContract.WORKER_DIR_PREFIX) }.orEmpty().asList(),
        )
        // Known only where a run captured: a narrowing run leaves nothing of a test JVM but its part.
        if (problems.isEmpty() && workers > jvms) problems += "${workers - jvms} of $workers test JVMs left no decision record"
        return combine(parts, jvms, problems.joinToString("; ").ifEmpty { null })
    }

    private fun parse(file: File, shared: MutableMap<String, List<String>>): Part {
        val notes = mutableListOf<List<String>>()
        val rows = mutableListOf<String>()
        val marked = mutableListOf<String>()
        file.forEachLine { line ->
            when {
                line.startsWith(AgentContract.NOTE_PREFIX) -> notes += shared.getOrPut(line) {
                    Tsv.split(line.removePrefix(AgentContract.NOTE_PREFIX)).toList()
                }
                MARKED.any(line::startsWith) -> marked += line
                line.isNotBlank() && !line.startsWith("#") -> rows += line
            }
        }
        return Part(jvmOf(file), notes, rows, marked)
    }

    private fun combine(parts: List<Part>, jvms: Int, problem: String?): Merged {
        val rows = LinkedHashSet<String>()
        val seen = HashSet<String>()
        var twice = 0
        val counted = parts.filter { part ->
            val ids = part.rows.mapTo(HashSet()) { it.substringBefore('\t') }
            // A retry round: the tests it runs again are decided and counted already, by the first round.
            if (ids.isNotEmpty() && seen.containsAll(ids)) return@filter false
            twice += ids.count(seen::contains)
            seen += ids
            // Rows that differ are both kept, each a test JVM's decision.
            rows += part.rows
            true
        }
        // A count is not kept per test, so what two test JVMs counted cannot be told apart.
        val partial = listOfNotNull(
            problem, if (twice == 0) null else "$twice tests were decided by two test JVMs, so the counts may hold them twice",
        ).joinToString("; ").ifEmpty { null }
        val notes = notes(parts, counted)
        val text = buildString {
            append("# test\tverdict\treason\n")
            fun note(key: String, vararg fields: String) =
                append(AgentContract.NOTE_PREFIX).append(Tsv.join(key, *fields)).append('\n')
            notes.filter { it[0] == AgentContract.VERSION_NOTE }.forEach { note(it[0], *it.drop(1).toTypedArray()) }
            note(AgentContract.ROWS_NOTE, rows.size.toString())
            note(AgentContract.JVMS_NOTE, jvms.toString())
            note(AgentContract.WRITERS_NOTE, parts.size.toString())
            partial?.let { note(AgentContract.PARTIAL_NOTE, it) }
            notes.filter { it[0] != AgentContract.VERSION_NOTE }.forEach { note(it[0], *it.drop(1).toTypedArray()) }
            rows.forEach { append(it).append('\n') }
            val decided = counted.toHashSet()
            // A retry round adds the outcomes of the tests it ran again, and no decision.
            val marked = parts.flatMapTo(LinkedHashSet()) { part ->
                if (part in decided) part.marked else part.marked.filter { it.startsWith(AgentContract.RAN_LINE_PREFIX) }
            }
            for (prefix in MARKED) {
                val lines = marked.filter { it.startsWith(prefix) }
                (if (prefix == AgentContract.REACHED_BY_LINE_PREFIX) widestFirst(lines, rows) else lines)
                    .forEach { append(it).append('\n') }
            }
        }
        fun of(key: String) = notes.filter { it[0] == key }.map { it.drop(1) }
        return Merged(
            jvms,
            partial,
            incomplete = problem != null,
            tally = counts(of(AgentContract.TALLY_NOTE)),
            pins = of(AgentContract.PINS_NOTE).firstOrNull()?.let {
                Pins(it.count(0), it.count(1), it.count(2), it.getOrElse(3) { "" })
            },
            unmatchedPins = of(AgentContract.ALWAYS_RUN_NOTE).filter { it.getOrNull(1) == "0" }.map { it[0] },
            plain = of(AgentContract.PLAIN_LEFT_OUT_NOTE).firstOrNull()?.let { leftOut ->
                Plain(
                    leftOut.count(0), counts(of(AgentContract.CLASS_RUNS_WHOLE_NOTE)),
                    of(AgentContract.CLASS_RUNS_WHOLE_FIRST_NOTE).associate { it[0] to it.getOrElse(1) { "" } },
                )
            },
            uncovered = of(AgentContract.UNCOVERED_NOTE).firstOrNull()?.firstOrNull()?.takeIf(String::isNotEmpty),
            order = of(AgentContract.ORDER_NOTE).firstOrNull()?.firstOrNull(),
            sharedJvm = if (partial == null) sharedJvm(judged(rows, counted), counted) else null,
            text = text,
        )
    }

    /** The rows an observing run's writers [counted] note a selecting run would have written, else [rows]. */
    private fun judged(rows: Set<String>, counted: List<Part>): Set<String> =
        counted.asSequence().flatMap { it.marked }.filter { it.startsWith(AgentContract.OBSERVATION_LINE_PREFIX) }
            .mapTo(LinkedHashSet()) { it.removePrefix(AgentContract.OBSERVATION_LINE_PREFIX) }.ifEmpty { rows }

    /**
     * What [rows] say ran, and how much of it only because its JVM had met the change, by the rule lines
     * of [parts]. The rows and not the tally, which leaves out pinned tests and counts one kept for its
     * class as skipped.
     */
    private fun sharedJvm(rows: Set<String>, parts: List<Part>): SharedJvmAdvice.Counts {
        val included = rows.map { Tsv.split(it) }.filter { it.getOrNull(1) == "included" }
        // A test judged again once its class or a dependent runs has a row for each verdict.
        val discovered = rows.mapTo(HashSet()) { it.substringBefore('\t') }.size
        val shares = included.filter { it.getOrNull(2) == Verdict.SHARES_JVM_WITH_CHANGE.reasonToken() }.mapTo(HashSet()) { it[0] }
        val met = if (shares.isEmpty()) emptySet() else parts.asSequence().flatMap { it.marked }
            .filter { it.startsWith(AgentContract.RULES_LINE_PREFIX) }
            .map { Tsv.split(it.removePrefix(AgentContract.RULES_LINE_PREFIX)) }
            .filter { it[0] in shares && SharedJvmAdvice.metTheChange(it.getOrElse(1) { "" }) }
            .mapTo(HashSet()) { it[0] }
        return SharedJvmAdvice.Counts(shared = met.size, ran = included.distinctBy { it[0] }.size, discovered = discovered)
    }

    /**
     * One reached-by line per test, its classes ordered by how many included [rows] each reaches, ties
     * by name: a test JVM could count only its own.
     */
    private fun widestFirst(lines: List<String>, rows: Set<String>): List<String> {
        val classes = linkedMapOf<String, MutableSet<String>>()
        for (line in lines) {
            val fields = Tsv.split(line.removePrefix(AgentContract.REACHED_BY_LINE_PREFIX))
            classes.getOrPut(fields[0], ::linkedSetOf) += fields.getOrElse(1) { "" }.split(',')
        }
        val included = rows.map { Tsv.split(it) }.filter { it.getOrNull(1) == "included" }.mapTo(HashSet()) { it[0] }
        val reach = classes.filterKeys(included::contains).values.flatten().groupingBy { it }.eachCount()
        val widest = compareByDescending<String> { reach[it] ?: 0 }.thenBy { it }
        return classes.map { (test, named) ->
            AgentContract.REACHED_BY_LINE_PREFIX + Tsv.join(test, named.sortedWith(widest).joinToString(","))
        }
    }

    /**
     * Every note of [parts], in the order first met. What each writer counted is summed over
     * [counted]; a fact about the run is written once, with each distinct value when the parts differ.
     */
    private fun notes(parts: List<Part>, counted: List<Part>): List<List<String>> {
        val keys = parts.flatMapTo(LinkedHashSet()) { part -> part.notes.map { it[0] } }
        keys -= setOf(AgentContract.ROWS_NOTE, AgentContract.WRITER_NOTE)
        return keys.flatMap { key ->
            fun of(from: List<Part>) = from.flatMap { part -> part.notes.filter { it[0] == key }.map { it.drop(1) } }
            when (key) {
                in COUNTED -> listOf(listOf(counts(of(counted)).entries.joinToString(",") { "${it.key}=${it.value}" }))
                AgentContract.COMPLEMENT_NOTE -> listOf(listOf(of(counted).sumOf { it.count(0) }.toString(), of(counted).sumOf { it.count(1) }.toString()))
                AgentContract.PLAIN_LEFT_OUT_NOTE -> listOf(listOf(of(counted).sumOf { it.count(0) }.toString()))
                AgentContract.CLASS_RUNS_WHOLE_FIRST_NOTE -> of(counted).distinctBy { it[0] }
                AgentContract.PINS_NOTE -> listOf(pins(of(counted)))
                in REPEATED -> of(parts).distinct()
                in MATCHED -> of(parts).groupBy({ it.dropLast(1) }, { it.last() })
                    .map { (named, matched) -> named + if ("1" in matched) "1" else "0" }
                else -> listOf(once(key, of(parts)))
            }.map { listOf(key) + it }
        }
    }

    private fun pins(each: List<List<String>>): List<String> = listOf(
        each.sumOf { it.count(0) }.toString(),
        (each.maxOfOrNull { it.count(1) } ?: 0).toString(),
        each.sumOf { it.count(2) }.toString(),
    ) + listOfNotNull(each.firstNotNullOfOrNull { it.getOrNull(3) })

    private fun once(key: String, values: List<List<String>>): List<String> {
        // A test JVM handed no test, or pinned ones alone, decided nothing: it does not speak for the run.
        val said = values.distinct().let { all ->
            if (key in OUTCOMES) all.filter { it != listOf(AgentContract.RUN_NOT_DECIDED) }.ifEmpty { all } else all
        }
        return said.singleOrNull() ?: List(said.maxOf { it.size }) { index ->
            said.mapNotNull { it.getOrNull(index) }.filter(String::isNotEmpty).distinct().joinToString(",")
        }
    }

    private fun counts(notes: List<List<String>>): Map<String, Int> {
        val summed = linkedMapOf<String, Int>()
        notes.flatMap { it.firstOrNull().orEmpty().split(',') }.forEach { pair ->
            val count = pair.substringAfter('=', "").toIntOrNull() ?: return@forEach
            summed.merge(pair.substringBefore('='), count, Int::plus)
        }
        return summed
    }

    private fun List<String>.count(index: Int): Int = getOrNull(index)?.toIntOrNull() ?: 0
}
