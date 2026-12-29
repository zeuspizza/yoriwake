package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.gradle.capture.IsolatedPick
import java.io.File

/**
 * What the test JVMs' journals ([AgentContract.OUTCOMES_DIR]) say together: which tests and
 * containers failed, which were cut off, and which of those a retry passed.
 */
internal class Outcomes(
    /** Everything that failed or did not finish, by id, sorted. */
    val failures: List<Failure>,
    val counts: Counts,
    /** Why a failure may be missing, as far as the journals tell. */
    val incomplete: List<Incomplete>,
    /** Whether a test JVM left a journal, and whether any runner reported a run of its own to one. */
    val anyJournal: Boolean,
    val anyRun: Boolean,
    /**
     * How many tests and set-ups failed by top-level class and passed in no round, as
     * [JUnitXmlFailures.counts] counts the host's report; null unless only plain runners ran.
     */
    val plainFailures: Map<String, Int>?,
    /** The build's `dependsOn` entries per test, as every plain test JVM was handed them; null where one did not say. */
    val declared: String?,
    /** The ids of the tests that ran. */
    val tests: Set<String>,
    /** Every id that started, and each above one. */
    val started: Set<String>,
    /** The test JVMs that ran tests on the JUnit Platform, as their journals and decision records are named. */
    val jvms: Set<String>,
    /** Those that ran tests on a plain runner. */
    val plainJvms: Set<String>,
    /** Those of [tests] that passed or failed: not one an assumption ended, nor one its JVM took down. */
    val settled: Set<String> = tests,
) {
    class Failure(
        val id: String,
        val test: Boolean,
        /** Whether it ended [FAILED]; else it was running, or open, when its JVM ended. */
        val finished: Boolean,
        val throwable: String?,
        val passedOnRetry: Boolean,
        /**
         * Whether the first test JVM it failed in ran the tests of its class and of no other, and no retry passed,
         * whatever the build makes of that. A retry may repeat several failed classes in one JVM.
         */
        val alone: Boolean = false,
    )

    /** What the build does with a failure, as far as the journals have to be read by it. */
    class Policy(
        /** After how many failures it stops the run; 0 for never. */
        val stopsAfter: Int = 0,
        /** Whether it then ends the test JVMs where they stand, so a test open there is not at fault. */
        val stopEndsJvms: Boolean = false,
        /** Whether it runs a failed test again. */
        val retries: Boolean = false,
        /** Whether it may fail over a test that passed on a retry; such a pass excuses nothing. */
        val failsOnRetryPass: Boolean = false,
        /**
         * Below how many failures the build surely runs each failed test again, in a later test JVM; 0
         * when it may leave one out. A plain runner's id can come twice in one round, by a class and a
         * suite that holds it, and only then is a later pass surely the retry's.
         */
        val retriesAllBelow: Int = 0,
        /** How often it repeats a failed method of a plain JUnit 4 class, before that JVM's next class. */
        val repeats: Int = 0,
        /**
         * Whether each test JVM of a plain runner is handed classes and says that it ran, though it left
         * them all out. Surefire starts one that finds no class left, or none its groups name.
         */
        val everyJvmRuns: Boolean = false,
    )

    /** One of the kinds [LastRun] documents, and what it is about; [detail] never holds a test's text. */
    data class Incomplete(val kind: String, val detail: String?)

    /** Tests by their last execution; one that did not finish is in [executed] alone. */
    data class Counts(val executed: Int, val passed: Int, val failed: Int, val aborted: Int, val passedOnRetry: Int)

    /** One start of a test or container; [status] is null while it is open. */
    private class Execution(val journal: Journal, val test: Boolean, val number: Int) {
        var status: String? = null
        var throwable: String? = null
        var cutOff = false
        val failed get() = status == FAILED || status == AgentContract.JOURNAL_RETRIED
        val bad get() = failed || cutOff
    }

    private class Journal(val name: String) {
        var started = 0L
        var exited: Long? = null
        var plans = 0
        var planOpen = false
        var unreadable = false
        /** It could not be written to its end, so what is open in it says nothing. */
        val lost = name.endsWith(AgentContract.JOURNAL_LOST_SUFFIX)
        /** The plain runner whose tests these are; empty on the JUnit Platform. */
        var runner = ""
        /** What the build declares per test; null when it did not say. */
        var declared: String? = null
        /** The runner whose tests this may lack; null when it lacks none. */
        var unseen: String? = null
        /** The build process that started the JVM; empty when it was not told. */
        var build = ""
        /** In the order they started. */
        val executions = mutableListOf<Pair<String, Execution>>()
        /** The one test class whose tests the JVM ran; null for several, or where the journal may lack some. */
        val onlyClass: String? by lazy {
            if (lost) null else executions.mapNotNullTo(HashSet()) { IsolatedPick.classOf(it.first) }.singleOrNull()
        }

        /**
         * Whether the JVM did what it was handed: one handed no test ends by itself, without a plan. In a
         * task that failed, one that ended between two plans, in no order, may have been handed more.
         */
        fun whole(taskFailed: Boolean) = if (plans > 0) !planOpen && (exited != null || !taskFailed) else exited != null
    }

    companion object {
        const val FAILED = "FAILED"
        private val SETTLED = setOf(AgentContract.OUTCOME_SUCCESSFUL, FAILED)
        const val JVM_DID_NOT_FINISH = "jvm-did-not-finish"
        const val JOURNAL_UNREADABLE = "journal-unreadable"
        const val STOPPED_EARLY = "stopped-early"
        const val TASK_FAILED = "task-failed"
        const val RUNNER_NOT_JOURNALED = "runner-not-journaled"

        /** The journals in [AgentContract.OUTCOMES_DIR] that were there before the run and could not be deleted, a name a line. */
        private const val LEFT_FILE = "left-by-earlier-runs"

        /**
         * Notes the journals still under [recordsDir] once it was cleared for a run: Windows deletes none that
         * a test JVM has open. That JVM may write on, and [read] would take it for one of the run's.
         */
        fun noteLeft(recordsDir: File) {
            val directory = File(recordsDir, AgentContract.OUTCOMES_DIR)
            val left = directory.list().orEmpty().filter { AgentContract.JOURNAL_SUFFIX in it }
            if (left.isNotEmpty()) File(directory, LEFT_FILE).writeText(left.joinToString("\n", transform = ::nameOf))
        }

        /** A journal's name, whether or not it was lost since. */
        private fun nameOf(file: String) = file.removeSuffix(AgentContract.JOURNAL_LOST_SUFFIX)

        /**
         * Reads the journals under [recordsDir]. One last written before [since], or [noteLeft], is an earlier run's and
         * adds nothing but the doubt, as does one of a build other than [build]. [unaccounted] is what the
         * build tool said, or could not say, that failing tests do not explain; null when it is nothing.
         */
        fun read(
            recordsDir: File, since: Long, build: String, policy: Policy, taskFailed: Boolean, unaccounted: String? = null,
        ): Outcomes {
            val files = File(recordsDir, AgentContract.OUTCOMES_DIR).listFiles { file ->
                file.isFile && file.name.removeSuffix(AgentContract.JOURNAL_LOST_SUFFIX).endsWith(AgentContract.JOURNAL_SUFFIX)
            }.orEmpty().sortedBy(File::getName)
            val left = File(recordsDir, "${AgentContract.OUTCOMES_DIR}/$LEFT_FILE").takeIf(File::isFile)?.readLines().orEmpty().toSet()
            val (current, older) = files.partition { it.lastModified() >= since && nameOf(it.name) !in left }
            val (journals, others) = current.map(::parse).sortedWith(compareBy({ it.started }, { it.name }))
                .partition { it.build.isEmpty() || it.build == build }
            val incomplete = mutableListOf<Incomplete>()
            older.forEach { incomplete += Incomplete(JOURNAL_UNREADABLE, "${it.name} is of an earlier run") }
            others.forEach { incomplete += Incomplete(JOURNAL_UNREADABLE, "${it.name} is of another build") }
            journals.filter { it.unreadable || it.lost }.forEach { incomplete += Incomplete(JOURNAL_UNREADABLE, it.name) }
            journals.mapNotNullTo(sortedSetOf()) { it.unseen }.forEach { incomplete += Incomplete(RUNNER_NOT_JOURNALED, it) }

            val failures = journals.sumOf { journal -> journal.executions.count { it.second.status == FAILED } }
            val stopped = policy.stopsAfter > 0 && failures >= policy.stopsAfter
            if (stopped) incomplete += Incomplete(STOPPED_EARLY, null)
            // Elsewhere a JVM goes on to its end, and JUnit 4 refuses each further test once it is announced.
            if (stopped) journals.filter { it.runner.isNotEmpty() && it.exited != null }
                .forEach { journal -> if (journal.executions.removeAll { it.second.status == null }) journal.planOpen = false }
            // Where the stop ends the JVMs, what was open then is not at fault.
            if (!stopped || !policy.stopEndsJvms) {
                val runless = policy.everyJvmRuns && journals.any { it.runner.isNotEmpty() }
                for (journal in journals.filterNot { it.lost || it.whole(taskFailed) && !(runless && it.plans == 0) }) {
                    incomplete += Incomplete(JVM_DID_NOT_FINISH, journal.name.removeSuffix(AgentContract.JOURNAL_SUFFIX))
                    markCutOff(journal)
                }
            }

            val byId = LinkedHashMap<String, MutableList<Execution>>()
            journals.forEach { journal -> journal.executions.forEach { (id, execution) -> byId.getOrPut(id, ::mutableListOf) += execution } }
            val bad = byId.filterValues { executions -> executions.any { it.bad } }.toSortedMap()
            val passed = if (!policy.retries) emptySet() else bad.filter { (id, executions) -> !plain(executions) && passedOnRetry(id, executions) }.keys
            val plain = bad.filterValues(::plain)
            // Only a build that went on as it does with failing tests retried what it says it does.
            val retriesAll = policy.retries && failures < policy.retriesAllBelow && !stopped && unaccounted == null
            val repeats = if (policy.retries && !stopped) policy.repeats else 0
            val settled = passed + plain.filter { (id, executions) -> plainPassedOnRetry(id, executions, byId, retriesAll, repeats) }.keys
            // The task failed and nothing left explains it: one of these did, so none is said to be fine.
            val unexplained = taskFailed && settled.size == bad.size
            // Beside a test JVM that did not finish, that is what the build tool's failure says too.
            if (unexplained || unaccounted != null && incomplete.none { it.kind == JVM_DID_NOT_FINISH }) {
                incomplete += Incomplete(TASK_FAILED, unaccounted)
            }
            val marked = if (unexplained || policy.failsOnRetryPass) emptySet() else settled
            val listed = bad.map { (id, executions) ->
                val last = executions.last { it.bad }
                Failure(id, last.test, finished = last.failed, throwable = last.throwable, passedOnRetry = id in marked,
                    alone = IsolatedPick.classOf(id).let { own -> own != null && id !in settled && executions.first { it.bad }.journal.onlyClass == own })
            }
            val ran = journals.filter { it.plans > 0 }
            val plainFailures = if (ran.isEmpty() || ran.any { it.runner.isEmpty() }) null else plain.entries
                .flatMap { (id, executions) -> classesOf(id).map { it to stillFailing(executions) } }
                .groupBy({ it.first }, { it.second }).mapValues { it.value.sum() }
            return Outcomes(listed, count(byId, listed), incomplete, journals.isNotEmpty(), anyRun = ran.isNotEmpty(), plainFailures,
                declared = ran.map { if (it.runner.isEmpty()) null else it.declared }.distinct().singleOrNull(),
                tests = byId.filterValues { it.last().test }.keys, started = withParents(byId.keys),
                jvms = jvmsOf(ran.filter { it.runner.isEmpty() }), plainJvms = jvmsOf(ran.filter { it.runner.isNotEmpty() }),
                settled = byId.filterValues { it.last().test && it.last().status in SETTLED }.keys)
        }

        private fun jvmsOf(journals: List<Journal>) = journals.mapTo(HashSet()) { nameOf(it.name).removeSuffix(AgentContract.JOURNAL_SUFFIX) }

        private fun withParents(ids: Set<String>): Set<String> = ids.toHashSet().apply {
            for (id in ids) {
                var slash = id.lastIndexOf('/')
                // One that is there has its own parents there.
                while (slash > 0 && add(id.substring(0, slash))) slash = id.lastIndexOf('/', slash - 1)
            }
        }

        private fun parse(file: File): Journal {
            val journal = Journal(file.name)
            val open = HashMap<String, Execution>()
            val text = runCatching { file.readText() }.getOrElse { journal.unreadable = true; return journal }
            // Cut off within its last line: the rest stands.
            if (!text.endsWith("\n")) journal.unreadable = true
            for (line in text.substringBeforeLast('\n', "").split('\n').filter(String::isNotEmpty)) {
                val fields = Tsv.split(line)
                val read = when {
                    fields[0] == AgentContract.JOURNAL_JVM && fields.size == 3 -> {
                        journal.build = fields[2]
                        fields[1].toLongOrNull()?.let { journal.started = it } != null
                    }
                    fields[0] == AgentContract.JOURNAL_PLAN_START && fields.size <= 2 -> {
                        journal.plans++
                        journal.planOpen = true
                        journal.runner = fields.getOrElse(1) { "" }
                        open.clear()
                        true
                    }
                    fields[0] == AgentContract.JOURNAL_DEPENDS_ON && fields.size == 2 -> {
                        journal.declared = fields[1]
                        true
                    }
                    fields[0] == AgentContract.JOURNAL_UNSEEN && fields.size == 2 -> {
                        journal.unseen = fields[1]
                        true
                    }
                    fields[0] == AgentContract.JOURNAL_START && fields.size == 4 &&
                        (fields[2] == AgentContract.JOURNAL_TEST || fields[2] == AgentContract.JOURNAL_CONTAINER) -> {
                        val execution = Execution(journal, fields[2] == AgentContract.JOURNAL_TEST, journal.executions.size)
                        open[fields[1]] = execution
                        journal.executions += fields[3] to execution
                        true
                    }
                    fields[0] == AgentContract.JOURNAL_FAILURE && fields.size == 3 ->
                        open[fields[1]]?.let { it.throwable = fields[2].ifEmpty { null } } != null
                    fields[0] == AgentContract.JOURNAL_END && fields.size == 3 ->
                        open.remove(fields[1])?.let { it.status = fields[2] } != null
                    fields[0] == AgentContract.JOURNAL_PLAN_END && fields.size == 1 -> {
                        journal.planOpen = false
                        true
                    }
                    fields[0] == AgentContract.JOURNAL_EXIT && fields.size == 2 ->
                        fields[1].toLongOrNull()?.let { journal.exited = it } != null
                    else -> false
                }
                if (!read) journal.unreadable = true
            }
            return journal
        }

        /** Marks what was running as [journal]'s JVM ended: its open tests, or with none its innermost open container. */
        private fun markCutOff(journal: Journal) {
            if (!journal.planOpen) return
            val open = journal.executions.filter { it.second.status == null }
            // A test may hold others, as a Spock feature its iterations: the inner one was running.
            fun innermost(of: List<Pair<String, Execution>>) = of.filter { (id, _) -> of.none { it.first.startsWith("$id/") } }
            val tests = innermost(open.filter { it.second.test })
            tests.ifEmpty { listOfNotNull(innermost(open).maxByOrNull { it.second.number }) }.forEach { it.second.cutOff = true }
        }

        /**
         * Whether the last of [executions], ordered by JVM start and then as they ran, passed, and is a
         * retry of every one that did not: later in its JVM, or in a JVM that started once the JVM it
         * failed in had ended. An id that names no class is in every JVM, so nothing says one repeats it.
         */
        private fun passedOnRetry(id: String, executions: List<Execution>): Boolean {
            val last = executions.last()
            return last.status == AgentContract.OUTCOME_SUCCESSFUL && classPrefixOf(id) != null &&
                executions.filter { it.bad }.all { failed ->
                    failed.journal === last.journal || failed.journal.exited?.let { last.journal.started > it } == true
                }
        }

        /**
         * How many names the host's report gives what [executions] of one plain id left failed: one of a
         * JUnit 4 id, unless it passed in some round, and up to one each of what TestNG last ran, whose rows
         * share the id.
         */
        private fun stillFailing(executions: List<Execution>): Int {
            val last = executions.last().journal
            return if (last.runner == AgentContract.RUNNER_TESTNG) executions.count { it.journal === last && (it.status == FAILED || it.cutOff) }
            else if (executions.any { it.status == AgentContract.OUTCOME_SUCCESSFUL }) 0 else 1
        }

        private fun plain(executions: List<Execution>) = executions.first().journal.runner.isNotEmpty()

        /**
         * As [passedOnRetry], for a runner off the Platform. There one id can stand for several runs of a
         * round, TestNG's of each data row or a class's own and its suite's, so a pass after a failure is
         * a retry's only where nothing else can have made it:
         *
         * - TestNG said that it runs the failed attempt again, and what came last passed;
         * - the build surely retries what fails, and all that ran of it once every JVM it failed in had
         *   ended passed. For a class that failed as a whole, its tests, since no runner reports a class
         *   that did not fail;
         * - Surefire repeated the method, which is all that ran in between: failures it had repeats left
         *   for, then one pass, and it never ran besides.
         */
        private fun plainPassedOnRetry(
            id: String, executions: List<Execution>, byId: Map<String, List<Execution>>, retriesAll: Boolean, repeats: Int,
        ): Boolean {
            if (classPrefixOf(id) == null) return false
            val failedIn = executions.groupBy { it.journal }.filterValues { ran -> ran.any { it.bad } && !passes(ran) }.keys
            if (failedIn.isEmpty()) return true
            val repeated = executions.dropLastWhile { !it.bad }
            if (failedIn.singleOrNull()?.runner == AgentContract.RUNNER_JUNIT4 && repeated.size in 1..repeats && executions.size == repeated.size + 1) {
                val journal = executions.first().journal
                return executions.all { it.test && it.journal === journal } && repeated.all { it.status == FAILED } &&
                    executions.last().status == AgentContract.OUTCOME_SUCCESSFUL &&
                    journal.executions.subList(executions.first().number, executions.last().number)
                        .all { (between, _) -> classPrefixOf(between) == classPrefixOf(id) }
            }
            val ended = failedIn.map { it.exited ?: return false }.max()
            if (!retriesAll) return false
            val ran = if (executions.first().test) executions else byId.filterKeys { it.startsWith("$id/") }.values.flatten()
            val later = ran.filter { it.journal.started > ended }.groupBy { it.journal }.values
            return if (executions.first().test) later.isNotEmpty() && later.all(::passes)
            else later.flatten().any { it.status == AgentContract.OUTCOME_SUCCESSFUL }
        }

        /** Whether [ran], what one JVM ran of an id, passed: nothing failed but attempts TestNG ran again. */
        private fun passes(ran: List<Execution>): Boolean =
            ran.last().status == AgentContract.OUTCOME_SUCCESSFUL &&
                ran.all { it.status == AgentContract.OUTCOME_SUCCESSFUL || it.status == AgentContract.JOURNAL_RETRIED }

        private fun count(byId: Map<String, List<Execution>>, failures: List<Failure>): Counts {
            val listed = failures.filterNot { it.passedOnRetry }.associateBy { it.id }
            // A failure no retry is known to have passed counts as one, whatever ran after it.
            val ended = byId.filterValues { it.last().test }.map { (id, executions) ->
                val failure = listed[id]
                if (failure == null) executions.last().status else if (failure.finished) FAILED else null
            }
            return Counts(
                executed = ended.size,
                passed = ended.count { it == AgentContract.OUTCOME_SUCCESSFUL },
                failed = ended.count { it == FAILED },
                aborted = ended.count { it == "ABORTED" },
                passedOnRetry = failures.count { it.passedOnRetry },
            )
        }

        /** The segment types that name a test class, outermost first in an id: Jupiter's, Vintage's, Spock's and Kotest's. */
        private val CLASS_SEGMENTS = setOf("class", "class-template", "runner", "spec")

        /** [id] up to and including its outermost class; null when it names none, as an engine's or Cucumber's. */
        fun classPrefixOf(id: String): String? {
            var end = 0
            for (segment in id.split("]/[")) {
                end += segment.length + if (end == 0) 0 else SEPARATOR
                if (segment.removePrefix("[").substringBefore(':') in CLASS_SEGMENTS) {
                    return if (end == id.length) id else id.substring(0, end) + "]"
                }
            }
            return null
        }

        private const val SEPARATOR = 3

        /** The top-level class of each class [id] names, a suite's and that of the test in it. */
        fun classesOf(id: String): Set<String> {
            val segments = FilterRule.segments(id)
            // Under a JUnit 4 suite the test's own class is in its description: `Suite`, `ATest`, `a(ATest)`.
            val described = if (segments.none { it[0] == "runner" }) emptyList()
            else segments.filter { it[0] == "test" }.map { it[1].substringAfterLast('(').substringBefore(')') }
            return (segments.filter { it[0] in CLASS_SEGMENTS }.map { it[1] } + described).mapTo(LinkedHashSet()) { it.substringBefore('$') }
        }
    }
}
