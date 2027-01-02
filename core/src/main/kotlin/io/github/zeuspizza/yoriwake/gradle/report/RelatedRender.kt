package io.github.zeuspizza.yoriwake.gradle.report

/**
 * A query's answer as lines for a console: how many known tests a selecting run would run, in which
 * classes, and what only the run itself can add. Rendered from the [QueryReport.Answer] `query.json`
 * holds, and decides nothing.
 */
internal object RelatedRender {

    /** How many classes of a list are named. */
    const val CLASSES = 20

    /** What a commit changes, which the query widens to everything since the map was recorded. */
    const val BASE = "HEAD"

    // The lines a script may read. The list always ends in one of the first two, so that one without either has failed.

    /** Begins the line with the command that runs what was listed. */
    const val RUN = "[yoriwake] run: "

    /** Ends the line that says there is nothing to run. */
    const val NOTHING = "no test to run"

    /** Ends the line that says the command's exit code does not tell whether a test of a task failed. */
    const val FAILURES_IGNORED = "a failing test does not fail this build"

    /** [filter] is what narrows the run beside the build's own definition of the task, or null. */
    fun lines(answer: QueryReport.Answer, filter: String? = null): List<String> = buildList {
        val task = "[yoriwake] ${answer.task}"
        if (answer.fullRun || !answer.selectable) {
            add("$task: every test runs: ${plain(answer.reason.orEmpty())}")
        } else {
            add("$task: ${answer.tests.size} of ${answer.known} known tests related")
            val classes = answer.tests.groupBy { it.className ?: it.id }.toSortedMap()
            classes.entries.take(CLASSES).forEach { (name, tests) ->
                val verdicts = tests.map { it.verdict.reasonToken() }.distinct().sorted().joinToString()
                add("[yoriwake]     $name: ${tests.size} ($verdicts)")
            }
            if (classes.size > CLASSES) add("[yoriwake]     and ${classes.size - CLASSES} more classes")
            answer.incompleteReasons.forEach { reason ->
                add("[yoriwake]     may run more: $reason" + named(answer.alsoRuns, reason))
            }
        }
        if (filter != null) add("$task: then filtered: $filter")
    }

    private fun named(also: QueryReport.AlsoRuns, reason: String): String {
        val names = when (reason) {
            QueryReport.NOT_IN_MAP -> also.notInMapClasses
            QueryReport.CHANGED_TESTS -> also.changedTestClasses
            QueryReport.PARTLY_RECORDED -> also.partlyRecordedClasses
            else -> return ""
        }
        val more = names.size - CLASSES
        return ": " + names.take(CLASSES).joinToString() + if (more > 0) " and $more more" else ""
    }

    /**
     * The changed classes of [uncovered], and by [command] how to see which of their lines no test runs,
     * from the revision the change was compared with.
     */
    fun uncovered(uncovered: ChangedCode.Uncovered, command: (String) -> String): List<String> = buildList {
        val commits = uncovered.commits.map { it.take(COMMIT) }.distinct()
        val maps = (if (commits.size == 1) "map at " else "maps at ") + commits.take(COMMITS).joinToString() + if (commits.size > COMMITS) " and others" else ""
        add("[yoriwake] changed classes no recorded test executes ($maps): ${uncovered.classes.size}")
        uncovered.classes.take(CLASSES).forEach { add("[yoriwake]     ${it.className}" + it.sources.firstOrNull()?.let { path -> " in ${plain(path)}" }.orEmpty()) }
        if (uncovered.classes.size > CLASSES) add("[yoriwake]     and ${uncovered.classes.size - CLASSES} more classes")
        if (uncovered.untold.isNotEmpty()) {
            add("[yoriwake]     not known of ${uncovered.untold.values.sum()} more: " + uncovered.untold.entries.joinToString { (reason, count) -> "$reason ($count)" })
        }
        uncovered.bases.forEach { add("[yoriwake]     which lines: ${command(it)}") }
    }

    private const val COMMIT = 12
    private const val COMMITS = 3

    /** [text] as a line may hold it: a path could break the line, or hold [RUN] itself, which a hook hands to a shell. */
    fun plain(text: String): String = text.replace(Regex("\\p{Cntrl}"), "?").replace("[yoriwake]", "(yoriwake)")

    /** A whole [line] logged beside the list, which may name paths too, without what a hook would take for [RUN]. */
    fun beside(line: String): String = line.replace(RUN, "(yoriwake) run: ")

    /** Whether the command has to run the task of [answer]: it has a test to run, or may have one that no list names. */
    fun runsTests(answer: QueryReport.Answer): Boolean =
        answer.fullRun || !answer.selectable || answer.tests.isNotEmpty() || answer.incompleteReasons.isNotEmpty()
}
