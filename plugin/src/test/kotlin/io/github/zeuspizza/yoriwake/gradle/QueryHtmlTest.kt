package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.select.QueryAnswer
import io.github.zeuspizza.yoriwake.agent.select.Rule
import io.github.zeuspizza.yoriwake.agent.select.Verdict
import io.github.zeuspizza.yoriwake.gradle.report.Json
import io.github.zeuspizza.yoriwake.gradle.report.QueryHtml
import io.github.zeuspizza.yoriwake.gradle.report.QueryReport
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * The query's page. A reader trusts what stands at its top, so each test here holds a page against
 * the one reading that would hide a failure: a list of tests where every test runs.
 */
class QueryHtmlTest {

    private fun test(name: String, method: String = "m()") =
        QueryAnswer.Test("[engine:junit-jupiter]/[class:$name]/[method:$method]", name, Verdict.REACHES_CHANGE, "reaches-change,not-known-to-pass")

    private fun answer(
        fullRun: Boolean = false, tests: List<QueryAnswer.Test> = emptyList(), selectable: Boolean = true, mode: String = "safe", limit: Int? = null,
        inputs: QueryReport.Inputs = QueryReport.Inputs(), alsoRuns: QueryReport.AlsoRuns = QueryReport.AlsoRuns(), unmappable: List<String> = emptyList(),
        reason: String? = null,
    ) = QueryReport.Answer(
        task = ":test", pluginVersion = "1.0.0", runCommand = "./gradlew :test -Pyoriwake.select", base = "main", mapCommit = "c".repeat(40), mode = mode,
        selectable = selectable, fullRun = fullRun, fullRunKind = "unmappable-paths".takeIf { fullRun }, reason = reason, inputs = inputs,
        changedClasses = 2, unmappablePathsSample = unmappable, known = 9, tests = tests, alsoRuns = alsoRuns, limit = limit,
    )

    private fun page(vararg sections: QueryHtml.Section, project: String = ":", without: List<Pair<String, String>> = emptyList()) =
        QueryHtml.page(project, "1.0.0", "a".repeat(40), Instant.EPOCH, sections.toList(), without)

    private fun heading(section: QueryHtml.Section) = Regex("<h[1-6]>(.*?)</h[1-6]>").find(section.html)!!.groupValues[1].replace(Regex("<[^>]+>"), "")

    @Test
    fun `each section says first whether the run is narrowed, and so does the page's top`() {
        val narrowed = QueryHtml.section(answer(tests = listOf(test("a.T"))))
        val full = QueryHtml.section(answer(fullRun = true, reason = "a build file changed"))
        val declined = QueryHtml.section(answer(fullRun = true, selectable = false, reason = "no agent"))

        assertEquals("Narrowed: 1 of 9 known tests", heading(narrowed))
        assertEquals("Full run: every test runs", heading(full))
        assertEquals("Declined: every test runs", heading(declined))
        assertContains(full.html, "a build file changed")
        val top = page(narrowed, full, declined).substringBefore("<section")
        listOf(narrowed, full, declined).forEach { assertContains(top, it.outcome) }
    }

    @Test
    fun `a run that leaves out more than the safe rule says so in its first words`() {
        val tests = listOf(test("a.T"))

        assertEquals("Narrowed: 1 of 9 known tests, in optimistic mode", heading(QueryHtml.section(answer(tests = tests, mode = "optimistic"))))
        assertEquals("Narrowed: 1 of 9 known tests, then filtered", heading(QueryHtml.section(answer(tests = tests), filter = "--tests a.T")))
        assertEquals("Narrowed: 1 of 9 known tests, in optimistic mode, then filtered", heading(QueryHtml.section(answer(tests = tests, mode = "optimistic"), filter = "-Dtest=T")))
        assertFalse("no other" in QueryHtml.section(answer(tests = tests), filter = "-Dtest=T").html)
        assertEquals("Full run, then filtered", heading(QueryHtml.section(answer(fullRun = true), filter = "--tests a.T")))
    }

