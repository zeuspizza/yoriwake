package io.github.zeuspizza.yoriwake.gradle

import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The replay: a walk over a repository's own last commits through the init script, each commit
 * judged against a full run of its suite in a worktree, with the user's checkout left as it was.
 */
class ReplayFunctionalTest : FunctionalTestSupport() {

    /** A JVM build with JUnit 5 tests and no yoriwake or JaCoCo of its own. */
    private val plainBuild = minimalBuild
        .replace("    jacoco\n", "")
        .replace("    id(\"io.github.zeuspizza.yoriwake\")\n", "")

    private val alpha = "src/main/java/dev/sample/Alpha.java"
    private val beta = "src/main/java/dev/sample/Beta.java"

    /** A repository with this checkout's Gradle wrapper, so every replayed commit runs its own wrapper. */
    private fun repository(dir: File): File {
        val repo = File(dir, "repo").apply { mkdirs() }
        build(repo, "build.gradle.kts" to plainBuild, oneClass, oneTest, secondClass, secondTest)
        val root = File("..").absoluteFile
        listOf("gradlew", "gradlew.bat", "gradle/wrapper/gradle-wrapper.jar", "gradle/wrapper/gradle-wrapper.properties").forEach {
            File(root, it).copyTo(File(repo, it))
        }
        File(repo, "gradlew").setExecutable(true)
        committed(repo)
        return repo
    }

    private fun edit(repo: File, path: String, content: String, message: String) {
        File(repo, path).writeText(content)
        commit(repo, message)
    }

    private fun head(repo: File): String =
        ProcessBuilder("git", "rev-parse", "HEAD").directory(repo).start().inputStream.bufferedReader().readText().trim()

    private fun output(repo: File, vararg args: String): String =
        ProcessBuilder("git", *args).directory(repo).redirectErrorStream(true).start().inputStream.bufferedReader().readText()

    private val localRepository = requireNotNull(System.getProperty("yoriwake.localRepository")) {
        "yoriwake.localRepository is not set; run through the functionalTest task"
    }
    private val version = requireNotNull(System.getProperty("yoriwake.pluginVersion")) {
        "yoriwake.pluginVersion is not set; run through the functionalTest task"
    }

    /**
     * The shipped init script resolving the plugin this build published. Every replayed commit is a
     * build of its own outside TestKit, so it cannot take the plugin-under-test classpath, whose
     * classes are instrumented for the TestKit daemons' coverage.
     */
    private fun publishedInitScript(dir: File): File {
        val text = File("../scripts/yoriwake.init.gradle.kts").absoluteFile.readText()
        val repositories = "initscript {\n    repositories {\n"
        assertTrue(repositories in text, "the init script's repositories block moved")
        val local = "        maven { url = uri(\"" + File(localRepository).toURI() + "\") }\n"
        return File(dir, "yoriwake-published.init.gradle.kts").apply { writeText(text.replace(repositories, repositories + local)) }
    }

    private fun replayArgs(dir: File, vararg extra: String) =
        arrayOf("-I", publishedInitScript(dir).absolutePath, "-Dyoriwake.initScriptVersion=$version", "yoriwakeReplay", *extra)

