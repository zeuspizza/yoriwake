package io.github.zeuspizza.yoriwake.gradle.breaking

import io.github.zeuspizza.yoriwake.gradle.FunctionalTestSupport
import org.gradle.testkit.runner.TaskOutcome
import java.io.File

/**
 * An attempt to make selection skip a test that should have run, and what became of it.
 *
 * Each attempt records a map of its fixture, applies one change that breaks its target test, runs
 * a selecting build, and classifies the run. An attempt that could not have failed proves nothing,
 * so [attempt] proves the attempt before it classifies: the change must fail the target when every
 * test runs, the selecting run must have left something out or recorded why it could not, and a
 * run that held must have held on the verdict the attempt aimed at, not by another route.
 */
abstract class BreakAttempt : FunctionalTestSupport() {

    /**
     * Builds [sources] with [buildScript], commits them, records the map and checks that [target]
     * (a test class holding one test method) passes; applies [change] to the working tree, runs a
     * selecting build, then a build with yoriwake disabled to learn whether the change fails the
     * target at all, and classifies what the selecting build did.
     */
    protected fun attempt(
        dir: File,
        target: String,
        aim: Aim,
        sources: List<Pair<String, String>>,
        buildScript: String = minimalBuild,
        change: (File) -> Unit,
    ): Result {
        build(dir, "build.gradle.kts" to buildScript, *sources.toTypedArray())
        // The Kotlin plugin keeps its session state in `.kotlin/` beside the build, as Gradle does in
        // `.gradle/`; left untracked, it is a changed file of its own that forces the run.
        ignoreBuildOutputs(dir)
        File(dir, ".gitignore").appendText(System.lineSeparator() + ".kotlin/")
        git(dir, "init")
        commit(dir, "base")
        runner(dir, "test").build()
        val captured = ranTests(dir)
        check(passed(dir, target) == true) { "$target did not pass when the map was recorded; ran $captured" }
        // Selection keeps or skips each method, but a result file speaks for the whole class: a
        // skipped method would hide behind a sibling that ran and passed.
        val targetCases = Regex("<testcase ").findAll(File(dir, "build/test-results/test/TEST-$target.xml").readText())
            .count()
        check(targetCases == 1) {
            "$target ran $targetCases test cases; a target holds one test method, so a skipped one cannot hide behind a sibling that ran"
        }

        File(dir, "build/test-results").deleteRecursively()
        change(dir)
        check(gitStatus(dir).isNotBlank()) { "the change left the working tree as it was" }

        runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").run()
        val selected = ranTests(dir)
        val targetResult = passed(dir, target)
        val (notes, rows) = decisions(File(dir, ".gradle/yoriwake"), target)

        File(dir, "build/test-results").deleteRecursively()
        runner(dir, "test", "--rerun", "-Pyoriwake.disabled").run()
        val failsUnderFullRun = passed(dir, target) == false

        return classify(
            Observed(
                targetFailsUnderFullRun = failsUnderFullRun,
                targetRan = targetResult != null,
                targetFailed = targetResult == false,
                leftOut = captured - selected,
                forcedKinds = forcedKinds(notes),
                targetRows = rows,
            ),
            aim,
        )
    }

    /** What one build of [settledAttempt] is run with, and what is done to the project before it. */
    protected class Run(
        val arguments: List<String> = emptyList(),
        val environment: Map<String, String> = emptyMap(),
        val prepare: (File) -> Unit = {},
    )

    /**
     * As [attempt], for a selecting build that follows another one over the same change: records the
     * map as [recorded], applies [change], runs a selecting build as [settled], which must pass and
     * leave something out, then one as [moved], and a full build as [moved] with yoriwake disabled.
     * Nothing git reports differs between the two selecting builds, so Gradle may find the second up to
     * date, or answered by its build cache: the target did not run then.
     */
    protected fun settledAttempt(
        dir: File,
        target: String,
        aim: Aim,
        sources: List<Pair<String, String>>,
        buildScript: String,
        recorded: Run,
        settled: Run,
        moved: Run,
        change: (File) -> Unit,
    ): Result {
        fun started(run: Run, vararg arguments: String) = runner(dir, *arguments, *run.arguments.toTypedArray())
            .withEnvironment(System.getenv() + run.environment)
        build(dir, "build.gradle.kts" to buildScript, *sources.toTypedArray())
        committed(dir)
        recorded.prepare(dir)
        started(recorded, "test").build()
        val captured = ranTests(dir)
        check(passed(dir, target) == true) { "$target did not pass when the map was recorded; ran $captured" }

        change(dir)
        settled.prepare(dir)
        started(settled, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build()
        val narrowed = ranTests(dir)
        check((captured - narrowed).isNotEmpty()) { "the first selecting run left nothing out" }

        moved.prepare(dir)
        val outcome = started(moved, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").run().task(":test")?.outcome
        val executed = outcome == TaskOutcome.SUCCESS || outcome == TaskOutcome.FAILED
        val selected = if (executed) ranTests(dir) else emptySet()
        val targetResult = if (executed) passed(dir, target) else null
        val (notes, rows) = if (executed) decisions(File(dir, ".gradle/yoriwake"), target) else emptyList<Map<String, String>>() to emptyList()

        started(moved, "test", "--rerun", "-Pyoriwake.disabled").run()
        val result = classify(
            Observed(
                targetFailsUnderFullRun = passed(dir, target) == false,
                targetRan = targetResult != null,
                targetFailed = targetResult == false,
                leftOut = captured - selected,
                forcedKinds = forcedKinds(notes),
                targetRows = rows,
            ),
            aim,
        )
        return Result(result.outcome, "the second selecting run's test task was $outcome: ${result.why}")
    }

    /** Whether [testClass] passed (true), failed (false), or did not run (null), from its result file. */
    private fun passed(dir: File, testClass: String): Boolean? = passedIn(File(dir, "build/test-results/test/TEST-$testClass.xml"))

    private fun gitStatus(dir: File): String =
        ProcessBuilder("git", "status", "--porcelain").directory(dir).redirectErrorStream(true).start()
            .let { process -> process.inputStream.bufferedReader().readText().also { process.waitFor() } }
}
