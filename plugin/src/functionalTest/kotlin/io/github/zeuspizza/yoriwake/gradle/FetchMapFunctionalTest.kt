package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `yoriwakeFetchMaps` in a new git worktree: its first selecting run selects from a private copy of another
 * worktree's map, and runs every test wherever the copy could not be vouched for.
 */
class FetchMapFunctionalTest : FunctionalTestSupport() {

    /** This machine's variables without those that say it is a CI machine, where nothing is copied. */
    private val environment = System.getenv() - listOf(
        "CI", "GITHUB_ACTIONS", "GITLAB_CI", "JENKINS_URL", "TEAMCITY_VERSION", "BUILDKITE", "CIRCLECI", "TF_BUILD", "BITBUCKET_BUILD_NUMBER",
    )

    private fun run(at: File, vararg args: String): String {
        File(at, "build/test-results").deleteRecursively()
        return runner(at, *args).withEnvironment(environment).build().output
    }

    /**
     * [run] with the project cache directory at [cache], which worktrees share. Without the configuration
     * cache: Gradle keeps its entries there too, and runs the other checkout's tasks from one.
     */
    private fun runSharing(cache: File, at: File, vararg args: String): String =
        runner(at).withArguments(*args, "--project-cache-dir", cache.path, "--no-configuration-cache", "--stacktrace", "--no-watch-fs")
            .withEnvironment(environment).build().output

