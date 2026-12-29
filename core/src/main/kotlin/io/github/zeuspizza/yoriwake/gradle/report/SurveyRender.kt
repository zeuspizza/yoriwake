package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.SettingNames
import java.io.Writer

/** [Survey] as Markdown and JSON. Every list stands under what it is measured from and what it cannot see. */
internal object SurveyRender {
    fun markdown(asked: MapReport, map: RecordedMap, survey: Survey): String = buildString {
        append("# Test suite survey of ${Markdown.code(asked.task)}\n\n")
        map.headerLines().forEach { append("- $it\n") }
        append("- Coverage is per class: a nested, inner or lambda class counts as the class it is in. Test classes are not listed as covered.\n")
        if (!survey.testClassesKnown) {
            append("- The test classes are not compiled here, so helper classes beside the tests may be listed as covered.\n")
        }
        append("- Durations are recorded per test, under capture instrumentation. A test's invocations are added up.\n")
        if (survey.outsideTestsOnly > 0) {
            append(
                "- Classes that ran only where no test class could be named, as a test JVM started or between tests, and are in no list: " +
                    "${survey.outsideTestsOnly}.\n",
            )
        }
        if (survey.eithers > 0) {
            append(
                "- Classes that ran between two test classes, as the set-up of one or the other, so are called neither shared nor one test's: " +
                    "${survey.eithers}.\n",
            )
        }

        section(
            "Tests with no class of their own",
            "Every class these tests ran, another test or another test class's set-up ran too. That says nothing about their worth: a test has its own " +
                "assertions and inputs, runs its own lines and branches within a shared class, and may be the only one of a behaviour. " +
                "\"Fewest\" is how many tests, and set-ups of other test classes, ran the least shared of its classes.",
        )
        list(survey.shared, "No test whose coverage is known has all its classes shared.") {
            Markdown.table(listOf("Test", "Classes", "Fewest"), it, asked.top) { row ->
                listOf(Markdown.code(row.test), "${row.classes}", "${row.fewest}")
            }
        }
        if (survey.testClassesOnly > 0) append("\nTests that ran test classes only, so have none to share: ${survey.testClassesOnly}.\n")

        section(
            "Tests with no coverage recorded",
            "The map cannot tell what these tests depend on, so every selecting run runs them. Usual causes: code outside the " +
                "recorded packages, a child process, a class loader of the test framework's own, work on another thread after the test " +
                "ended, an empty test. One with no duration was usually disabled or skipped.",
        )
        list(survey.uncovered, "Every test's coverage was recorded.") {
            Markdown.table(listOf("Test", "Recorded", "Records without coverage"), it, asked.top) { row ->
                val nanos = if (row.nanos == null && row.skipped) "skipped" else Markdown.seconds(row.nanos)
                listOf(Markdown.code(row.test), nanos, "${row.records} of ${row.of}")
            }
        }

        section(
            "Slowest tests behind each class",
            "For each class two or more tests ran: what a change to it waits for. The time is the whole test's, not what it spent in the class.",
        )
        list(survey.slowest, "No class was run by two timed tests.") {
            Markdown.table(listOf("Class", "Tests", "Slowest", "Fastest"), it, asked.top) { row ->
                listOf(Markdown.code(row.className), "${row.tests}", row.slowest.joinToString("<br>", transform = ::timed), timed(row.fastest))
            }
        }

        val order = "What runs once per test JVM, such as a static initializer, is credited to the test that came first, so another test of " +
            "that JVM may rely on the class without showing here. " + if (map.mode == AgentContract.MODE_ISOLATED) {
            "In this recording that is a test of the same test class. "
        } else {
            "Test classes shared test JVMs in this recording; one with `${asked.flag}${SettingNames.ISOLATED_CAPTURE}` gives each its own. "
        }
        val unknown = if (survey.uncovered.isEmpty()) "" else {
            " The tests with no coverage recorded (${survey.uncovered.size}) may run any of them too."
        }
        section(
            "Classes one test ran",
            "As far as this task's recording shows, one test, with its class's set-up, would catch a regression in each of these. " + order +
                "`$FIRST` marks a class first loaded or read while that test ran, where the coverage may be such once-only work; " +
                "`$OUTSIDE` one that also ran where no test class could be named." + unknown,
        )
        list(survey.single, "No class was run by one test alone.") {
            Markdown.table(listOf("Class", "Run by", "Recorded", "Note"), it, asked.top) { row ->
                listOf(
                    Markdown.code(row.className), if (row.setup) "set-up of ${Markdown.code(row.coverer)}" else Markdown.code(row.coverer),
                    if (row.setup) "not timed" else Markdown.seconds(row.nanos), listOfNotNull(FIRST.takeIf { row.firstInItsJvm }, OUTSIDE.takeIf { row.outsideTests }).joinToString(", ") { "`$it`" },
                )
            }
        }

        section(
            "Classes only slow tests ran",
            survey.slowNanos?.let {
                "Slow is longer than ${Markdown.seconds(it)} here, which at least nine tenths of this suite's timed tests are not. No quicker test is " +
                    "recorded as running these classes; a set-up counts as every test of its class." + unknown
            } ?: "Fewer than ${Survey.FEWEST_TIMED} tests have a duration, too few to say which are slow.",
        )
        survey.slowOnly?.let { rows ->
            list(rows, "Every class that can be judged has a quicker test.") {
                Markdown.table(listOf("Class", "Tests", "Fastest"), it, asked.top) { row ->
                    listOf(Markdown.code(row.className), "${row.tests}", timed(row.fastest))
                }
            }
            if (survey.slowUnjudged > 0) {
                append("\nClasses left out, as the duration of a test that runs them is not known: ${survey.slowUnjudged}.\n")
            }
        }
    }

