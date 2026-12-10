package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The trial: the init script and `-Pyoriwake.trial` on builds that do not apply the plugin, with
 * the verdict read from what each run wrote and the working tree left as it was.
 */
class TrialFunctionalTest : FunctionalTestSupport() {

    /** A JVM module with JUnit 5 tests and no yoriwake or JaCoCo of its own. */
    private val plainBuild = minimalBuild
        .replace("    jacoco\n", "")
        .replace("    id(\"io.github.zeuspizza.yoriwake\")\n", "")

    private fun repo(dir: File) = File(dir, "repo")

    /** [modules] by name, each a build script and its sources, committed with build outputs ignored. */
    private fun project(dir: File, vararg modules: Pair<String, List<Pair<String, String>>>): File {
        val repo = repo(dir).apply { mkdirs() }
        File(repo, "settings.gradle.kts").writeText(
            "rootProject.name = \"trial\"\n" + modules.joinToString("\n") { "include(\"${it.first}\")" } + "\n"
        )
        modules.forEach { (name, files) ->
            files.forEach { (path, content) ->
                File(repo, "$name/$path").apply { parentFile.mkdirs() }.writeText(content)
            }
        }
        File(repo, "README.md").writeText("trial fixture\n")
        File(repo, ".gitignore").writeText("build/\n")
        git(repo, "init")
        commit(repo, "base")
        return repo
    }

    private fun module(vararg sources: Pair<String, String>, script: String = plainBuild) =
        listOf("build.gradle.kts" to script) + sources

    private fun trialArgs(dir: File, vararg extra: String) = arrayOf(
        "-I", initScriptUnderTest(dir).absolutePath, "--continue",
        "--project-cache-dir", File(dir, "cache").absolutePath, "-Pyoriwake.trial", "yoriwakeTrial", *extra,
    )

    private fun status(repo: File): String =
        ProcessBuilder("git", "status", "--porcelain", "--untracked-files=all").directory(repo)
            .redirectErrorStream(true).start().let { p -> p.inputStream.bufferedReader().readText().also { p.waitFor() } }

    private fun trialJson(repo: File) = File(repo, "build/yoriwake-trial/trial.json").readText()

    @Test
    fun `a trial records every test task, writes its verdict and leaves the tree as it was`(@TempDir dir: File) {
        val repo = project(
            dir,
            "alpha" to module(oneClass, oneTest),
            "beta" to module(secondClass, secondTest),
            "gamma" to module(oneClass),
        )

        val output = runner(repo, *trialArgs(dir)).build().output

        assertContains(output, ":alpha:test: recorded (1 tests)")
        assertContains(output, ":beta:test: recorded (1 tests)")
        assertContains(output, ":gamma:test: no-tests")
        assertContains(output, "2 recorded, 0 declined, 0 not recorded, 1 no tests")
        assertTrue(output.trimEnd().lines().any { it.endsWith("TRIAL: PASS") })
        assertContains(trialJson(repo), "\"pass\": true")
        val markdown = File(repo, "build/yoriwake-trial/trial.md").readText()
        assertFalse('%' in markdown, "the trial printed a share: $markdown")
        assertEquals("", status(repo), "the trial left the working tree changed")
        assertFalse(File(repo, ".gradle").exists(), "the trial wrote a project cache into the tree")
    }

    @Test
    fun `a second trial runs every test task again, even from a warm build cache`(@TempDir dir: File) {
        val repo = project(dir, "alpha" to module(oneClass, oneTest))
        runner(repo, *trialArgs(dir, "--build-cache")).build()

        val second = runner(repo, *trialArgs(dir, "--build-cache")).build()

        assertEquals(org.gradle.testkit.runner.TaskOutcome.SUCCESS, second.task(":alpha:test")?.outcome)
        assertContains(second.output, ":alpha:test: recorded (1 tests)")
        assertContains(second.output, "TRIAL: PASS")
    }

