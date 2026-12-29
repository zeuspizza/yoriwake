package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.agent.select.QueryAnswer
import io.github.zeuspizza.yoriwake.agent.select.Rule
import io.github.zeuspizza.yoriwake.agent.select.Selector
import io.github.zeuspizza.yoriwake.agent.select.Strictness
import io.github.zeuspizza.yoriwake.gradle.change.Established
import io.github.zeuspizza.yoriwake.gradle.change.InlineWidening
import io.github.zeuspizza.yoriwake.gradle.change.ScopedChange
import io.github.zeuspizza.yoriwake.gradle.change.provableAsJudged
import java.io.File
import java.time.Instant

/**
 * A query's answers as a page to open: for each test task whether a selecting run would narrow, what
 * changed, and which tests that selects. Rendered from the [QueryReport.Answer] `query.json` holds,
 * so the two cannot disagree, and it decides nothing.
 *
 * Every section says first whether the run is narrowed: a list of tests read as "what runs", where
 * every test does, is the one misreading that would hide a failure. One file, with no script and
 * nothing loaded from elsewhere; every string that is not the page's own goes through [escape].
 */
internal object QueryHtml {

    /** Where the page goes below a build directory when the caller named no directory. */
    const val FILE = "reports/yoriwake/query/index.html"

    /** How many of a class's tests are named: a wide change has them by the thousand for every class. */
    const val TESTS_PER_CLASS = 50

    /** Why a test task the caller left out has no section. */
    const val NOT_ASKED = "not asked about"

    /** The heading no section of a full run may hold. */
    const val TESTS_HEADING = "Selected tests"

    /** What a changed class did to the answer. */
    enum class State(val token: String, val meaning: String) {
        REACHED("reached", "the recorded coverage of the tests below holds it"),
        OWN_TEST_CLASS("own-test-class", "a test class of this task, whose known tests run"),
        LINE_ONLY("line-only", "only its line numbers changed, so only a test that could have seen them runs"),
        INLINED("inlined", "it holds only inline functions, and the classes that copied them stand in for it"),
        TEST_OUTPUT("test-output", "of this task's test output, and no selected test's own coverage holds it; a test it declares that the map does not know runs"),
        UNTESTED("untested", "no recorded test used it, as far as the build and the map can tell"),
        NOT_COVERED("not-covered", "no selected test's own coverage holds it; a test that shared a JVM with it runs by the rule named beside that test"),
        RUNS_EVERYTHING("runs-everything", "every test runs"),
    }

    class ChangedClass(
        val name: String,
        /** The changed files behind it; empty when only its compiled code changed. */
        val paths: List<String>,
        val state: State,
        /** Why this class runs everything, where it is one that does. */
        val forces: String? = null,
        /** The selected tests whose coverage holds it. */
        val tests: List<String> = emptyList(),
    )

    /** The changed classes [decision] was made from, as it judged each; [answer] is that decision's. */
    fun changed(
        scoped: ScopedChange,
        established: Established,
        widening: InlineWidening,
        decision: Selector.Decision,
        answer: QueryAnswer,
    ): List<ChangedClass> {
        val change = scoped.change
        // As the selector names them: a moved file's class under the file it moved from.
        val sources = sortedMapOf<String, MutableSet<String>>()
        change.classPrefixes.forEach { sources.getOrPut(change.movedFrom(it)) { sortedSetOf() } }
        change.prefixesByPath.forEach { (path, prefixes) -> prefixes.forEach { sources[change.movedFrom(it)]?.add(path) } }
        if (answer.fullRun) {
            val uncovered = decision.uncovered()
            return sources.map { (name, paths) -> ChangedClass(name, paths.toList(), State.RUNS_EVERYTHING, forces = uncovered[name]?.phrase()) }
        }
        return narrowed(
            sources, answer.tests, { decision.rules()?.classesFor(it).orEmpty() },
            own = established.testClasses.mapTo(HashSet(), change::movedFrom),
            untested = provableAsJudged(established, change).toSet(),
            linesOnly = widening.lines?.classes.orEmpty(),
            inlined = widening.accountedByInliners,
        )
    }

