package io.github.zeuspizza.yoriwake.gradle

import java.io.File
import java.io.OutputStream
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.gradle.testkit.runner.GradleRunner
import org.gradle.tooling.GradleConnector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The replay: a walk over a repository's own last commits through the init script, each commit
 * judged against a full run of its suite in a worktree, with the user's checkout left as it was.
 * What it measures per setting is [ReplaySettingsFunctionalTest]'s.
 */
class ReplayFunctionalTest : ReplayFunctionalTestSupport() {

    private val alpha = "src/main/java/dev/sample/Alpha.java"
    private val beta = "src/main/java/dev/sample/Beta.java"

    private fun head(repo: File): String =
        ProcessBuilder("git", "rev-parse", "HEAD").directory(repo).start().inputStream.bufferedReader().readText().trim()

    private fun output(repo: File, vararg args: String): String =
        ProcessBuilder("git", *args).directory(repo).redirectErrorStream(true).start().inputStream.bufferedReader().readText()

    private fun rows(repo: File) = File(repo, "build/yoriwake-replay/replay.jsonl").readLines()

    /** The home of the test that sets a variable for the replay, which a daemon could keep for the others. */
    private val envHome = FunctionalGradle.testKitDir(name = "-replay-env")

    /** A build without TestKit's plugin classpath, which would refuse a build that asks for the plugin by version. */
    private fun publishedRunner(repo: File, vararg args: String) =
        GradleRunner.create()
            .withProjectDir(repo)
            .withGradleVersion(FunctionalGradle.version)
            .withTestKitDir(envHome)
            .withArguments(*args, "--configuration-cache", "--stacktrace", "--no-watch-fs")
            .forwardOutput()

    /**
     * Runs the replay through the Tooling API and cancels it, as Ctrl-C does, once it prints [at];
     * the connector's daemons stop with it. Returns what it printed.
     */
    private fun cancelledReplay(repo: File, args: Array<String>, at: String): String {
        val cancel = GradleConnector.newCancellationTokenSource()
        val printed = StringBuilder()
        val watched = object : OutputStream() {
            override fun write(b: Int) {
                synchronized(printed) {
                    printed.append(b.toChar())
                    if (b == '\n'.code && at in printed) cancel.cancel()
                }
            }
        }
        val connector = GradleConnector.newConnector()
            .forProjectDirectory(repo)
            .useGradleVersion(FunctionalGradle.version)
            .useGradleUserHomeDir(FunctionalGradle.toolingApiDir())
        try {
            connector.connect().use { connection ->
                runCatching {
                    connection.newBuild()
                        .withArguments(*args, "--stacktrace", "--no-watch-fs")
                        .setStandardOutput(watched)
                        .setStandardError(watched)
                        .withCancellationToken(cancel.token())
                        .run()
                }
            }
        } finally {
            connector.disconnect()
        }
        return synchronized(printed) { printed.toString() }.also(::print)
    }

    /** Every process still running whose command line names [path]. */
    private fun processesUnder(path: File): List<String> =
        ProcessHandle.allProcesses()
            .filter { it.isAlive }
            .map { it.info().commandLine().orElse("") }
            .filter { path.absolutePath in it }
            .toList()

    /** The replay's worktree directory, as the run that kept it recorded it. */
    private fun keptBase(repo: File): File =
        File(java.util.Properties().apply { File(repo, "build/yoriwake-replay/replay.state").reader().use(::load) }.getProperty("dir"))