    @Test
    fun `a full run lists no test, whatever its answer holds`() {
        val classes = listOf(QueryHtml.ChangedClass("a.B", listOf("src/a/B.java"), QueryHtml.State.RUNS_EVERYTHING, forces = "a resource names it"))
        for (selectable in listOf(true, false)) {
            val html = QueryHtml.section(answer(fullRun = true, selectable = selectable, tests = listOf(test("a.HiddenTest"))), classes = classes).html

            assertFalse(QueryHtml.TESTS_HEADING in html, html)
            assertFalse("HiddenTest" in html, html)
            assertFalse("Also runs" in html, html)
            assertContains(html, "this class is a reason, as a resource names it")
        }
    }

    @Test
    fun `a section names what it was compared with and the map's commit, and the page its moment`() {
        val section = QueryHtml.section(answer()) { "b".repeat(40).takeIf { _ -> it == "main" } }

        assertContains(QueryHtml.section(answer()) { "main" }.html, "<dt>Compared with</dt><dd><code>main</code></dd>")
        assertContains(section.html, "<code>main</code> (<code>${"b".repeat(40)}</code>)")
        assertContains(section.html, "<dt>Map recorded at</dt><dd><code>${"c".repeat(40)}</code></dd>")
        assertContains(page(section), "a snapshot of 1970-01-01T00:00:00Z, with <code>HEAD</code> at <code>${"a".repeat(40)}</code>")
    }

    @Test
    fun `nothing the build or a test names reaches the page as markup`() {
        val evil = "<script>alert(1)</script>\"'&`"
        val section = QueryHtml.section(
            answer(
                tests = listOf(test("a.T$evil", evil)), unmappable = listOf(evil), reason = evil,
                inputs = QueryReport.Inputs(files = listOf(evil), unresolved = listOf(evil), unedited = listOf(evil)),
                alsoRuns = QueryReport.AlsoRuns(listOf(evil), listOf(evil), listOf(evil), listOf(evil), evil, listOf(evil)),
            ),
            classes = listOf(QueryHtml.ChangedClass(evil, listOf(evil), QueryHtml.State.REACHED, evil, listOf(evil))),
        )
        val html = page(section, project = evil, without = listOf(evil to QueryHtml.NOT_ASKED))

        assertFalse("<script" in html, html)
        assertFalse("\"'" in html, html)
        assertContains(html, "&lt;script&gt;alert(1)&lt;/script&gt;&quot;&#39;&amp;`")
        // Nothing is loaded from elsewhere, and nothing could be.
        assertFalse(Regex("(?:src|href)=\"(?!#)").containsMatchIn(html), html)
        assertContains(html, "default-src 'none'")
    }

    @Test
    fun `a character that would reorder or cut the text around it is shown as a replacement`() {
        assertEquals("a\ufffdb\ufffdc d", QueryHtml.escape("a\u202eb\u0000c\nd"))
    }

    @Test
    fun `the page says what query json says`() {
        val asked = answer(
            tests = (1..3).map { test("a.T$it") }, limit = 2,
            inputs = QueryReport.Inputs(classes = listOf("a.Nope"), unresolved = listOf("a.Nope")),
            alsoRuns = QueryReport.AlsoRuns(notInMapClasses = listOf("a.NewTest"), changedTestClasses = listOf("a.T1"), tags = listOf("yoriwake-always-run")),
            unmappable = listOf("build.gradle.kts"),
        )
        for (answer in listOf(asked, answer(fullRun = true, reason = "why not"), answer(fullRun = true, selectable = false, reason = "declined"))) {
            val html = QueryHtml.section(answer, classes = emptyList()).html
            val json = Json.parse(answer.toJson()) as Map<*, *>

            fun strings(value: Any?): List<String> = when (value) {
                is Map<*, *> -> value.values.flatMap(::strings)
                is List<*> -> value.flatMap(::strings)
                is String -> listOf(value)
                else -> emptyList()
            }
            // `task` is the page's own line; the rest tell the outcome in the heading's words.
            val shown = json - setOf("task", "pluginVersion", "status", "run", "complete")
            strings(shown).forEach { assertContains(html, QueryHtml.escape(it)) }
            assertContains(html, QueryHtml.escape((json["status"] as Map<*, *>)["statement"] as String))
            assertEquals(json["tests"] != null, QueryHtml.TESTS_HEADING in html)
            assertContains(html, "Changed classes: ${(json["changedClasses"] as Double).toInt()}")
            if (json["tests"] == null) continue
            assertContains(html, "Selected tests: ${(json["selected"] as Double).toInt()}")
            assertFalse("a.T3" in html, "a test beyond the limit is listed")
            assertContains(html, "The list is cut at 2 of 3 tests.")
        }
    }