    fun json(asked: MapReport, map: RecordedMap, survey: Survey, out: Writer) = JsonReport(out).run {
        head(asked, map)
        field("testClassesKnown", "${survey.testClassesKnown}")
        field("classesOutsideTestsOnly", "${survey.outsideTestsOnly}")
        field("classesBetweenTestClasses", "${survey.eithers}")
        rows("testsWithNoClassOfTheirOwn", survey.shared) {
            listOf("test" to Json.string(it.test), "classes" to "${it.classes}", "fewest" to "${it.fewest}")
        }
        field("testsOfTestClassesOnly", "${survey.testClassesOnly}")
        rows("testsWithNoCoverage", survey.uncovered) {
            listOf(
                "test" to Json.string(it.test), "nanos" to "${it.nanos}", "recordsWithoutCoverage" to "${it.records}",
                "records" to "${it.of}", "skipped" to "${it.skipped}",
            )
        }
        rows("slowestTestsPerClass", survey.slowest) { row ->
            listOf(
                "class" to Json.string(row.className), "tests" to "${row.tests}",
                "slowest" to row.slowest.joinToString(", ", "[", "]", transform = ::timedJson), "fastest" to timedJson(row.fastest),
            )
        }
        rows("classesOfOneTest", survey.single) {
            listOf(
                "class" to Json.string(it.className), "by" to Json.string(it.coverer), "setup" to "${it.setup}",
                "nanos" to "${it.nanos}", "firstInItsJvm" to "${it.firstInItsJvm}", "outsideTests" to "${it.outsideTests}",
            )
        }
        field("slowAboveNanos", "${survey.slowNanos}")
        field("slowNotJudged", "${survey.slowUnjudged}")
        if (survey.slowOnly == null) field("classesOfSlowTestsOnly", "null")
        else rows("classesOfSlowTestsOnly", survey.slowOnly) {
            listOf("class" to Json.string(it.className), "tests" to "${it.tests}", "fastest" to timedJson(it.fastest))
        }
        end()
    }

    private const val FIRST = "first-in-its-jvm"
    private const val OUTSIDE = "also-outside-tests"

    private fun timed(test: Survey.Timed) = "${Markdown.code(test.test)} ${Markdown.seconds(test.nanos)}"

    private fun timedJson(test: Survey.Timed) = "{ \"test\": ${Json.string(test.test)}, \"nanos\": ${test.nanos} }"
}

internal fun StringBuilder.section(title: String, measured: String) {
    append("\n## $title\n\n$measured\n\n")
}

internal fun <T> StringBuilder.list(rows: List<T>, none: String, table: (List<T>) -> String) {
    append(if (rows.isEmpty()) "$none\n" else table(rows))
}