    /**
     * The changed classes of a narrowed run: those of [sources], each with its files, and every other one
     * [classesOf] names behind a test of [tests]. The rest say what else the decision knows of a class.
     */
    fun narrowed(
        sources: Map<String, Collection<String>>, tests: List<QueryAnswer.Test>, classesOf: (String) -> Collection<String>,
        own: Set<String>, untested: Set<String>, linesOnly: Set<String>, inlined: Set<String>,
    ): List<ChangedClass> {
        val reached = sortedMapOf<String, MutableList<String>>()
        tests.forEach { test -> classesOf(test.id).forEach { name -> reached.getOrPut(name) { mutableListOf() } += test.id } }
        // Which class opened a shared JVM's window is not in the rules, so with one open none is called untested.
        // Test output holds helpers too, and a test class whose lines alone moved keeps its tests out.
        val ownTests = tests.filter { Rule.OWN_CLASS_CHANGED.token() in it.rules.split(",") }.mapNotNullTo(HashSet()) { it.className }
        val sharesJvm = tests.any { SHARED_JVM in it.rules }
        return (sources.keys + reached.keys).toSortedSet().map { name ->
            val ran = reached[name].orEmpty()
            val state = when {
                name in own && ownTests.any { it == name || it.startsWith("$name$") } -> State.OWN_TEST_CLASS
                ran.isNotEmpty() -> State.REACHED
                name in linesOnly -> State.LINE_ONLY
                name in inlined -> State.INLINED
                name in own -> State.TEST_OUTPUT
                name in untested && !sharesJvm -> State.UNTESTED
                else -> State.NOT_COVERED
            }
            ChangedClass(name, sources[name].orEmpty().toList(), state, tests = ran)
        }
    }

    /** One test task's part of the page, made where its answer is and joined where the page is. */
    class Section(
        val task: String,
        /** The section's first words, and the page's line for the task. */
        val outcome: String,
        val narrowed: Boolean,
        val html: String,
    ) {
        companion object {
            /** Of a task whose query did not run or could not be rendered: on the page as that, never missing from it. */
            fun notAnswered(task: String): Section {
                val outcome = "Not answered: take it that every test runs"
                return Section(
                    task, outcome, false,
                    heading(outcome, false) + "<p>This build made no answer for the task, so nothing says that one of its tests can be left out.</p>\n",
                )
            }
        }
    }

    /**
     * [answer] as a section. [filter] is what narrows the run beside the build's own definition of the
     * task, or null; [classes] what [changed] made of the change, or null when the answer was settled
     * before it was looked at; [commitOf] a git name's commit, where git can say.
     */
    fun section(
        answer: QueryReport.Answer,
        filter: String? = null,
        classes: List<ChangedClass>? = null,
        /** The map's commit, which [answer] keeps back where it dates nothing for the done check. */
        mapCommit: String? = answer.mapCommit,
        commitOf: (String) -> String? = { null },
    ): Section {
        val everything = answer.fullRun || !answer.selectable
        val filtered = answer.selectable && filter != null
        val status = RunStatus.ofQuery(answer, filter)
        val outcome = when {
            !answer.selectable -> "Declined: every test runs"
            everything && filtered -> "Full run, then filtered"
            everything -> "Full run: every test runs"
            else -> "Narrowed: ${answer.tests.size} of ${answer.known} known tests" +
                (if (answer.mode == Strictness.SAFE.token()) "" else ", in ${answer.mode} mode") + (if (filtered) ", then filtered" else "")
        }
        val html = buildString {
            append(heading(outcome, !everything))
            append("<p>").append(escape(status.statement)).append("</p>\n<dl>\n")
            answer.reason?.let { fact("Why", escape(it)) }
            listOfNotNull(answer.fullRunKind, answer.refusalKind).distinct().takeIf { it.isNotEmpty() }
                ?.let { kinds -> fact("Kind", kinds.joinToString(" ") { code(it) }) }
            fact("Compared with", answer.base?.let { base ->
                code(base) + commitOf(base)?.takeIf { it != base }?.let { " (${code(it)})" }.orEmpty()
            } ?: "nothing: settled before the change was looked at")
            fact("Map recorded at", mapCommit?.let(::code) ?: "not known")
            fact("Mode", code(answer.mode))
            fact("Run it with", code(answer.runCommand))
            append("</dl>\n")
            asked(answer.inputs)
            changes(answer, classes)
            if (!everything) {
                tests(answer)
                beyond(answer, filtered)
            }
            if (answer.variants != null) append("<p>The settings asked for with <code>variants</code> are decided in <code>query.json</code> alone; this is the build's own.</p>\n")
        }
        return Section(answer.task, outcome, !everything, html)
    }