    @Test
    fun `a failing test still ends in a verdict, and the task still recorded`(@TempDir dir: File) {
        val failing = "src/test/java/dev/sample/FailsTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class FailsTest {
                @Test void fails() { assertEquals(3, new Alpha().twice(1)); }
            }
        """.trimIndent()
        val repo = project(dir, "alpha" to module(oneClass, oneTest, failing))

        val result = runner(repo, *trialArgs(dir)).buildAndFail()

        assertEquals(org.gradle.testkit.runner.TaskOutcome.SUCCESS, result.task(":yoriwakeTrialReport")?.outcome)
        assertContains(result.output, ":alpha:test: recorded (2 tests, 1 failed)")
        assertContains(result.output, "TRIAL: PASS")
        assertContains(trialJson(repo), "\"testsFailed\": 1")
    }

    @Test
    fun `a task whose JaCoCo the host turned off is not counted as recorded`(@TempDir dir: File) {
        val script = plainBuild.replace("    java\n", "    java\n    jacoco\n") +
            "\ntasks.test { extensions.getByType(JacocoTaskExtension::class.java).isEnabled = false }\n"
        val repo = project(dir, "alpha" to module(oneClass, oneTest, script = script))

        val output = runner(repo, *trialArgs(dir)).buildAndFail().output

        assertFalse(":alpha:test: recorded" in output, output)
        assertContains(output, "0 recorded")
        assertContains(output, "TRIAL: FAIL")
    }

    @Test
    fun `a second trial whose test task never got to its tests does not pass on the first trial's map`(@TempDir dir: File) {
        val script = plainBuild + """

            tasks.test {
                val stop = project.hasProperty("stopTests")
                doFirst { if (stop) throw GradleException("stopped before the tests") }
            }
        """.trimIndent()
        val repo = project(dir, "alpha" to module(oneClass, oneTest, script = script))
        assertContains(runner(repo, *trialArgs(dir)).build().output, "TRIAL: PASS")

        val output = runner(repo, *trialArgs(dir, "-PstopTests")).buildAndFail().output

        assertContains(output, ":alpha:test: not-recorded")
        assertContains(output, "TRIAL: FAIL")
    }

    @Test
    fun `a test task that did not run because a task it depends on failed is not counted as having no tests`(@TempDir dir: File) {
        val script = plainBuild + """

            val broken = tasks.register("broken") { doLast { throw GradleException("broken") } }
            tasks.test { dependsOn(broken) }
        """.trimIndent()
        val repo = project(dir, "alpha" to module(oneClass, oneTest), "beta" to module(secondClass, secondTest, script = script))

        val output = runner(repo, *trialArgs(dir)).buildAndFail().output

        assertContains(output, ":alpha:test: recorded")
        assertContains(output, ":beta:test: not-recorded not-run")
        assertContains(output, "TRIAL: FAIL")
    }

    @Test
    fun `a test task registered in the build's own afterEvaluate is judged too`(@TempDir dir: File) {
        val script = plainBuild + """