    @Test
    fun `a replay names what a commit broke, judges past a commit that does not build, and leaves the checkout alone`(@TempDir dir: File) {
        // A convention plugin in an included build: each step's trial runs on a build with a nested build.
        val repo = repository(
            dir, oneClass, oneTest, secondClass, secondTest,
            "settings.gradle.kts" to "pluginManagement { includeBuild(\"build-logic\") }\nrootProject.name = \"sample\"\n",
            "build-logic/settings.gradle.kts" to "rootProject.name = \"build-logic\"\n",
            "build-logic/build.gradle" to "plugins { id 'groovy-gradle-plugin' }\n",
            "build-logic/src/main/groovy/local.convention.gradle" to "tasks.withType(Test).configureEach { systemProperty 'convention', 'on' }\n",
            "build.gradle.kts" to plainBuild.replace("    java\n", "    java\n    id(\"local.convention\")\n"),
        )
        val c0 = head(repo)
        edit(repo, beta, "package dev.sample;\npublic class Beta { public int thrice(int n) { return 3 * n; } }\n", "beta reordered")
        edit(repo, alpha, "package dev.sample;\npublic class Alpha { public int twice(int n) { return n - 1; } }\n", "alpha broken")
        val broke = head(repo)
        edit(repo, beta, "package dev.sample;\npublic class Beta { public int thrice(int n) { return n * 3 } }\n", "beta does not compile")
        val unbuildable = head(repo)
        edit(repo, beta, "package dev.sample;\npublic class Beta { public int thrice(int n) { return n * 3; } }\n", "beta compiles")
        val last = head(repo)
        val statusBefore = output(repo, "status", "--porcelain", "--untracked-files=all")

        val result = replayRunner(repo, *replayArgs(dir, "--commits", "4")).build()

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
    fun `a replay asked for two chains at once, or for more history than the clone holds, is refused before any build`(@TempDir dir: File) {
        val repo = repository(dir)

        val both = replayRunner(repo, *replayArgs(dir, "--all", "--commits", "2")).buildAndFail()
        assertContains(both.output, "--all and --commits ask for two different chains")

        val tooMany = replayRunner(repo, *replayArgs(dir, "--commits", "5")).buildAndFail()
        assertContains(tooMany.output, "the history has 1 first-parent commits, fewer than the 6 a replay of 5 needs")
        assertEquals(1, output(repo, "worktree", "list").lines().count { it.isNotBlank() })
    }

    @Test
    fun `a replay cancelled during a step writes that step as unresolved, keeps the steps before it, and a resume judges it`(@TempDir dir: File) {
        val repo = repository(dir)
        edit(repo, beta, "package dev.sample;\npublic class Beta { public int thrice(int n) { return 3 * n; } }\n", "beta reordered")
        edit(repo, alpha, "package dev.sample;\npublic class Alpha { public int twice(int n) { return n - 1; } }\n", "alpha broken")
        val broke = head(repo)
        edit(repo, beta, "package dev.sample;\npublic class Beta { public int thrice(int n) { return n * 3; } }\n", "beta again")

        cancelledReplay(repo, replayArgs(dir, "--commits", "3"), at = "[yoriwake] replay: step 2 of 3")
        // The replay writes its stop row from its own shutdown, which can end after the daemon has.
        val base = keptBase(repo)
        val deadline = System.currentTimeMillis() + 60_000
        while ((rows(repo).none { "unresolved" in it } || processesUnder(base).isNotEmpty()) && System.currentTimeMillis() < deadline) {
            Thread.sleep(500)
        }

        val stopped = rows(repo)
        assertEquals(4, stopped.size, stopped.joinToString("\n"))
        assertContains(stopped[1], "\"step\":0,")
        assertContains(stopped[2], "\"step\":1,")
        assertContains(stopped[3], "\"step\":2,")
        assertContains(stopped[3], "\"state\":\"unresolved\"")
        assertEquals(emptyList(), processesUnder(base), "a build of the replay outlived it")

        replayRunner(repo, *replayArgs(dir, "--commits", "3", "--resume")).build()

        val finished = rows(repo)
        assertContains(finished.single { "\"commit\":\"$broke\"" in it && "unresolved" !in it }, "\"class\":\"induced\",\"selected\":true")
        assertEquals(listOf(0, 1, 2, 3), finished.drop(1).filter { "unresolved" !in it }.map { Regex("\"step\":(\\d+)").find(it)!!.groupValues[1].toInt() })
        assertContains(File(repo, "build/yoriwake-replay/replay.json").readText(), "\"inducedFailures\":1,\"inducedFailuresSelected\":1")
        assertEquals(1, output(repo, "worktree", "list").lines().count { it.isNotBlank() }, "the resumed replay left its worktree")
    }

    @Test
    fun `a replay of the whole history steps once per merge, warns and stops before a long walk, and judges a commit that applies the plugin itself only under the replay's release`(
        @TempDir dir: File,
    ) {
        val settings = "settings.gradle.kts" to
            "pluginManagement { repositories { maven { url = uri(\"${File(localRepository).toURI()}\") }; gradlePluginPortal() } }\n"
        val repo = repository(dir, oneClass, oneTest, secondClass, secondTest, settings)
        val c0 = head(repo)
        val main = output(repo, "rev-parse", "--abbrev-ref", "HEAD").trim()
        git(repo, "checkout", "-q", "-b", "side")
        edit(repo, beta, "package dev.sample;\npublic class Beta { public int thrice(int n) { return 3 * n; } }\n", "beta on a branch")
        val sideCommit = head(repo)
        git(repo, "checkout", "-q", main)
        git(repo, "-c", "user.email=t@example.com", "-c", "user.name=t", "merge", "-q", "--no-ff", "-m", "merge side", "side")
        val merge = head(repo)
        // The build adopts the plugin, listed before `java`, at the replay's own release.
        val adopted = minimalBuild.replace("    java\n    jacoco\n    id(\"io.github.zeuspizza.yoriwake\")\n",
            "    id(\"io.github.zeuspizza.yoriwake\") version \"$version\"\n    java\n    jacoco\n")
        assertTrue(adopted != minimalBuild, "the fixture's plugins block moved")
        edit(repo, "build.gradle.kts", adopted, "yoriwake adopted")
        val sameRelease = head(repo)
        // Then, after `java`, at an older release that has no guard against a second copy of itself.
        val older = minimalBuild.replace("id(\"io.github.zeuspizza.yoriwake\")", "id(\"io.github.zeuspizza.yoriwake\") version \"0.9.0\"")
        edit(repo, "build.gradle.kts", older, "yoriwake 0.9.0")
        val olderRelease = head(repo)

        val stopped = publishedRunner(repo, *replayArgs(dir, "--all"))
            .withEnvironment(System.getenv() + ("YORIWAKE_REPLAY_CONFIRM_ABOVE_SECONDS" to "0"))
            .buildAndFail().output

        assertContains(stopped, "replay: 3 commits from ${c0.take(10)} to ${olderRelease.take(10)}: 4 full runs")
        assertContains(stopped, "replay: warning: 3 commits is about 4 full runs of the suite; replay fewer with --commits N.")
        assertContains(stopped, Regex("replay: warning: 3 commits, about [0-9.]+ h; replay fewer with --commits N."))
        assertContains(stopped, "To go on, run the same command with --resume --yes.")
        assertEquals(2, rows(repo).size, "the stop wrote more than step 0")

        publishedRunner(repo, *replayArgs(dir, "--all", "--resume", "--yes", "--keep")).build()

        val rows = rows(repo).drop(1)
        assertEquals(listOf(c0, merge, sameRelease, olderRelease), rows.map { Regex("\"commit\":\"([0-9a-f]+)\"").find(it)!!.groupValues[1] })
        assertFalse(rows.any { sideCommit in it }, "a commit of the merged branch was stepped")
        assertContains(rows[1], "\"base\":\"$c0\"")
        assertContains(rows[2], "\"pluginVersion\":\"$version\"")
        assertContains(rows[2], "\"state\":\"judged\"")
        assertFalse("plugin-version" in rows[2], rows[2])
        assertContains(rows[3], "\"buildPluginVersions\":{\":\":\"0.9.0\"}")
        assertContains(rows[3], "\"state\":\"judged\"")
        assertContains(rows[3], "\"pluginVersion\":\"0.9.0\",\"state\":\"undetermined\",\"reason\":\"plugin-version\"")
        assertEquals(2, output(repo, "worktree", "list").lines().count { it.isNotBlank() }, "--keep did not keep the worktree")
    }
}
