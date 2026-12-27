package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.change.GitOutput
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * `fullRunBranches`: on a listed branch a selecting run runs everything and records the map, so a
 * CI command can pass `-Pyoriwake.select` on every branch. Elsewhere nothing changes.
 */
class BranchPolicyFunctionalTest : FunctionalTestSupport() {

    private val bothTests = setOf("dev.sample.AlphaTest", "dev.sample.BetaTest")

    @Test
    fun `on a listed branch a selecting run runs everything and dates the map`(@TempDir dir: File) {
        captured(dir)
        changeBeta(dir)
        commit(dir, "change beta")

        val output = select(dir).output

        assertEquals(bothTests, ranTests(dir), output)
        assertEquals("full-run-branch", decisionNotes(dir)["refusal-kind"], output)
        assertEquals("full-run-branch", decisionNotes(dir)["declines"], output)
        assertContains(output, "on branch main")
        assertEquals(head(dir), stamp(dir), "the declined run did not date the map")
    }

    @Test
    fun `on a branch not listed the run narrows and names the branch`(@TempDir dir: File) {
        captured(dir)
        git(dir, "checkout", "-q", "-b", "feature/x")
        changeBeta(dir)
        commit(dir, "change beta")

        val output = select(dir).output

        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), output)
        assertFalse("refusal-kind" in decisionNotes(dir), output)
        assertContains(output, "on branch feature/x")
    }

    @Test
    fun `a detached HEAD a listed remote branch contains declines, also once that branch moved on`(@TempDir dir: File) {
        captured(dir)
        changeBeta(dir)
        commit(dir, "change beta")
        git(dir, "remote", "add", "origin", "../nowhere")
        git(dir, "update-ref", "refs/remotes/origin/main", "HEAD")
        git(dir, "checkout", "-q", "--detach")
        git(dir, "branch", "-D", "main")

        val atTip = select(dir).output

        assertEquals(bothTests, ranTests(dir), atTip)
        assertEquals("full-run-branch", decisionNotes(dir)["refusal-kind"], atTip)
        assertContains(atTip, "origin/main")

        File(dir, "later.txt").writeText("later")
        commit(dir, "later")
        git(dir, "update-ref", "refs/remotes/origin/main", "HEAD")
        git(dir, "checkout", "-q", "--detach", "HEAD~1")

        val behind = select(dir).output

        assertEquals("full-run-branch", decisionNotes(dir)["refusal-kind"], behind)
    }

    @Test
    fun `a detached pull request merge commit selects and says no listed branch contains it`(@TempDir dir: File) {
        captured(dir)
        git(dir, "remote", "add", "origin", "../nowhere")
        git(dir, "update-ref", "refs/remotes/origin/main", "HEAD")
        git(dir, "checkout", "-q", "--detach")
        changeBeta(dir)
        commit(dir, "merge feature into main")
        git(dir, "update-ref", "refs/remotes/pull/1/merge", "HEAD")

        val output = select(dir).output

        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), output)
        assertFalse("refusal-kind" in decisionNotes(dir), output)
        assertContains(output, "detached; no listed branch contains HEAD")
        assertFalse("git-unavailable" in output, output)
    }

    @Test
    fun `a star in an entry matches any characters`(@TempDir dir: File) {
        captured(dir, branches = "\"release/*\"")
        git(dir, "checkout", "-q", "-b", "release/1.2")
        changeBeta(dir)
        commit(dir, "change beta")

        val output = select(dir).output

        assertEquals(bothTests, ranTests(dir), output)
        assertEquals("full-run-branch", decisionNotes(dir)["refusal-kind"], output)
    }

    @Test
    fun `a merge queue's second entry selects the tests of both entries whatever base it is given`(@TempDir dir: File) {
        captured(dir, extra = unrelated)
        val recordedAt = head(dir)
        queuedSecondEntry(dir)
        assertEquals(head(dir), gitAnswer(dir, "merge-base", "HEAD", "@{upstream}"), "the default base is not HEAD itself")

        val unnamed = runner(dir, "test", "-Pyoriwake.select").build().output

        assertEquals(bothTests, ranTests(dir), unnamed)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], unnamed)
        assertContains(unnamed, "widened to cover a map captured at ${recordedAt.take(12)}")

        assertEquals(recordedAt, stamp(dir), "the first run dated the map, so the second would prove nothing")
        File(dir, "build/test-results").deleteRecursively()
        val target = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=origin/main").build().output

        assertEquals(bothTests, ranTests(dir), target)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], target)
    }

    @Test
    fun `a merge queue's branches are listed with a star`(@TempDir dir: File) {
        captured(dir, branches = "\"gh-readonly-queue/*\"", extra = unrelated)
        queuedSecondEntry(dir)

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=origin/main").build().output

        assertEquals(bothTests + "dev.sample.A0UnrelatedTest", ranTests(dir), output)
        assertEquals("full-run-branch", decisionNotes(dir)["refusal-kind"], output)
    }

    @Test
    fun `a branch git cannot read runs everything as undetermined, not as git unavailable`(@TempDir dir: File) {
        captured(dir)
        changeBeta(dir)
        commit(dir, "change beta")

        val output = select(dir, environment = failingBranch(dir)).output

        assertEquals(bothTests, ranTests(dir), output)
        assertEquals("decline-undetermined", decisionNotes(dir)["refusal-kind"], output)
        assertContains(output, "git rev-parse --symbolic-full-name HEAD")
        assertFalse("git-unavailable" in output, output)
    }

    @Test
    fun `an empty entry or a star alone fails the build naming the property`(@TempDir dir: File) {
        listOf("\"  \"", "\"*\"").forEachIndexed { i, entry ->
            val project = File(dir, "p$i").apply { mkdirs() }
            build(project, "build.gradle.kts" to buildWith(entry), oneClass, oneTest)

            val output = runner(project, "test").buildAndFail().output

            assertContains(output, "fullRunBranches")
        }
    }

    @Test
    fun `a marked commit on a listed branch is listed after the branch`(@TempDir dir: File) {
        captured(dir)
        changeBeta(dir)
        commit(dir, "change beta\n\nyoriwake: full")

        val output = select(dir).output

        assertEquals("full-run-branch", decisionNotes(dir)["refusal-kind"], output)
        assertEquals("full-run-branch,full-run-commit", decisionNotes(dir)["declines"], output)
    }

    @Test
    fun `on a listed branch isolated capture records with a JVM per test class`(@TempDir dir: File) {
        captured(dir)
        changeBeta(dir)
        commit(dir, "change beta")

        val output = select(dir, "-Pyoriwake.isolatedCapture").output

        assertEquals(bothTests, ranTests(dir), output)
        assertContains(output, "fresh test JVM per test class")
        assertEquals(head(dir), stamp(dir), output)
    }

    @Test
    fun `without -Pyoriwake_select a listed branch is an ordinary recording run`(@TempDir dir: File) {
        captured(dir)
        changeBeta(dir)
        commit(dir, "change beta")

        val output = runner(dir, "test").build().output

        assertFalse("full-run-branch" in output, output)
        assertFalse("on branch main" in output, output)
        assertEquals(head(dir), stamp(dir), output)
    }

    @Test
    fun `checking out a listed branch after a cached configuration declines`(@TempDir dir: File) {
        captured(dir)
        git(dir, "checkout", "-q", "-b", "feature/x")
        changeBeta(dir)
        commit(dir, "change beta")
        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir.also { select(it) }))

        git(dir, "checkout", "-q", "main")
        // The same sources as the cached run, so only what git answers can invalidate its entry.
        changeBeta(dir)
        val output = select(dir).output

        assertContains(output, "configuration cache cannot be reused because a build logic input of type 'GitOutput'")
        assertEquals("full-run-branch", decisionNotes(dir)["refusal-kind"], output)
    }

    @Test
    fun `explain names a listed branch, and the branch it detected where it would select`(@TempDir dir: File) {
        captured(dir)
        changeBeta(dir)
        commit(dir, "change beta")

        val onMain = runner(dir, "yoriwakeExplainTest", "-Pyoriwake.base=HEAD").build().output

        assertContains(onMain, "would run everything")
        assertContains(File(mapDir(dir), YoriwakePlugin.EXPLANATION_FILE).readText(), "\"full-run-branch\"")

        git(dir, "checkout", "-q", "-b", "feature/x")
        val onFeature = runner(dir, "yoriwakeExplainTest", "-Pyoriwake.base=HEAD~1").build().output

        assertContains(onFeature, "on branch feature/x")
        assertContains(
            File(mapDir(dir), YoriwakePlugin.EXPLANATION_FILE).readText(),
            "\"branch\": \"on branch feature/x\"",
        )
    }

    private fun buildWith(branches: String) =
        minimalBuild + System.lineSeparator() + "yoriwake { fullRunBranches.add($branches) }"

    /** A committed two-class sample on `main`, listing [branches], whose map was captured at HEAD. */
    private fun captured(dir: File, branches: String = "\"main\"", extra: List<Pair<String, String>> = emptyList()) {
        build(
            dir, "build.gradle.kts" to buildWith(branches),
            oneClass, oneTest, secondClass, secondTest, classOrderByName, *extra.toTypedArray(),
        )
        ignoreBuildOutputs(dir)
        git(dir, "init", "-q", "-b", "main")
        commit(dir, "base")
        runner(dir, "test").build()
    }

    /** Runs first by name, so neither Alpha nor Beta is loaded while it records. */
    private val unrelated = listOf(
        "src/main/java/dev/sample/Other.java" to
            "package dev.sample;\npublic class Other { public int one() { return 1; } }\n",
        "src/test/java/dev/sample/A0UnrelatedTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A0UnrelatedTest { @Test void runsFirst() { assertEquals(1, new Other().one()); } }
        """.trimIndent(),
    )

    /**
     * The checkout of a GitHub merge queue's second entry: its branch stacks a change to Beta on the
     * first entry's change to Alpha, on the main the map was captured on, and tracks its own remote ref.
     */
    private fun queuedSecondEntry(dir: File) {
        git(dir, "remote", "add", "origin", "../nowhere")
        git(dir, "update-ref", "refs/remotes/origin/main", "HEAD")
        git(dir, "checkout", "-q", "--detach")
        val alpha = File(dir, oneClass.first)
        alpha.writeText(alpha.readText().replace("n * 2", "n + n"))
        commit(dir, "first entry: change alpha")
        val queued = "gh-readonly-queue/main/pr-2-${head(dir)}"
        changeBeta(dir)
        commit(dir, "second entry: change beta")
        git(dir, "update-ref", "refs/remotes/origin/$queued", "HEAD")
        git(dir, "checkout", "-q", "-B", queued, "--track", "refs/remotes/origin/$queued")
        git(dir, "branch", "-D", "main")
    }

    private fun select(dir: File, vararg flags: String, environment: Map<String, String>? = null) =
        runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", *flags)
            .let { r -> environment?.let { r.withEnvironment(it) } ?: r }
            .build()

    private fun mapDir(dir: File) = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)

    private fun stamp(dir: File) = File(mapDir(dir), CoverageDecoder.CAPTURE_COMMIT_FILE).readText().trim()

    private fun head(dir: File): String = gitAnswer(dir, "rev-parse", "HEAD")

    private fun gitAnswer(dir: File, vararg args: String): String =
        ProcessBuilder("git", *args).directory(dir).start().inputStream.bufferedReader().readText().trim()

    /** A `git` first on PATH that cannot name the checked-out branch, and runs anything else as git. */
    private fun failingBranch(dir: File): Map<String, String> =
        withFirstOnPath(gitShim(File(dir.parentFile, "${dir.name}-bin"), failOn = listOf("--symbolic-full-name")))
}