    @Test
    fun `a replay names what a commit broke, judges past a commit that does not build, and leaves the checkout alone`(@TempDir dir: File) {
        val repo = repository(dir)
        val c0 = head(repo)
        edit(repo, beta, "package dev.sample;\npublic class Beta { public int thrice(int n) { return 3 * n; } }\n", "beta reordered")
        edit(repo, alpha, "package dev.sample;\npublic class Alpha { public int twice(int n) { return n - 1; } }\n", "alpha broken")
        val broke = head(repo)
        edit(repo, beta, "package dev.sample;\npublic class Beta { public int thrice(int n) { return n * 3 } }\n", "beta does not compile")
        val unbuildable = head(repo)
        edit(repo, beta, "package dev.sample;\npublic class Beta { public int thrice(int n) { return n * 3; } }\n", "beta compiles")
        val last = head(repo)
        val statusBefore = output(repo, "status", "--porcelain", "--untracked-files=all")

        val result = runner(repo, *replayArgs(dir, "--commits", "4")).build()

        val json = File(repo, "build/yoriwake-replay/replay.json").readText()
        val markdown = File(repo, "build/yoriwake-replay/replay.md").readText()
        assertTrue(markdown.startsWith("# Replay of this repository's history\n\n## Missed failures\n\nNone among 3 judged commits."), markdown)
        assertContains(json, "\"inducedFailures\":1,\"inducedFailuresSelected\":1")
        assertContains(json, "\"commitsThatBrokeATest\":1")
        assertContains(markdown, "`${unbuildable.take(10)}`: ")
        val rows = File(repo, "build/yoriwake-replay/replay.jsonl").readLines()
        assertContains(rows[0], "\"chainFirst\":\"$c0\"")
        assertContains(rows.single { "\"commit\":\"$broke\"" in it }, "\"class\":\"induced\",\"selected\":true")
        // The commit after the one that does not build is judged from the last map a build dated.
        val after = rows.single { "\"commit\":\"$last\"" in it }
        assertContains(after, "\"base\":\"$broke\"")
        assertContains(after, "\"class\":\"pre-existing\"")
        assertContains(result.output, "the report is ")
        assertEquals(statusBefore, output(repo, "status", "--porcelain", "--untracked-files=all"))
        assertEquals(1, output(repo, "worktree", "list").lines().count { it.isNotBlank() }, "the replay left its worktree")
        assertFalse(File(repo, ".gradle/yoriwake").exists(), "the replay wrote a map into the checkout")
    }

    @Test
    fun `a replay per setting decides every setting at each commit, records the recording ones once, and lists the rest`(@TempDir dir: File) {
        val repo = repository(dir)
        edit(repo, alpha, "package dev.sample;\npublic class Alpha { public int twice(int n) { return n - 1; } }\n", "alpha broken")
        edit(repo, beta, "package dev.sample;\n// thrice\npublic class Beta { public int thrice(int n) { return 3 * n; } }\n", "beta commented")

        val result = runner(repo, *replayArgs(dir, "--commits", "2", "--per-setting")).build()

        val out = File(repo, "build/yoriwake-replay")
        val table = File(out, "settings.md").readText()
        assertContains(table, "| default | 0 of 1 |")
        assertContains(table, "| optimistic | 0 of 1 |")
        assertContains(table, "| narrowLineOnlyChanges | 0 of 1 | 0 | ")
        assertContains(table, "| no recording of its own |")
        assertContains(table, "| isolatedCapture | 0 of 1 |")
        assertContains(table, "| isolatedCaptureBudget=2x | 0 of 1 |")
        assertContains(table, "map recorded once at c0; misses a lower bound")
        assertContains(table, "| default rules, map recorded once at c0 | 0 of 1 |")
        assertContains(table, "- narrowPlainRunners: no test task runs plain JUnit 4, so it cannot change which tests run")
        assertContains(table, "- recordSequentially: not a row")
        assertContains(File(out, "replay.json").readText(), "\"settings\":{\"rows\":[")
        val rows = File(out, "replay.jsonl").readLines()
        assertContains(rows[1], "{\"setting\":\"isolatedCapture\",")
        assertContains(rows[1], "\"setting\":\"isolatedCaptureBudget=2x\",")
        assertFalse("\"state\":\"failed\"" in rows[1], rows[1])
        assertContains(result.output, "3 full runs plus 2 recordings for the settings that record")

        val other = runner(repo, *replayArgs(dir, "--commits", "2", "--per-setting", "--settings", "narrowDependencies", "--resume")).buildAndFail()
        assertContains(other.output, "settings was [")
        val older = runner(repo, *replayArgs(dir, "--commits", "2", "--per-setting", "--settings", "isolatedCaptureBudget=1x")).buildAndFail()
        assertContains(older.output, "is not a budget above 1x")
    }

    @Test
    fun `a replay asked for two chains at once, or for more history than the clone holds, is refused before any build`(@TempDir dir: File) {
        val repo = repository(dir)

        val both = runner(repo, *replayArgs(dir, "--all", "--commits", "2")).buildAndFail()
        assertContains(both.output, "--all and --commits ask for two different chains")

        val tooMany = runner(repo, *replayArgs(dir, "--commits", "5")).buildAndFail()
        assertContains(tooMany.output, "the history has 1 first-parent commits, fewer than the 6 a replay of 5 needs")
        assertEquals(1, output(repo, "worktree", "list").lines().count { it.isNotBlank() })
    }
}
