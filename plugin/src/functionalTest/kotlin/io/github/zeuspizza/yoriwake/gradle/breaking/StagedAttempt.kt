package io.github.zeuspizza.yoriwake.gradle.breaking

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import java.io.File

/**
 * Attempts whose builds do not follow [attempt]'s order: a map that comes from another worktree, a change
 * git was told to hide, two edits before a commit, a recording of a kind of its own. Each prepares its
 * project itself, records with [recorded] and lets [judged] prove and classify it as [attempt] does.
 */
abstract class StagedAttempt : BreakAttempt() {

    protected fun source(path: String, body: String) = path to body.trimIndent()

    protected val codec = source(
        "src/main/java/dev/sample/Codec.java",
        """
        package dev.sample;
        public class Codec { public String encode(String s) { return new StringBuilder(s).reverse().toString(); } }
        """,
    )

    protected val other = source(
        "src/main/java/dev/sample/Other.java",
        "package dev.sample;\npublic class Other { public int one() { return 1; } }",
    )

    protected fun test(name: String, body: String) = source(
        "src/test/java/dev/sample/$name.java",
        "package dev.sample;\nimport java.nio.file.*;\nimport org.junit.jupiter.api.*;\nimport static org.junit.jupiter.api.Assertions.*;\n" +
            "class $name { $body }",
    )

    /** Runs first and reaches no change: what a narrowed run leaves out. */
    protected val first = test("A0UnrelatedTest", "@Test void runsFirst() { assertEquals(1, new Other().one()); }")

    protected val codecTest = test("A9CodecTest", "@Test void reverses() { assertEquals(\"cba\", new Codec().encode(\"abc\")); }")

    protected val sample = listOf(codec, other, first, codecTest, classOrderByName)

    /** `A1LimitTest` passes while the number [text] reads is at most ten, so one edit can keep it and the next break it. */
    protected fun limitTest(text: String) =
        test("A1LimitTest", "@Test void atMostTen() throws Exception { assertTrue(Integer.parseInt(($text).trim()) <= 10); }")

    /** A class that keeps what an earlier test encoded, the test that fills it, and the test that reads it and never meets [codec]. */
    protected val keptEncoding = listOf(
        source("src/main/java/dev/sample/Kept.java", "package dev.sample;\npublic class Kept { public static String last = \"\"; public String last() { return last; } }"),
        test("A1FillsTest", "@Test void fills() { Kept.last = new Codec().encode(\"abc\"); }"),
        test("A2KeptTest", "@Test void isKept() { assertEquals(\"cba\", new Kept().last()); }"),
    )

    protected fun breakCodec(dir: File) = File(dir, codec.first).run { writeText(readText().replace("reverse()", "reverse().append(\"!\")")) }

    protected fun testTask(lines: String, dependencies: String = "") = minimalBuild
        .replace("tasks.test { useJUnitPlatform() }", "tasks.test {\n    useJUnitPlatform()\n    $lines\n}")
        .let { if (dependencies.isEmpty()) it else it.replace("testRuntimeOnly(", "$dependencies\n    testRuntimeOnly(") }

    /** Records the map of [dir] with [arguments]; the classes that ran. */
    protected fun recorded(dir: File, target: String, vararg arguments: String, gradle: (Array<out String>) -> GradleRunner = { runner(dir, *it) }): Set<String> {
        gradle(arrayOf("test", *arguments)).build()
        check(result(dir, target) == true) { "$target did not pass when the map was recorded; ran ${ranTests(dir)}" }
        val cases = Regex("<testcase ").findAll(File(dir, "build/test-results/test/TEST-$target.xml").readText()).count()
        check(cases == 1) { "$target ran $cases test cases; a target holds one test method" }
        return ranTests(dir)
    }

    protected fun selecting(dir: File, vararg arguments: String, gradle: (Array<out String>) -> GradleRunner = { runner(dir, *it) }): BuildResult =
        gradle(arrayOf("test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", *arguments)).run()

    /**
     * Runs a selecting build in [dir] as it is, then every test with yoriwake disabled, and classifies the first.
     * A test task Gradle found up to date ran nothing.
     */
    protected fun judged(
        dir: File, target: String, aim: Aim, captured: Set<String>, vararg arguments: String,
        gradle: (Array<out String>) -> GradleRunner = { runner(dir, *it) },
    ): Result {
        val run = selecting(dir, *arguments, gradle = gradle)
        val outcome = run.task(":test")?.outcome
        check(outcome != null) { "the selecting run had no test task: ${run.output}" }
        val executed = outcome == TaskOutcome.SUCCESS || outcome == TaskOutcome.FAILED
        val selected = if (executed) ranTests(dir) else emptySet()
        val targetResult = if (executed) result(dir, target) else null
        val (notes, rows) = if (executed) decisions(File(dir, ".gradle/yoriwake"), target) else emptyList<Map<String, String>>() to emptyList()

        gradle(arrayOf("test", "--rerun", "-Pyoriwake.disabled")).run()
        val judged = classify(
            Observed(
                targetFailsUnderFullRun = result(dir, target) == false,
                targetRan = targetResult != null,
                targetFailed = targetResult == false,
                leftOut = captured - selected,
                forcedKinds = forcedKinds(notes),
                targetRows = rows,
            ),
            aim,
        )
        return Result(judged.outcome, "the selecting run's test task was $outcome: ${judged.why}")
    }

    /** Whether [testClass] passed (true), failed (false), or did not run (null). */
    protected fun result(dir: File, testClass: String): Boolean? = passedIn(File(dir, "build/test-results/test/TEST-$testClass.xml"))

    /** What git prints for [arguments] in [dir]. */
    protected fun gitSays(dir: File, vararg arguments: String): String {
        val process = ProcessBuilder("git", "-c", "user.email=t@example.com", "-c", "user.name=t", *arguments)
            .directory(dir).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed: $output" }
        return output.trim()
    }
}