    /**
     * The whole page for [project]: [sections] in order, below a line for each. [without] is every other
     * test task the page has no answer of, by its path, with what that means.
     */
    fun page(
        project: String, pluginVersion: String, head: String?, written: Instant, sections: List<Section>, without: List<Pair<String, String>> = emptyList(),
    ): String = buildString {
        append("<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n<meta charset=\"utf-8\">\n")
        // Nothing runs or loads even if a string got past the escaping.
        append("<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'\">\n")
        append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
        append("<title>yoriwake: what a selecting run would do in ").append(escape(project)).append("</title>\n")
        append("<style>\n").append(STYLE).append("\n</style>\n</head>\n<body>\n<main>\n")
        append("<h1>What a selecting run would do in ").append(code(project)).append("</h1>\n")
        append("<p>").append(RunStatus.NOTHING_RAN).append(" This is a snapshot of ").append(written)
        append(", with <code>HEAD</code> at ").append(head?.let(::code) ?: "a commit git could not name")
        append(" and the working tree's edits of that moment. After another edit or commit, ask again.</p>\n")
        append("<ul class=\"tasks\">\n")
        sections.forEachIndexed { at, section ->
            append("<li><a href=\"#task-").append(at + 1).append("\">").append(code(section.task)).append("</a> ")
            append(outcome(section.outcome, section.narrowed)).append("</li>\n")
        }
        without.forEach { (task, why) -> append("<li>").append(code(task)).append(" ").append(why).append("</li>\n") }
        append("</ul>\n")
        sections.forEachIndexed { at, section ->
            append("<section id=\"task-").append(at + 1).append("\">\n<p class=\"task\">").append(code(section.task)).append("</p>\n")
            append(section.html).append("</section>\n")
        }
        append("<footer>\n<h2>What the map cannot see</h2>\n<ul>\n")
        append("<li>It holds whole classes: a changed method selects every test that ran any code of its class.</li>\n")
        append("<li>It holds what the tests did when it was recorded, at the commit each task names.</li>\n")
        append("<li>It holds no test written since. A new test always runs, and is counted only when it does.</li>\n")
        append("</ul>\n<p>yoriwake ").append(escape(pluginVersion)).append("</p>\n</footer>\n</main>\n</body>\n</html>\n")
    }

