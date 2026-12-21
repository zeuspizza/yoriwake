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
 */
class ReplayFunctionalTest : FunctionalTestSupport() {

    /** A JVM build with JUnit 5 tests and no yoriwake or JaCoCo of its own. */
    private val plainBuild = minimalBuild
        .replace("    jacoco\n", "")
        .replace("    id(\"io.github.zeuspizza.yoriwake\")\n", "")

    private val alpha = "src/main/java/dev/sample/Alpha.java"
    private val beta = "src/main/java/dev/sample/Beta.java"

    /** A repository with a Gradle wrapper, so every replayed commit runs its own wrapper. */
    private fun repository(dir: File, vararg files: Pair<String, String> = arrayOf(oneClass, oneTest, secondClass, secondTest)): File {
        val repo = File(dir, "repo").apply { mkdirs() }
        build(repo, "build.gradle.kts" to plainBuild, *files)
        val root = File("..").absoluteFile
        listOf("gradlew", "gradlew.bat", "gradle/wrapper/gradle-wrapper.jar", "gradle/wrapper/gradle-wrapper.properties").forEach {
            File(root, it).copyTo(File(repo, it))
        }
        File(repo, "gradlew").setExecutable(true)
        // The Gradle this suite tests, not the checkout's: an older one may not run on this JDK.
        File(repo, "gradle/wrapper/gradle-wrapper.properties").apply {
            val pinned = readText().replace(Regex("gradle-[^/]+?-bin\\.zip"), "gradle-${FunctionalGradle.version}-bin.zip")
            assertTrue("gradle-${FunctionalGradle.version}-bin.zip" in pinned, "the wrapper's distributionUrl moved")
            writeText(pinned)
        }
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
        // A Windows checkout may hold it with CRLF line endings.
        val text = File("../scripts/yoriwake.init.gradle.kts").absoluteFile.readText().replace("\r\n", "\n")
        val repositories = "initscript {\n    repositories {\n"
        assertTrue(repositories in text, "the init script's repositories block moved")
        val local = "        maven { url = uri(\"" + File(localRepository).toURI() + "\") }\n"
        return File(dir, "yoriwake-published.init.gradle.kts").apply { writeText(text.replace(repositories, repositories + local)) }
    }

    private fun replayArgs(dir: File, vararg extra: String) =
        arrayOf("-I", publishedInitScript(dir).absolutePath, "-Dyoriwake.initScriptVersion=$version", "yoriwakeReplay", *extra)

    private fun rows(repo: File) = File(repo, "build/yoriwake-replay/replay.jsonl").readLines()

    /**
     * Homes of the replay's own. Each replayed build inherits the environment of the daemon that
     * ran the replay, and a TestKit daemon on macOS keeps a variable an earlier test's build set,
     * emptied (`ORG_GRADLE_PROJECT_yoriwake.mode` made every replayed build refuse to start). The
     * test that sets a variable for the replay has a home of its own too.
     */
    private val home = FunctionalGradle.testKitDir(name = "-replay")
    private val envHome = FunctionalGradle.testKitDir(name = "-replay-env")

    private fun replayRunner(dir: File, vararg args: String): GradleRunner = runner(dir, *args).withTestKitDir(home)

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

