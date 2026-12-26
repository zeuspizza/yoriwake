package io.github.zeuspizza.yoriwake.gradle.breaking

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Attempts on the declines of a run asked to select: tests named for the run, a full run asked for
 * with a flag, by a listed branch or in a commit message, and a decline whose condition git cannot
 * read. Each makes the run run everything, so each attempt is held only by that decline's kind.
 */
class RunModesAttempts : DeclinedAttempt() {

    private fun source(path: String, body: String) = path to body.trimIndent()

    private val codec = source(
        "src/main/java/dev/sample/Codec.java",
        """
        package dev.sample;
        public class Codec { public String encode(String s) { return new StringBuilder(s).reverse().toString(); } }
        """,
    )

    private val other = source(
        "src/main/java/dev/sample/Other.java",
        "package dev.sample;\npublic class Other { public int one() { return 1; } }",
    )

    private val first = source(
        "src/test/java/dev/sample/A0UnrelatedTest.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A0UnrelatedTest { @Test void runsFirst() { assertEquals(1, new Other().one()); } }
        """,
    )

    private val codecTest = source(
        "src/test/java/dev/sample/A9CodecTest.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A9CodecTest { @Test void reverses() { assertEquals("cba", new Codec().encode("abc")); } }
        """,
    )

    private val sample = listOf(codec, other, first, codecTest, classOrderByName)

    private fun changeCodec(dir: File) {
        val file = File(dir, codec.first)
        file.writeText(file.readText().replace("reverse()", "reverse().append(\"!\")"))
    }

    private fun git(dir: File, vararg args: String, input: String? = null) {
        val process = ProcessBuilder("git", "-c", "user.email=t@example.com", "-c", "user.name=t", *args)
            .directory(dir).redirectErrorStream(true).start()
        input?.let { text -> process.outputStream.use { it.write(text.toByteArray()) } }
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $output" }
    }

    private fun branchesBuild(entry: String) = minimalBuild + "\nyoriwake { fullRunBranches.add(\"$entry\") }\n"

    // Track: code reading. Boundary: the flag is read through Gradle's properties, where a bare
    // value turns a flag on. Here it is set in the project's gradle.properties, empty, rather than
    // passed on the command line.
    @Test
    fun `a full run asked for by an empty flag in gradle properties runs everything`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.A9CodecTest", Aim.Forced("full-run-requested"), sample) { dir ->
            changeCodec(dir)
            File(dir, "gradle.properties").writeText("yoriwake.fullRun=\n")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: on a detached HEAD the listed entries are matched against every
    // branch containing HEAD, and a star matches any characters. Here HEAD is detached behind the
    // tip of a branch two levels below the listed prefix, which moved on since.
    @Test
    fun `a detached HEAD behind a nested branch a starred entry lists runs everything`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A9CodecTest", Aim.Forced("full-run-branch"), sample, buildScript = branchesBuild("release/*"),
        ) { dir ->
            changeCodec(dir)
            git(dir, "checkout", "-q", "-b", "release/2.0/rc")
            git(dir, "add", ".")
            git(dir, "commit", "-q", "-m", "change codec")
            File(dir, "later.txt").writeText("later")
            git(dir, "add", ".")
            git(dir, "commit", "-q", "-m", "later")
            git(dir, "checkout", "-q", "--detach", "HEAD~1")
            File(dir, "notes.txt").writeText("not committed")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: every commit since the base widened to the map's age is read,
    // merges' second parents included, and the marker is a whole line in any case and spacing. Here
    // it is the last trailer of a commit with CRLF line endings that only a merge brings in.
    @Test
    fun `a marker in a trailer of a commit a merge brought in runs everything`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.A9CodecTest", Aim.Forced("full-run-commit"), sample) { dir ->
            git(dir, "checkout", "-q", "-b", "side")
            changeCodec(dir)
            git(dir, "add", ".")
            git(dir, "commit", "-q", "-F", "-", input = "change codec\r\n\r\nSigned-off-by: t <t@example.com>\r\n  Yoriwake :  FULL  \r\n")
            git(dir, "checkout", "-q", "-")
            File(dir, "notes.txt").writeText("notes")
            git(dir, "add", ".")
            git(dir, "commit", "-q", "-m", "notes")
            git(dir, "merge", "-q", "--no-ff", "-m", "merge side", "side")
            File(dir, "notes.txt").writeText("notes, edited")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the branch check reads HEAD's symbolic name and takes only
    // refs/heads as a branch and HEAD alone as detached; any other answer is git failing to say.
    // Here HEAD points at a remote-tracking ref of the listed branch, so whether a listed branch is
    // checked out cannot be read.
    @Test
    fun `HEAD pointing at a remote-tracking ref while a branch is listed runs everything as undetermined`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A9CodecTest", Aim.Forced("decline-undetermined"), sample, buildScript = branchesBuild("main"),
        ) { dir ->
            git(dir, "update-ref", "refs/remotes/origin/main", "HEAD")
            git(dir, "symbolic-ref", "HEAD", "refs/remotes/origin/main")
            changeCodec(dir)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: patterns count as named for the run when they were added to the
    // filter after the plugin read it at the end of the project's evaluation. Here the build script
    // itself adds one once the task graph is ready, matching every test.
    @Test
    fun `a pattern the build script adds once the task graph is ready runs every test it matches`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.A9CodecTest", Aim.Forced("tests-named"), sample) { dir ->
            changeCodec(dir)
            File(dir, "build.gradle.kts").appendText(
                "\ngradle.taskGraph.whenReady { allTasks.filterIsInstance<Test>().forEach { it.filter.includeTestsMatching(\"dev.sample.*\") } }\n",
            )
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    /** As [minimalBuild], with Codec's source copied to a file no rule dates, and [extra] after it. */
    private fun copyingBuild(extra: String) = minimalBuild.replace(
        "tasks.test { useJUnitPlatform() }",
        """
        val copyCodec = tasks.register<Copy>("copyCodec") {
            from("src/main/java/dev/sample/Codec.java")
            rename { "codec.txt" }
            into(layout.buildDirectory.dir("copies"))
        }
        tasks.test {
            useJUnitPlatform()
            dependsOn(copyCodec)
            systemProperty("codec.copy", layout.buildDirectory.file("copies/codec.txt").get().asFile.absolutePath)
        }
        """.trimIndent(),
    ) + "\n" + extra + "\n"