    /** Writes [page] whole, so a browser never opens half of it. */
    fun write(file: File, page: String) {
        file.parentFile.mkdirs()
        val partial = File(file.parentFile, file.name + ".part")
        partial.writeText(page)
        java.nio.file.Files.move(partial.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    /**
     * Where a project's page goes: below its [buildDir], or, when the caller named a directory every
     * project writes into, beside the project's own file there.
     */
    fun fileFor(buildDir: File, outputDir: File?, sanitizedProject: String): File =
        if (outputDir == null) File(buildDir, FILE) else File(outputDir, "project-$sanitizedProject.html")

    private fun outcome(text: String, narrowed: Boolean) = "<strong class=\"${if (narrowed) "narrowed" else "full"}\">${escape(text)}</strong>"

    private fun heading(text: String, narrowed: Boolean) = "<h2>${outcome(text, narrowed)}</h2>\n"

    private fun StringBuilder.fact(name: String, html: String) {
        append("<dt>").append(name).append("</dt><dd>").append(html).append("</dd>\n")
    }

    private fun StringBuilder.asked(inputs: QueryReport.Inputs) {
        val given = inputs.files + inputs.classes + inputs.patchPaths
        if (given.isEmpty()) return
        append("<h3>Asked about, beside the pending change</h3>\n")
        list(given.map(::code))
        if (inputs.unedited.isNotEmpty()) {
            append("<p>Not edited yet, so judged on the bytes they have now:</p>\n")
            list(inputs.unedited.map(::code))
        }
        if (inputs.unresolved.isNotEmpty()) {
            append("<p>No project's sources hold these classes, so nothing here speaks for them:</p>\n")
            list(inputs.unresolved.map(::code))
        }
    }

    private fun StringBuilder.changes(answer: QueryReport.Answer, classes: List<ChangedClass>?) {
        if (classes == null) {
            append("<h3>Changed classes</h3>\n<p>Not worked out: the answer was settled first.</p>\n")
            return
        }
        append("<h3>Changed classes: ").append(answer.changedClasses).append("</h3>\n")
        if (classes.isEmpty()) append("<p>No changed class is one this task can load.</p>\n")
        else {
            append("<div class=\"wide\"><table>\n<thead><tr><th scope=\"col\">Class</th><th scope=\"col\">What it does to the run</th></tr></thead>\n<tbody>\n")
            classes.forEach { changed ->
                append("<tr><td>").append(code(changed.name))
                if (changed.paths.isEmpty()) append("<br><small>not edited itself: its compiled code changed</small>")
                changed.paths.forEach { append("<br><small>").append(escape(it)).append("</small>") }
                append("</td><td>").append(code(changed.state.token)).append(": ").append(changed.state.meaning)
                changed.forces?.let { append("; this class is a reason, as ").append(escape(it)) }
                if (changed.tests.isNotEmpty()) {
                    append("<details><summary>").append(count(changed.tests.size, "selected test")).append("</summary>")
                    list(changed.tests.take(TESTS_PER_CLASS).map(::code))
                    more(changed.tests.size - TESTS_PER_CLASS)
                    append("</details>")
                }
                append("</td></tr>\n")
            }
            append("</tbody>\n</table></div>\n")
        }
        val unmappable = answer.unmappablePathsSample
        if (unmappable.isEmpty()) return
        append("<h3>Changed files coverage cannot see: ").append(unmappable.size).append("</h3>\n")
        list(unmappable.take(UNMAPPABLE_SAMPLE).map(::code))
        more(unmappable.size - UNMAPPABLE_SAMPLE)
    }

    private fun StringBuilder.tests(answer: QueryReport.Answer) {
        append("<h3>").append(TESTS_HEADING).append(": ").append(answer.tests.size).append("</h3>\n")
        val listed = answer.listedTests
        listed.groupBy { it.className ?: "" }.toSortedMap().forEach { (name, tests) ->
            append("<details><summary>").append(if (name.isEmpty()) "Of no class" else code(name)).append(": ").append(count(tests.size, "test")).append("</summary>\n")
            append("<div class=\"wide\"><table>\n<thead><tr><th scope=\"col\">Test</th><th scope=\"col\">Verdict</th><th scope=\"col\">Rules</th></tr></thead>\n<tbody>\n")
            tests.sortedBy { it.id }.forEach { test ->
                append("<tr><td>").append(escape(shortName(test.id))).append("<br><small>").append(escape(test.id)).append("</small></td><td>")
                append(code(test.verdict.reasonToken())).append("</td><td>").append(code(test.rules)).append("</td></tr>\n")
            }
            append("</tbody>\n</table></div>\n</details>\n")
        }
        if (answer.truncated) append("<p>The list is cut at ").append(answer.limit).append(" of ").append(answer.tests.size).append(" tests.</p>\n")
        val named = listed.flatMapTo(HashSet()) { it.rules.split(",") }
        val rules = Rule.values().filter { it.token() in named }
        if (rules.isEmpty()) return
        append("<details><summary>What the rules mean</summary>\n<dl>\n")
        rules.forEach { fact(code(it.token()), meaningOf(it)) }
        append("</dl>\n</details>\n")
    }

    /** What the run runs beside the listed tests, which only it can tell. */
    private fun StringBuilder.beyond(answer: QueryReport.Answer, filtered: Boolean) {
        append("<h3>Also runs: only a real run can see these</h3>\n")
        val reasons = answer.incompleteReasons
        if (reasons.isEmpty()) {
            append(if (filtered) "<p>Nothing, and its filter leaves some of the tests above out.</p>\n" else "<p>Nothing: the run runs the tests above and no other.</p>\n")
            return
        }
        list(reasons.map(::escape))
        val also = answer.alsoRuns
        listOf(
            "Test output classes the map does not hold" to also.notInMapClasses,
            "Changed test classes" to also.changedTestClasses,
            "Always-run patterns" to also.alwaysRunPatterns,
            "Tags" to also.tags,
            "<code>dependsOn</code> entries for named tests" to also.scopedDependsOn,
        ).filter { it.second.isNotEmpty() }.forEach { (name, values) ->
            append("<details><summary>").append(name).append(": ").append(values.size).append("</summary>")
            list(values.map(::code))
            append("</details>\n")
        }
    }

    /** [items], each already HTML. */
    private fun StringBuilder.list(items: List<String>) {
        if (items.isNotEmpty()) items.joinTo(this, "", "<ul>", "</ul>\n") { "<li>$it</li>" }
    }

    private fun StringBuilder.more(beyond: Int) {
        if (beyond > 0) append("<p>and ").append(beyond).append(" more</p>\n")
    }

    /** What the id says below the test's class: its method, or whatever its engine calls it. */
    private fun shortName(id: String): String =
        FilterRule.segments(id).filterNot { it[0] in CONTAINERS }.joinToString(" / ") { it[1] }.ifEmpty { id }

    /** What every rule that runs a test for sharing a JVM starts with. */
    private const val SHARED_JVM = "shares-jvm-"

    private val CONTAINERS = setOf("engine", "suite", "class", "nested-class", "fq-nested-class", "runner", "spec")

    /** No `else`: a new rule is explained here before it can reach a page. */
    private fun meaningOf(rule: Rule): String = when (rule) {
        Rule.REACHES_CHANGE -> "its own coverage holds a changed class"
        Rule.OWN_CLASS_CHANGED -> "its own test class changed"
        Rule.CHANGED_BYTES -> "its own coverage holds a class whose compiled code changed though its source did not"
        Rule.CLASS_SETUP -> "the set-up or tear-down of its class ran a changed class"
        Rule.SHARES_JVM_CHANGED_CLASS -> "it ran in a test JVM after that JVM first used a changed class"
        Rule.SHARES_JVM_CHANGED_BYTES -> "it ran in a test JVM after that JVM first used a class whose compiled code changed"
        Rule.SHARES_JVM_MOVED_CLASSPATH_FILE -> "it ran in a test JVM after that JVM first read or looked for a file that changed since"
        Rule.SHARES_JVM_IGNORED_PATH -> "it ran in a test JVM after that JVM first read a changed path pathIgnore leaves out"
        Rule.SHARES_JVM_CHANGED_JAR -> "it ran in a test JVM after that JVM first used a library that changed"
        Rule.SHARES_JVM_UNOBSERVED -> "it ran in a test JVM after something yoriwake could not observe"
        Rule.SHARES_JVM_UNPOSITIONED -> "the map does not say when it ran, so nothing says it ran before the change was used"
        Rule.SHARES_JVM_LINES_OBSERVED -> "it could have seen the line numbers of a class that changed in them alone"
        Rule.NOT_KNOWN_TO_PASS -> "the map does not record it as passed"
        Rule.NOT_IN_MAP -> "the map has never seen it"
        Rule.ALWAYS_RUN -> "it is pinned to always run"
        Rule.DECLARES_CHANGED_PATH -> "it declares a dependency on a changed path"
        Rule.ENGINE_RUNS_EVERYTHING -> "its test engine runs all of its tests or none"
        Rule.CLASS_GRANULARITY -> "another test of its class is selected, and whole classes run"
        Rule.CLASS_RUNS_WHOLE -> "its class uses a runner that runs it whole"
        Rule.DEPENDED_ON -> "a TestNG test that runs depends on it"
    }

    private fun count(of: Int, one: String) = "$of $one${if (of == 1) "" else "s"}"

    private fun code(text: String) = "<code>${escape(text)}</code>"

    /**
     * [text] as text, in an element or a quoted attribute. A control character, which HTML does not
     * allow, and one that would reorder the text around it are shown as a replacement.
     */
    fun escape(text: String): String = buildString(text.length) {
        for (c in text) when {
            c == '&' -> append("&amp;")
            c == '<' -> append("&lt;")
            c == '>' -> append("&gt;")
            c == '"' -> append("&quot;")
            c == '\'' -> append("&#39;")
            c == '\n' || c == '\r' || c == '\t' -> append(' ')
            c.isISOControl() || c in '\u202a'..'\u202e' || c in '\u2066'..'\u2069' -> append('\ufffd')
            else -> append(c)
        }
    }

    private val STYLE = """
        :root { color-scheme: light dark; --text: #1c2024; --quiet: #5b6470; --line: #d5dae0; --back: #fff; --code: #f1f3f5; --narrowed: #0b6b3a; --full: #8a4b00; }
        @media (prefers-color-scheme: dark) { :root { --text: #e6e8eb; --quiet: #a0a8b2; --line: #3a4048; --back: #16191d; --code: #23282e; --narrowed: #6fd19b; --full: #f0b35e; } }
        body { margin: 0; background: var(--back); color: var(--text); font: 16px/1.5 system-ui, sans-serif; }
        main { max-width: 72rem; margin: 0 auto; padding: 1.5rem 1rem 4rem; }
        a { color: inherit; }
        h1 { font-size: 1.5rem; line-height: 1.25; }
        h2 { font-size: 1.3rem; margin: .25rem 0; }
        h3 { font-size: 1rem; margin: 1.5rem 0 .5rem; }
        code, small { overflow-wrap: anywhere; }
        code { background: var(--code); border-radius: 3px; padding: .1em .3em; font-size: .9em; }
        small, .task { color: var(--quiet); }
        .task { margin: 0; }
        .narrowed { color: var(--narrowed); }
        .full { color: var(--full); }
        section, footer { border-top: 1px solid var(--line); margin-top: 2rem; padding-top: 1.5rem; }
        .tasks { list-style: none; padding: 0; }
        dl { display: grid; grid-template-columns: max-content 1fr; gap: .25rem 1rem; }
        dt { color: var(--quiet); }
        dd { margin: 0; overflow-wrap: anywhere; }
        .wide { overflow-x: auto; }
        table { border-collapse: collapse; width: 100%; }
        th, td { border-bottom: 1px solid var(--line); padding: .4rem .75rem .4rem 0; text-align: left; vertical-align: top; }
        details { margin: .4rem 0; }
        summary { cursor: pointer; }
        ul { padding-left: 1.25rem; }
        @media (max-width: 40rem) { dl { grid-template-columns: 1fr; gap: 0; } dd { margin-bottom: .5rem; } }
    """.trimIndent()
}