    private fun select(at: File, vararg args: String) = run(at, *args, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD")

    private val dataTest = "src/test/java/dev/sample/AaDataTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertTrue;
        class AaDataTest {
            @Test void reads() { assertTrue(new java.io.File("fixtures/data.txt").isFile()); }
        }
    """.trimIndent()

    /** The main checkout of two classes, their tests and one that reads a file, recorded once. */
    private fun recorded(dir: File, vararg more: Pair<String, String>): File {
        val main = File(dir.canonicalFile, "main").apply { mkdirs() }
        build(
            main, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest, classOrderByName, dataTest,
            "fixtures/data.txt" to "one", *more,
        )
        File(main, ".gitignore").writeText("build/\n.gradle/\nlocal.properties\n.claude/\n")
        git(main, "init", "--initial-branch=main")
        // Git for Windows converts by default: a worktree would then hold other line endings than the files written here.
        git(main, "config", "core.autocrlf", "false")
        commit(main, "first")
        run(main, "test")
        return main
    }

    private fun worktree(main: File, name: String, at: File = File(main.parentFile, name)): File =
        at.also { git(main, "worktree", "add", "-q", "-b", name, it.path) }

    private fun map(at: File, home: String = ".gradle") = File(at, "$home/yoriwake").listFiles()!!.single(File::isDirectory)

    private fun everyTest() = setOf("dev.sample.AaDataTest", "dev.sample.AlphaTest", "dev.sample.BetaTest")

    @Test
    fun `a new worktree's first selecting run selects from the copy, and its recording leaves the source alone`(@TempDir dir: File) {
        val main = recorded(dir)
        val here = worktree(main, "y")
        val before = map(main).walk().filter(File::isFile).associate { it.name to it.readBytes().toList() }

        val fetched = run(here, "yoriwakeFetchMaps")
        assertContains(fetched, "[yoriwake] :test: fetch-copied: copied the map of $main, captured at ")

        changeBeta(here)
        val selected = select(here)
        assertEquals(setOf("dev.sample.BetaTest"), ranTests(here), selected)

        run(here, "test", "--rerun-tasks")
        assertEquals(before, map(main).walk().filter(File::isFile).associate { it.name to it.readBytes().toList() })
        // The next one keeps what this worktree recorded itself, with the entry of the first reused.
        assertContains(run(here, "yoriwakeFetchMaps"), "fetch-local-kept")
    }

    @Test
    fun `a file the sibling's branch changed runs the test that reads it`(@TempDir dir: File) {
        val main = recorded(dir)
        val here = worktree(main, "y")
        File(main, "fixtures/data.txt").writeText("two")
        commit(main, "another content")
        run(main, "test", "--rerun-tasks")

        assertContains(run(here, "yoriwakeFetchMaps"), "fetch-copied")
        changeBeta(here)
        val selected = select(here)

        assertContains(ranTests(here), "dev.sample.AaDataTest", selected)
    }

    @Test
    fun `a local file only the sibling has is named and runs every test, and one copied along does not`(@TempDir dir: File) {
        val main = recorded(dir)
        File(main, "local.properties").writeText("a=b")
        run(main, "test", "--rerun-tasks")
        val here = worktree(main, "y")

        assertContains(run(here, "yoriwakeFetchMaps"), "1 local file(s) are not what the map's worktree held: local.properties")
        changeBeta(here)
        val full = select(here)
        assertEquals(everyTest(), ranTests(here), full)

        val alike = worktree(main, "z")
        File(alike, "local.properties").writeText("a=b")
        run(alike, "yoriwakeFetchMaps")
        changeBeta(alike)
        val selected = select(alike)
        assertEquals(setOf("dev.sample.BetaTest"), ranTests(alike), selected)
    }

    @Test
    fun `an empty directory in the sibling's build logic output does not run every test in the copy`(@TempDir dir: File) {
        val main = recorded(dir, "buildSrc/src/main/java/dev/logic/Logic.java" to "package dev.logic;\npublic class Logic {}\n")
        File(main, "buildSrc/build/left/by/an/earlier/build").mkdirs()
        val here = worktree(main, "y")

        assertContains(run(here, "yoriwakeFetchMaps"), "fetch-copied")
        changeBeta(here)
        val selected = select(here)
        assertEquals(setOf("dev.sample.BetaTest"), ranTests(here), selected)
    }

    @Test
    fun `a worktree inside the main checkout selects from the copy`(@TempDir dir: File) {
        val main = recorded(dir)
        val here = worktree(main, "foo", File(main, ".claude/worktrees/foo"))
        // Recorded again with it there: the map then holds it as one untracked path.
        run(main, "test", "--rerun-tasks")

        assertContains(run(here, "yoriwakeFetchMaps"), "fetch-copied")
        changeBeta(here)
        val selected = select(here)
        assertEquals(setOf("dev.sample.BetaTest"), ranTests(here), selected)
    }

    @Test
    fun `a test that names the directory of the worktrees keeps every test running in the copy`(@TempDir dir: File) {
        val main = recorded(
            dir,
            "src/test/java/dev/sample/AbNamesTest.java" to """
                package dev.sample;
                import org.junit.jupiter.api.Test;
                class AbNamesTest {
                    @Test void names() { new java.io.File(".claude/worktrees").exists(); }
                }
            """.trimIndent(),
        )
        val here = worktree(main, "foo", File(main, ".claude/worktrees/foo"))
        run(main, "test", "--rerun-tasks")

        assertContains(run(here, "yoriwakeFetchMaps"), "fetch-copied")
        changeBeta(here)
        val full = select(here)
        assertEquals(everyTest() + "dev.sample.AbNamesTest", ranTests(here), full)
    }

    @Test
    fun `a fetch beside the tests of its own build installs nothing`(@TempDir dir: File) {
        val main = recorded(dir)
        val here = worktree(main, "y")
        changeBeta(here)

        val first = select(here, "yoriwakeFetchMaps")
        assertContains(first, "fetch-tests-in-build")
        assertEquals(everyTest(), ranTests(here), first)

        val second = select(here)
        assertEquals(setOf("dev.sample.BetaTest"), ranTests(here), second)
    }

    @Test
    fun `a build whose tests name git's directory gets no copy`(@TempDir dir: File) {
        val main = recorded(
            dir,
            "src/test/java/dev/sample/AbGitTest.java" to """
                package dev.sample;
                import org.junit.jupiter.api.Test;
                class AbGitTest {
                    @Test void asks() { org.junit.jupiter.api.Assertions.assertTrue(new java.io.File(".git").isDirectory()); }
                }
            """.trimIndent(),
        )
        val here = worktree(main, "y")
        val fetched = run(here, "yoriwakeFetchMaps")
        assertContains(fetched, "fetch-checkout-differs")
        assertContains(fetched, "names '.git'")
        assertFalse(File(here, ".gradle/yoriwake").listFiles().orEmpty().any(File::isDirectory))
    }

    @Test
    fun `a file a test may read gets no copy where git gives the new worktree other line endings`(@TempDir dir: File) {
        val main = recorded(dir)
        git(main, "config", "core.autocrlf", "true")
        val here = worktree(main, "y")

        val fetched = run(here, "yoriwakeFetchMaps")

        assertContains(fetched, "fetch-checkout-differs")
        assertContains(fetched, "the line endings src/test/resources/junit-platform.properties has here")
        assertFalse(File(here, ".gradle/yoriwake").listFiles().orEmpty().any(File::isDirectory))
        changeBeta(here)
        val full = select(here)
        assertEquals(everyTest(), ranTests(here), full)
    }

    @Test
    fun `another environment and a CI machine get no copy`(@TempDir dir: File) {
        val main = recorded(dir)
        val here = worktree(main, "y")
        val zone = runner(here, "yoriwakeFetchMaps").withEnvironment(environment + ("TZ" to "Asia/Tokyo")).build().output
        assertContains(zone, "fetch-environment-differs")
        val ci = runner(here, "yoriwakeFetchMaps").withEnvironment(environment + ("CI" to "true")).build().output
        assertContains(ci, "fetch-in-ci")
        // The stored configuration holds neither answer.
        assertContains(run(here, "yoriwakeFetchMaps"), "fetch-copied")
    }

    @Test
    fun `a report asked for first keeps no map away`(@TempDir dir: File) {
        val main = recorded(dir)
        val here = worktree(main, "y")
        val explained = run(here, "yoriwakeExplainTest", "yoriwakeAuditTest", "yoriwakeDoctorTest", "-Pyoriwake.base=HEAD")
        assertContains(explained, "`./gradlew yoriwakeFetchMaps` before the first test run copies it")
        assertContains(run(here, "yoriwakeFetchMaps"), "fetch-copied")
    }

    @Test
    fun `a run without a map names the command until a fetch answered`(@TempDir dir: File) {
        val main = recorded(dir)
        val hint = "`./gradlew yoriwakeFetchMaps` before the first test run copies it"
        assertContains(select(worktree(main, "y")), hint)
        val asked = worktree(main, "z")
        runner(asked, "yoriwakeFetchMaps").withEnvironment(environment + ("CI" to "true")).build()
        assertFalse(hint in select(asked))
    }

    @Test
    fun `two worktrees with one project cache directory keep a map each`(@TempDir dir: File) {
        val main = recorded(dir)
        val here = worktree(main, "y")
        File(here, "fixtures/data.txt").writeText("two")
        commit(here, "another commit")
        val cache = File(main.parentFile, "cache")
        for (at in listOf(main, here)) runSharing(cache, at, "test", "--rerun-tasks")

        val stamps = cache.walk().filter { it.name == "capture-commit" }.associate { it.readText().trim() to it.parentFile }
        assertEquals(2, stamps.size, stamps.toString())
        // The main checkout's stays where it was, and every report looks where the run does.
        assertTrue(map(main.parentFile, "cache") in stamps.values)
        assertContains(runSharing(cache, here, "yoriwakeAuditTest"), ":test")
        assertTrue(File(stamps.values.single { it != map(main.parentFile, "cache") }, "audit.json").isFile)

        val third = worktree(main, "z")
        assertContains(runSharing(cache, third, "yoriwakeFetchMaps"), "fetch-copied")
    }
}
