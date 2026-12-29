package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import java.io.Writer

/** [Rank] as Markdown and JSON. */
internal object RankRender {

    fun markdown(asked: MapReport, map: RecordedMap, rank: Rank): String = buildString {
        append("# Slowest and failed tests of ${Markdown.code(asked.task)}\n\n")
        append(
            "- Durations are per test, inside the instrumented test JVM. They leave out set-up of the test class, JVM start and " +
                "test discovery, and rank tests against each other; they are not what the suite takes, nor what a faster test would save.\n",
        )
        map.headerLines().forEach { append("- $it\n") }
        append("- A map restored from a cache may have been recorded on another machine.\n")
        if (map.mode != AgentContract.MODE_SHARED) {
            append("- The first test of a class with a JVM of its own carries that JVM's warm-up.\n")
        }
        rank.jvmSeconds?.let { seconds ->
            append(
                "- The recorded durations add up to ${Markdown.seconds(rank.recordedNanos)}; the test JVMs that ran " +
                    "the tests took ${Markdown.seconds((seconds * 1e9).toLong())} together, their start included.\n",
            )
        }
        if (rank.testsWithoutDuration > 0) append("- Tests with no duration recorded, which are not ranked: ${rank.testsWithoutDuration}.\n")

        section("Slowest tests", "Each invocation of a parameterized test stands for itself, but for a Spock feature's, which its own time holds.")
        list(rank.tests, "No test has a duration recorded.") {
            Markdown.table(listOf("Test", "Recorded", "Outcome"), it, asked.top) { row ->
                listOf(Markdown.code(row.name), Markdown.seconds(row.nanos), row.outcome)
            }
        }

        section("Slowest test classes", "The durations of a class's tests added up, over every test JVM that ran them.")
        list(rank.classes, "No test has a duration recorded.") {
            Markdown.table(listOf("Test class", "Recorded", "Tests"), it, asked.top) { row ->
                val tests = if (row.timed == row.tests) "${row.tests}" else "${row.tests}, ${row.tests - row.timed} without a duration"
                listOf(Markdown.code(row.name), Markdown.seconds(row.nanos), tests)
            }
        }

        val run = rank.lastRun
        section(
            "Tests that failed",
            "In the last run, or as the map holds them: a failure stands there until a recording sees the test pass. yoriwake keeps " +
                "no history of outcomes, so how often a test failed is not known, and the order does not say it.",
        )
        when {
            run.unknown != null -> append("What failed in the last run is not known: ${run.unknown}.\n\n")
            !run.complete -> append("The last run's list may lack a failure; `last-run.json` says why.\n\n")
        }
        val at = run.commit?.let { " at commit `${it.take(RecordedMap.COMMIT_LENGTH)}`" }.orEmpty()
        list(rank.failed, if (run.unknown != null) "The map holds no failed or flaky test." else "None is listed by the last run$at, nor held by the map.") {
            Markdown.table(listOf("Test", "Last run$at", "In the map"), it, asked.top) { row ->
                val last = row.lastRun ?: if (run.unknown != null) "not known" else "not listed"
                listOf(Markdown.code(row.name), last, row.recorded ?: "not in the map")
            }
        }
    }

    fun json(asked: MapReport, map: RecordedMap, rank: Rank, out: Writer) = JsonReport(out).run {
        head(asked, map)
        field("recordedNanos", "${rank.recordedNanos}")
        field("testJvmSeconds", "${rank.jvmSeconds}")
        field("testsWithoutDuration", "${rank.testsWithoutDuration}")
        rows("slowestTests", rank.tests) {
            listOf("test" to Json.string(it.name), "nanos" to "${it.nanos}", "outcome" to Json.string(it.outcome))
        }
        rows("slowestTestClasses", rank.classes) {
            listOf("class" to Json.string(it.name), "nanos" to "${it.nanos}", "tests" to "${it.tests}", "timed" to "${it.timed}")
        }
        rank.lastRun.run {
            field(
                "lastRun",
                "{ \"known\": ${unknown == null}, \"commit\": ${Json.string(commit)}, \"complete\": $complete, \"unknown\": ${Json.string(unknown)} }",
            )
        }
        rows("failedTests", rank.failed) {
            listOf("test" to Json.string(it.name), "lastRun" to Json.string(it.lastRun), "recorded" to Json.string(it.recorded))
        }
        end()
    }
}