            afterEvaluate {
                tasks.register<Test>("late") {
                    useJUnitPlatform()
                    testClassesDirs = sourceSets["test"].output.classesDirs
                    classpath = sourceSets["test"].runtimeClasspath
                }
            }
        """.trimIndent()
        val repo = project(dir, "alpha" to module(oneClass, oneTest, script = script))

        val output = runner(repo, *trialArgs(dir)).build().output

        assertContains(output, ":alpha:test: recorded")
        assertContains(output, ":alpha:late: recorded")
    }

    @Test
    fun `a trial asked for with selection, or without the init script, fails saying how to run it`(@TempDir dir: File) {
        val repo = project(dir, "alpha" to module(oneClass, oneTest))

        val withSelect = runner(repo, *trialArgs(dir, "-Pyoriwake.select")).buildAndFail().output
        assertContains(withSelect, "does not take -Pyoriwake.select")

        val applied = minimalBuild
        File(repo, "alpha/build.gradle.kts").writeText(applied)
        commit(repo, "apply the plugin")
        val noScript = runner(
            repo, "--project-cache-dir", File(dir, "cache").absolutePath, "-Pyoriwake.trial", "test",
        ).buildAndFail().output
        assertContains(noScript, "runs through the init script")
    }

    @Test
    fun `a module whose test tasks the plugin cannot be applied to is not wired, and fails a trial alone`(@TempDir dir: File) {
        val script = """
            plugins { `java-base` }
            tasks.register<Test>("integration")
        """.trimIndent()
        val repo = project(dir, "alpha" to module(script = script))

        val output = runner(repo, *trialArgs(dir)).buildAndFail().output

        assertContains(output, "NOT configured here")
        assertContains(output, ":alpha:integration: not-recorded not-wired")
        assertContains(output, "TRIAL: FAIL")
    }

    @Test
    fun `a module whose tests do not compile still gets a verdict under --continue`(@TempDir dir: File) {
        val broken = "src/test/java/dev/sample/BrokenTest.java" to "package dev.sample; class BrokenTest { void x() { nope(); } }"
        val repo = project(dir, "alpha" to module(oneClass, oneTest), "beta" to module(secondClass, broken))

        val output = runner(repo, *trialArgs(dir)).buildAndFail().output

        assertContains(output, ":alpha:test: recorded")
        assertContains(output, ":beta:test: not-recorded not-run")
        assertContains(output, "TRIAL: FAIL")
    }

    @Test
    fun `a task Develocity selects for is declined, and a trial of it alone fails saying so`(@TempDir dir: File) {
        val script = plainBuild.replace(
            "tasks.test { useJUnitPlatform() }",
            """
            class StandInFeature(val enabled: Property<Boolean>)
            class StandInDevelocity(val testDistribution: StandInFeature, val predictiveTestSelection: StandInFeature)
            tasks.test {
                useJUnitPlatform()
                val flag = { objects.property(Boolean::class.java).convention(false) }
                val develocity = StandInDevelocity(StandInFeature(flag()), StandInFeature(flag()))
                extensions.add("develocity", develocity)
                develocity.predictiveTestSelection.enabled.set(true)
            }
            """.trimIndent(),
        )
        val repo = project(dir, "alpha" to module(oneClass, oneTest, script = script))

        val output = runner(repo, *trialArgs(dir)).buildAndFail().output

        assertContains(output, ":alpha:test: declined develocity-test-selection")
        assertContains(output, "TRIAL: FAIL (no task recorded; declined: :alpha:test develocity-test-selection)")
    }

    @Test
    fun `a trial that changes the working tree fails, naming each path, one already dirty included`(@TempDir dir: File) {
        val writes = "src/test/java/dev/sample/WritesTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            class WritesTest {
                @Test void writes() throws Exception {
                    java.nio.file.Files.writeString(java.nio.file.Path.of("src/test/resources/out.txt"), "x");
                    java.nio.file.Files.writeString(java.nio.file.Path.of("..", "README.md"), "rewritten\n");
                }
            }
        """.trimIndent()
        val repo = project(dir, "alpha" to module(oneClass, writes, "src/test/resources/keep.txt" to "k"))
        File(repo, "README.md").writeText("edited before the trial\n")

        val output = runner(repo, *trialArgs(dir)).buildAndFail().output

        assertContains(output, "the trial changed the working tree: README.md, alpha/src/test/resources/out.txt")
    }

    @Test
    fun `a trial refuses up front when it could not leave the tree clean`(@TempDir dir: File) {
        val repo = project(dir, "alpha" to module(oneClass, oneTest))
        val script = initScriptUnderTest(dir).absolutePath

        val noCacheDir = runner(repo, "-I", script, "-Pyoriwake.trial", "yoriwakeTrial").buildAndFail().output
        assertContains(noCacheDir, "--project-cache-dir <a directory outside")
        assertContains(noCacheDir, "-Pyoriwake.trial yoriwakeTrial")

        File(repo, ".gitignore").writeText("")
        commit(repo, "unignore")
        val notIgnored = runner(repo, *trialArgs(dir)).buildAndFail().output
        assertContains(notIgnored, "neither ignored by git nor outside the work tree")
        assertContains(notIgnored, "alpha/build")
        assertFalse(File(repo, "alpha/build").exists(), "the trial built before refusing")
    }

    @Test
    fun `under Isolated Projects the trial fails with the reason instead of a missing task`(@TempDir dir: File) {
        val repo = project(dir, "alpha" to module(oneClass, oneTest), "beta" to module(secondClass, secondTest))
        File(repo, "gradle.properties").writeText(
            "org.gradle.unsafe.isolated-projects=true\norg.gradle.isolated-projects=true\n"
        )
        File(repo, ".gitignore").writeText("build/\ngradle.properties\n")

        val output = runner(repo, *trialArgs(dir)).buildAndFail().output

        assertContains(output, "Isolated Projects is enabled")
        assertContains(output, "The trial needs the same reads, so it cannot run either.")
    }
}