    /**
     * A context built once: B1 builds it from AppConfig, B2 reads what it built. A change to AppConfig
     * reaches B1 by coverage and B2 only through the window a shared JVM opens, which optimistic mode
     * leaves out.
     */
    private val contextSources = arrayOf(
        "src/main/java/dev/sample/Other.java" to "package dev.sample;\npublic class Other { public int one() { return 1; } }\n",
        "src/main/java/dev/sample/Greeter.java" to """
            package dev.sample;
            public class Greeter {
                private final String word;
                public Greeter(String word) { this.word = word; }
                public String greet(String name) { return word + " " + name; }
            }
        """.trimIndent(),
        "src/main/java/dev/sample/AppConfig.java" to
            "package dev.sample;\npublic class AppConfig { public Greeter greeter() { return new Greeter(\"hello\"); } }\n",
        "src/main/java/dev/sample/AppContext.java" to """
            package dev.sample;
            public final class AppContext {
                private static AppContext cached;
                private final Greeter greeter;
                private AppContext(AppConfig config) { this.greeter = config.greeter(); }
                public static synchronized AppContext get() {
                    if (cached == null) cached = new AppContext(new AppConfig());
                    return cached;
                }
                public Greeter greeter() { return greeter; }
            }
        """.trimIndent(),
        "src/test/java/dev/sample/B0UnrelatedTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.*;
            class B0UnrelatedTest { @Test void runsFirst() { assertEquals(1, new Other().one()); } }
        """.trimIndent(),
        "src/test/java/dev/sample/B1ContextFirstTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.*;
            class B1ContextFirstTest { @Test void loads() { assertNotNull(AppContext.get().greeter()); } }
        """.trimIndent(),
        "src/test/java/dev/sample/B2ContextLaterTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.*;
            class B2ContextLaterTest { @Test void greets() { assertEquals("hello ann", AppContext.get().greeter().greet("ann")); } }
        """.trimIndent(),
        classOrderByName,
    )

    @Test
    fun `a replay per setting names the test optimistic mode would have missed, records the recording settings once, and lists the rest`(@TempDir dir: File) {
        val repo = repository(dir, *contextSources)
        val config = "src/main/java/dev/sample/AppConfig.java"
        edit(repo, config, File(repo, config).readText().replace("\"hello\"", "\"hi\""), "greeting changed")
        edit(repo, "src/main/java/dev/sample/Other.java", "package dev.sample;\n// one\npublic class Other { public int one() { return 1; } }\n", "other commented")

        val result = replayRunner(repo, *replayArgs(dir, "--commits", "2", "--per-setting")).build()

        val out = File(repo, "build/yoriwake-replay")
        val table = File(out, "settings.md").readText()
        assertContains(table, "| default | 0 of 1 |")
        assertContains(table, "| optimistic | 1 of 1 |")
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

        val other = replayRunner(repo, *replayArgs(dir, "--commits", "2", "--per-setting", "--settings", "narrowDependencies", "--resume")).buildAndFail()
        assertContains(other.output, "settings was [")
        val older = replayRunner(repo, *replayArgs(dir, "--commits", "2", "--per-setting", "--settings", "isolatedCaptureBudget=1x")).buildAndFail()
        assertContains(older.output, "is not a budget above 1x")
    }

    @Test
    fun `the doctor's replay writes the per-setting table and recommends from it, as a later doctor does`(@TempDir dir: File) {
        val repo = repository(dir, *contextSources)
        val config = "src/main/java/dev/sample/AppConfig.java"
        edit(repo, config, File(repo, config).readText().replace("\"hello\"", "\"hi\""), "greeting changed")
        edit(repo, "src/main/java/dev/sample/Other.java", "package dev.sample;\n// one\npublic class Other { public int one() { return 1; } }\n", "other commented")
        val init = arrayOf("-I", publishedInitScript(dir).absolutePath, "-Dyoriwake.initScriptVersion=$version")

        val replayed = replayRunner(repo, *init, "yoriwakeDoctor", "--replay", "--commits", "2", "--yes").build().output
        val later = replayRunner(repo, *init, "yoriwakeDoctor").build().output

        assertContains(File(repo, "build/yoriwake-replay/replay.json").readText(), "\"settings\":{\"rows\":[")
        fun section(output: String) = output.lines().filter { it.startsWith("[yoriwake]") }
            .dropWhile { "From a replay of this build's history" !in it }
            .takeWhile { it.startsWith("[yoriwake]  ") || "From a replay" in it }
        val fromReplay = section(replayed)
        assertTrue(fromReplay.isNotEmpty(), replayed)
        assertContains(fromReplay.joinToString("\n"), "missed 0 of 1 failures")
        assertContains(fromReplay.joinToString("\n"), "if you accept that: yoriwake { narrowLineOnlyChanges = true }")
        assertEquals(fromReplay, section(later))
    }

    @Test
    fun `the doctor's replay and gap history in one invocation give the cost from that replay`(@TempDir dir: File) {
        // A test that names a Node id, so the doctor offers pathIgnoreNodeStrict for web-ui/.
        val nodeTest = "src/test/java/dev/sample/NodeTest.java" to
            "package dev.sample;\nimport org.junit.jupiter.api.Test;\nimport static org.junit.jupiter.api.Assertions.assertEquals;\n" +
            "class NodeTest {\n    static final String nodeId = \"n-1\";\n    @Test void named() { assertEquals(\"n-1\", nodeId); }\n}\n"
        val repo = repository(dir, *contextSources, nodeTest, "web-ui/package.json" to "{}\n", "web-ui/index.js" to "x\n")
        edit(repo, "web-ui/index.js", "y\n", "script changed")
        edit(repo, "src/main/java/dev/sample/Other.java", "package dev.sample;\n// one\npublic class Other { public int one() { return 1; } }\n", "other commented")
        val init = arrayOf("-I", publishedInitScript(dir).absolutePath, "-Dyoriwake.initScriptVersion=$version")

        val output = replayRunner(repo, *init, "yoriwakeDoctor", "--replay", "--commits", "2", "--yes", "--gap-history").build().output

        val node = output.substringAfter("pathIgnoreNodeStrict (node-script-reads)", "")
        assertTrue(node.isNotEmpty(), output)
        assertContains(node, "came up in 1 of 2 commits (replay window)")
        assertContains(node, "judged commits")
        assertFalse("cost not measured" in node.substringBefore("advice:"), node)
        assertContains(File(repo, "build/yoriwake-replay/replay.jsonl").readText(), "\"walk/pathIgnoreNodeStrict\"")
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