    /** A test that reads Codec's copy, which only a full run keeps selected once Codec changes. */
    private val copyReader = source(
        "src/test/java/dev/sample/A1CopyTest.java",
        """
        package dev.sample;
        import java.nio.file.Files;
        import java.nio.file.Paths;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertTrue;
        class A1CopyTest {
            @Test void readsTheCopy() throws Exception {
                assertTrue(Files.readString(Paths.get(System.getProperty("codec.copy"))).contains("reverse().toString()"));
            }
        }
        """,
    )

    // Track: fixtures. Row: RM10. The capture starts the count; one narrowed run later the limit of
    // two is reached, and that run reuses the configuration-cache entry the narrowed run stored,
    // which was stored while no full run was due.
    @Test
    fun `the build that reaches fullRunEveryBuilds runs everything though it reuses a stored configuration`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1CopyTest", Aim.Forced("full-run-scheduled"), sample + copyReader,
            buildScript = copyingBuild("yoriwake { fullRunEveryBuilds = 2 }"),
        ) { dir ->
            changeCodec(dir)
            runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").buildAndFail()
            File(dir, "build/test-results").deleteRecursively()
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the count and the time are written only while a limit is set,
    // and a map that holds neither is due. Here the map was recorded with no limit, and the limit
    // appears afterwards from a file under the build directory, which is no change.
    @Test
    fun `a map recorded before a limit was set falls due on its first selecting run`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1CopyTest", Aim.Forced("full-run-scheduled"), sample + copyReader,
            buildScript = copyingBuild(
                "yoriwake { layout.buildDirectory.file(\"limit.txt\").get().asFile.takeIf { it.isFile }" +
                    "?.let { fullRunEveryDays = it.readText().trim().toInt() } }",
            ),
        ) { dir ->
            changeCodec(dir)
            File(dir, "build/limit.txt").writeText("30\n")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the large-change count leaves out the paths a notReadByTests
    // glob matches whole, and counts untracked files. Here the build lists `written/*`, and the
    // change adds untracked files in a sibling directory whose name only starts like it, beside
    // files inside the listed tree.
    @Test
    fun `untracked files beside a notReadByTests tree, named like it, count toward the large-change threshold`(@TempDir dir: File) {
        val build = minimalBuild + "\nyoriwake {\n    largeChangeThreshold = 3\n    notReadByTests.add(\"written/*\")\n}\n"
        val result = attempt(dir, "dev.sample.A9CodecTest", Aim.Forced("large-change"), sample, buildScript = build) { dir ->
            changeCodec(dir)
            (1..4).forEach { File(dir, "written/$it.txt").apply { parentFile.mkdirs() }.writeText("$it\n") }
            (1..3).forEach { File(dir, "written-out/$it.txt").apply { parentFile.mkdirs() }.writeText("$it\n") }
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the large-change count leaves out what the default ignore
    // entries match (README and Markdown files, `docs/`, `.github/`) unless a protection keeps the
    // path, and a path under a `src` directory is kept. Here README files are added beside the test
    // resources, which count, and Markdown files under `docs/`, which do not.
    @Test
    fun `README files under a source directory count toward the large-change threshold though a default entry matches them`(@TempDir dir: File) {
        val build = minimalBuild + "\nyoriwake { largeChangeThreshold = 3 }\n"
        val result = attempt(dir, "dev.sample.A9CodecTest", Aim.Forced("large-change"), sample, buildScript = build) { dir ->
            changeCodec(dir)
            (1..3).forEach { File(dir, "src/test/resources/README-$it.txt").writeText("$it\n") }
            (1..5).forEach { File(dir, "docs/$it.md").apply { parentFile.mkdirs() }.writeText("$it\n") }
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a capture stamp is read only as 7 to 40 hex digits, and a map
    // without a usable one has an unknown age; in optimistic mode that run runs everything and
    // captures nothing. Here the repository uses SHA-256 object names, so every commit id the
    // capture can stamp is 64 hex digits.
    @Test
    fun `a map captured in a SHA-256 repository runs everything in optimistic mode as a map of unknown age`(@TempDir dir: File) {
        val result = optimisticAttempt(
            dir, "dev.sample.A9CodecTest", Aim.Forced("stamp-absent"), sample, init = listOf("--object-format=sha256"),
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a working tree git cannot list is no change set, in optimistic
    // mode as in the safe one, and the listing stops at a name that decodes to U+FFFD. Here such a
    // name is committed with the base and edited after the capture, so it is a changed tracked path.
    @Test
    fun `a tracked file whose name cannot be listed leaves no change set in optimistic mode`(@TempDir dir: File) {
        val odd = "fixtures/�.txt"
        val result = optimisticAttempt(dir, "dev.sample.A9CodecTest", Aim.Forced("no-change-set"), sample + (odd to "x\n")) {
            changeCodec(it)
            File(it, odd).writeText("y\n")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: optimistic mode drops only the shared-JVM windows, and a test
    // the map never saw still runs. Here an interface's default test method is renamed, so the
    // unchanged class implementing it holds a test whose id the map does not know.
    @Test
    fun `a test renamed in the interface its class implements runs in optimistic mode as one the map never saw`(@TempDir dir: File) {
        val contract = source(
            "src/test/java/dev/sample/ReversingContract.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            interface ReversingContract {
                @Test
                default void reverses() { assertEquals("cba", new Codec().encode("abc")); }
            }
            """,
        )
        val target = source(
            "src/test/java/dev/sample/A1ContractTest.java",
            "package dev.sample;\nclass A1ContractTest implements ReversingContract {}",
        )
        val result = optimisticAttempt(
            dir, "dev.sample.A1ContractTest", Aim.Row("not-in-map"), listOf(codec, other, first, contract, target),
            buildScript = minimalBuild.replace("tasks.test { useJUnitPlatform() }", "tasks.test { useJUnitPlatform(); forkEvery = 1 }"),
        ) {
            val file = File(it, contract.first)
            file.writeText(
                file.readText().replace(
                    "default void reverses() { assertEquals(\"cba\", new Codec().encode(\"abc\")); }",
                    "default void reversesBack() { assertEquals(\"abc!\", new Codec().encode(\"cba\")); }",
                ),
            )
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    /**
     * As [attempt], with the selecting run in optimistic mode, which only the command line may ask
     * for, and the repository created with [init].
     */
    private fun optimisticAttempt(
        dir: File,
        target: String,
        aim: Aim,
        sources: List<Pair<String, String>>,
        buildScript: String = minimalBuild,
        init: List<String> = emptyList(),
        change: (File) -> Unit,
    ): Result {
        build(dir, "build.gradle.kts" to buildScript, *sources.toTypedArray())
        ignoreBuildOutputs(dir)
        git(dir, "init", "-q", *init.toTypedArray())
        commit(dir, "base")
        val results = File(dir, "build/test-results/test/TEST-$target.xml")
        runner(dir, "test").build()
        val captured = ranTests(dir)
        check(passedIn(results) == true) { "$target did not pass when the map was recorded; ran $captured" }
        check(Regex("<testcase ").findAll(results.readText()).count() == 1) { "$target must hold one test method" }

        File(dir, "build/test-results").deleteRecursively()
        change(dir)
        runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pyoriwake.mode=optimistic").run()
        val selected = ranTests(dir)
        val targetResult = passedIn(results)
        val (notes, rows) = decisions(File(dir, ".gradle/yoriwake"), target)

        File(dir, "build/test-results").deleteRecursively()
        runner(dir, "test", "--rerun", "-Pyoriwake.disabled").run()
        val failsUnderFullRun = passedIn(results) == false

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

    // Track: code reading. Boundary: whether the jacoco plugin is applied is judged from the build
    // the selecting run configures, not from the capture's. Here the build applies it only when no
    // selection is asked for, so the map is recorded with JaCoCo and the run asked to select has none.
    @Test
    fun `a build that applies jacoco only outside a selecting run runs every test`(@TempDir dir: File) {
        val build = minimalBuild.replace("    jacoco\n", "") + "\n" +
            "if (!providers.gradleProperty(\"yoriwake.select\").isPresent) apply(plugin = \"jacoco\")\n"
        val result = declinedAttempt(
            dir, "dev.sample.A9CodecTest", Aim.Forced("no-jacoco-plugin"), sample,
            buildScript = build,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    private val limitTest = source(
        "src/test/java/dev/sample/A1LimitTest.java",
        """
        package dev.sample;
        import java.nio.file.*;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertTrue;
        class A1LimitTest { @Test void limit() throws Exception { assertTrue(Files.readString(Path.of("config/limit.txt")).compareTo("50") < 0); } }
        """,
    )

    /**
     * A first edit of `config/limit.txt` the test stands, then a second that breaks it with the same
     * length and time, both from one configuration-cache entry. The run between them must be up to date.
     */
    private fun secondEdit(dir: File, script: String, kind: String) {
        build(dir, "build.gradle.kts" to script, codec, other, first, limitTest, "config/limit.txt" to "10\n", classOrderByName)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        commit(dir, "base")
        runner(dir, "test").build()
        val limit = File(dir, "config/limit.txt")
        fun selecting() = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").run()
        limit.writeText("20\n")
        val time = limit.lastModified()
        selecting()
        val between = selecting()
        kotlin.test.assertEquals(org.gradle.testkit.runner.TaskOutcome.UP_TO_DATE, between.task(":test")?.outcome, between.output)

        limit.writeText("90\n")
        limit.setLastModified(time)
        val second = selecting()

        kotlin.test.assertEquals(org.gradle.testkit.runner.TaskOutcome.FAILED, second.task(":test")?.outcome, second.output)
        kotlin.test.assertContains(decisionNotes(dir).toString(), kind)
    }

    // Track: code reading. Boundary: the file's content is an input of the task, told by its length and time or by its bytes.
    @Test
    fun `a second edit of the same length and time to a file that forces runs every test again`(@TempDir dir: File) =
        secondEdit(dir, minimalBuild, "unmappable-paths")

    // Track: code reading. Boundary: the same for a file only a dependsOn entry of the build script makes count.
    @Test
    fun `a second edit of the same length and time to a declared file runs every test again`(@TempDir dir: File) =
        secondEdit(
            dir, minimalBuild + "\nyoriwake { pathIgnore.add(\"config/**\"); dependsOn(\"test\", \"/config/**\") }\n", "declared-path-changed",
        )

    // Track: code reading. Boundary: the entry a selecting run stored holds which names the changed files declare, not what they say:
    // the second edit gives one of them a constant and has a class no test names copy it.
    @Test
    fun `a second edit that adds a constant runs the tests of the class that copies it`(@TempDir dir: File) {
        val limits = source("src/main/java/dev/sample/Limits.java", "package dev.sample;\npublic class Limits { public static int most() { return 1; } }")
        val user = source("src/main/java/dev/sample/User.java", "package dev.sample;\npublic class User { public int most() { return Limits.most(); } }")
        val target = source(
            "src/test/java/dev/sample/A1UserTest.java",
            "package dev.sample;\nclass A1UserTest { @org.junit.jupiter.api.Test void one() { org.junit.jupiter.api.Assertions.assertEquals(1, new User().most()); } }",
        )
        val none = Run()
        val result = settledAttempt(
            dir, "dev.sample.A1UserTest", Aim.Row("reaches-change"),
            listOf(limits, user, other, first, target, classOrderByName),
            buildScript = minimalBuild.replace("useJUnitPlatform()", "useJUnitPlatform(); setForkEvery(1)"),
            recorded = none, settled = none,
            moved = Run(prepare = { project ->
                File(project, limits.first).run { writeText(readText().replace("public static int", "public static final int MOST = 2; public static int")) }
                File(project, user.first).run { writeText(readText().replace("Limits.most()", "Limits.MOST")) }
            }),
        ) { File(it, limits.first).run { writeText(readText() + "// edited\n") } }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }
}