    @Test
    fun `a class names a bounded number of its tests and says how many more there are`() {
        val tests = (1..QueryHtml.TESTS_PER_CLASS + 7).map { "id-$it-" }
        val html = QueryHtml.section(answer(), classes = listOf(QueryHtml.ChangedClass("a.B", listOf("B.java"), QueryHtml.State.REACHED, tests = tests))).html

        assertContains(html, "${tests.size} selected tests")
        assertEquals(QueryHtml.TESTS_PER_CLASS, Regex("id-\\d+-").findAll(html).count())
        assertContains(html, "and 7 more")
    }

    /** The state of each class of a narrowed run whose tests are run by [rules], and that ran `a.Ran` and `a.Copier`. */
    private fun states(rules: String) = QueryHtml.narrowed(
        listOf("Ran", "OwnTest", "Lines", "Inline", "Lonely", "Other").associate { "a.$it" to listOf("src/a/$it.java") },
        listOf(QueryAnswer.Test("id", "a.T", Verdict.REACHES_CHANGE, rules)), { listOf("a.Ran", "a.Copier") },
        own = setOf("a.OwnTest"), untested = setOf("a.Lonely"), linesOnly = setOf("a.Lines"), inlined = setOf("a.Inline"),
    ).associate { it.name to it.state.token }

    @Test
    fun `each changed class of a narrowed run has the state the decision gives it`() {
        assertEquals(
            mapOf(
                "a.Copier" to "reached", "a.Inline" to "inlined", "a.Lines" to "line-only", "a.Lonely" to "untested",
                "a.Other" to "not-covered", "a.OwnTest" to "test-output", "a.Ran" to "reached",
            ),
            states("reaches-change"),
        )
    }

    @Test
    fun `only a test class whose own tests run is said to run them`() {
        fun state(rules: String, linesOnly: Set<String> = emptySet()) = QueryHtml.narrowed(
            mapOf("a.T" to listOf("T.java")), listOf(QueryAnswer.Test("id", "a.T\$Nested", Verdict.REACHES_CHANGE, rules)), { emptyList() },
            own = setOf("a.T"), untested = emptySet(), linesOnly = linesOnly, inlined = emptySet(),
        ).single().state.token

        assertEquals("own-test-class", state("own-class-changed"))
        assertEquals("test-output", state("reaches-change"), "a helper, or a class no test of which is selected for it")
        assertEquals("line-only", state("not-known-to-pass", linesOnly = setOf("a.T")))
    }

    @Test
    fun `a class no coverage holds is not called untested where a test runs for sharing a JVM`() {
        assertEquals("not-covered", states("reaches-change,shares-jvm-changed-class")["a.Lonely"])
    }

    @Test
    fun `an answer settled before the change was looked at counts no class`() {
        val html = QueryHtml.section(answer(fullRun = true), classes = null).html

        assertContains(html, "Not worked out")
        assertFalse("Changed classes: " in html, html)
    }

    @Test
    fun `every rule a test can be run by is explained`() {
        val tests = Rule.entries.map { QueryAnswer.Test("[engine:e]/[class:a.T]/[method:${it.name}()]", "a.T", Verdict.REACHES_CHANGE, it.token()) }
        val html = QueryHtml.section(answer(tests = tests)).html

        Rule.entries.forEach { assertContains(html, "<dt><code>${it.token()}</code></dt>") }
    }

    @Test
    fun `a task without an answer reads as every test running`() {
        val section = QueryHtml.Section.notAnswered(":test")

        assertFalse(section.narrowed)
        assertContains(heading(section), "Not answered: take it that every test runs")
        assertContains(page(section), section.html)
    }

    @Test
    fun `a task the caller left out is named as not asked about`() {
        assertContains(page(QueryHtml.section(answer()), without = listOf(":integrationTest" to QueryHtml.NOT_ASKED)), "<code>:integrationTest</code> not asked about")
    }
}
