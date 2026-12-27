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

    // The cache directory canonical: Gradle locks it by its canonical path but clears it by the path
    // given, so a Windows temp path in 8.3 form has Gradle delete its own open lock file and fail.
    private fun trialArgs(dir: File, vararg extra: String) = arrayOf(
        "-I", initScriptUnderTest(dir).absolutePath, "--continue",
        "--project-cache-dir", File(dir.canonicalFile, "cache").path, "-Pyoriwake.trial", "yoriwakeTrial", *extra,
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
        // Said once for both, and above the verdict, which stays yoriwake's last line.
        assertEquals(1, output.lines().count { "First recording done: 2 tests" in it }, output)
        assertTrue(output.lines().last { it.startsWith("[yoriwake] ") }.endsWith("TRIAL: PASS"), output)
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
            repo, "--project-cache-dir", File(dir.canonicalFile, "cache").path, "-Pyoriwake.trial", "test",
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
    fun `a Kotlin build whose gitignore leaves out the compiler's session directory passes the trial`(@TempDir dir: File) {
        val script = kotlinBuild
            .replace("    jacoco\n", "")
            .replace("    id(\"io.github.zeuspizza.yoriwake\")\n", "")
        val source = "src/main/kotlin/dev/sample/Alpha.kt" to "package dev.sample\n\nclass Alpha { fun twice(n: Int) = n * 2 }\n"
        val test = "src/test/kotlin/dev/sample/AlphaTest.kt" to """
            package dev.sample
            import kotlin.test.Test
            import kotlin.test.assertEquals
            class AlphaTest { @Test fun passes() = assertEquals(2, Alpha().twice(1)) }
        """.trimIndent()
        // Kotlin's project templates ignore `.kotlin/`; this build, like the ones the trial met, does not.
        val repo = project(dir, "alpha" to module(source, test, script = script))

        val output = runner(repo, *trialArgs(dir)).build().output

        assertContains(output, ":alpha:test: recorded (1 tests)")
        assertTrue(output.trimEnd().lines().any { it.endsWith("TRIAL: PASS") }, output)
        assertFalse(".kotlin" in trialJson(repo), trialJson(repo))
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

    /** A convention plugin in a `build-logic` included build, as ktlint keeps its own, and a buildSrc. */
    private fun nestedBuilds(repo: File, ignore: String): File {
        mapOf(
            "settings.gradle.kts" to "pluginManagement { includeBuild(\"build-logic\") }\nrootProject.name = \"trial\"\ninclude(\"alpha\")\n",
            "alpha/build.gradle.kts" to plainBuild.replace("    java\n", "    java\n    id(\"local.convention\")\n"),
            "build-logic/settings.gradle.kts" to "rootProject.name = \"build-logic\"\n",
            "build-logic/build.gradle" to "plugins { id 'groovy-gradle-plugin' }\n",
            "build-logic/src/main/groovy/local.convention.gradle" to "tasks.withType(Test).configureEach { systemProperty 'convention', 'on' }\n",
            "buildSrc/build.gradle.kts" to "plugins { java }\n",
            ".gitignore" to ignore,
        ).forEach { (path, content) -> File(repo, path).apply { parentFile.mkdirs() }.writeText(content) }
        commit(repo, "nested builds")
        return repo
    }

    @Test
    fun `a trial of a build with an included build and a buildSrc passes and leaves the tree as it was`(@TempDir dir: File) {
        val repo = nestedBuilds(project(dir, "alpha" to module(oneClass, oneTest)), "build/\n.gradle/\n")

        val output = runner(repo, *trialArgs(dir)).build().output

        assertContains(output, ":alpha:test: recorded (1 tests)")
        assertTrue(output.trimEnd().lines().any { it.endsWith("TRIAL: PASS") }, output)
        assertEquals("", status(repo), "the trial left the working tree changed")
    }

    @Test
    fun `a file a buildSrc writes into the tree before the root build configures still fails the trial`(@TempDir dir: File) {
        val repo = nestedBuilds(project(dir, "alpha" to module(oneClass, oneTest)), "build/\n.gradle/\n")
        File(repo, "buildSrc/build.gradle.kts").writeText(
            """
            plugins { java }
            val stray = layout.projectDirectory.file("../stray.txt").asFile
            tasks.named("jar") { doLast { stray.writeText("x") } }
            """.trimIndent()
        )
        commit(repo, "buildSrc writes into the tree")

        val output = runner(repo, *trialArgs(dir)).buildAndFail().output

        assertContains(output, "the trial changed the working tree: stray.txt")
    }

    @Test
    fun `a trial refuses when an included build would leave files git sees, naming them`(@TempDir dir: File) {
        // buildSrc stays ignored, so only build-logic can refuse, whichever nested build Gradle configures first.
        val ignore = "/build/\n/.gradle/\n/alpha/build/\n/buildSrc/build/\n/buildSrc/.gradle/\n"
        val repo = nestedBuilds(project(dir, "alpha" to module(oneClass, oneTest)), ignore)

        val output = runner(repo, *trialArgs(dir)).buildAndFail().output

        assertContains(output, "neither ignored by git nor outside the work tree")
        assertContains(output, "build-logic/.gradle")
        assertFalse("--project-cache-dir <a directory outside" in output, output)
    }

    @Test
    fun `a trial refuses when buildSrc would leave files git sees, naming them`(@TempDir dir: File) {
        // build-logic stays ignored, so only buildSrc can refuse, whichever nested build Gradle configures first.
        val ignore = "/build/\n/.gradle/\n/alpha/build/\n/build-logic/build/\n/build-logic/.gradle/\n"
        val repo = nestedBuilds(project(dir, "alpha" to module(oneClass, oneTest)), ignore)

        val output = runner(repo, *trialArgs(dir)).buildAndFail().output

        assertContains(output, "neither ignored by git nor outside the work tree")
        assertContains(output, "buildSrc/.gradle")
        assertContains(output, "buildSrc/build")
        assertFalse("--project-cache-dir <a directory outside" in output, output)
        assertFalse(File(repo, "alpha/build").exists(), "the trial built the root before refusing")
    }

    @Test
    fun `a trial of a build whose included build lies outside any git work tree passes`(@TempDir dir: File) {
        val repo = project(dir, "alpha" to module(oneClass, oneTest))
        val outside = File(dir, "outside-logic")
        mapOf(
            "settings.gradle.kts" to "rootProject.name = \"outside-logic\"\n",
            "build.gradle" to "plugins { id 'groovy-gradle-plugin' }\n",
            "src/main/groovy/local.convention.gradle" to "tasks.withType(Test).configureEach { systemProperty 'convention', 'on' }\n",
        ).forEach { (path, content) -> File(outside, path).apply { parentFile.mkdirs() }.writeText(content) }
        val topLevel = ProcessBuilder("git", "rev-parse", "--show-toplevel").directory(outside)
            .redirectErrorStream(true).start().let { p -> p.inputStream.bufferedReader().readText().also { p.waitFor() } to p.exitValue() }
        assertTrue(topLevel.second != 0, "the fixture's included build sits in a git work tree: ${topLevel.first}")
        File(repo, "settings.gradle.kts").writeText(
            "pluginManagement { includeBuild(\"../outside-logic\") }\nrootProject.name = \"trial\"\ninclude(\"alpha\")\n"
        )
        File(repo, "alpha/build.gradle.kts").writeText(plainBuild.replace("    java\n", "    java\n    id(\"local.convention\")\n"))
        commit(repo, "included build outside the work tree")

        val output = runner(repo, *trialArgs(dir)).build().output

        assertContains(output, ":alpha:test: recorded (1 tests)")
        assertTrue(output.trimEnd().lines().any { it.endsWith("TRIAL: PASS") }, output)
        assertEquals("", status(repo), "the trial left the working tree changed")
    }

    @Test
    fun `an included build's own test task is neither wired for the trial nor judged in its verdict`(@TempDir dir: File) {
        val repo = project(dir, "alpha" to module(oneClass, oneTest))
        mapOf(
            "nested-lib/settings.gradle.kts" to "rootProject.name = \"nested-lib\"\n",
            "nested-lib/build.gradle.kts" to plainBuild,
            "nested-lib/${secondClass.first}" to secondClass.second,
            "nested-lib/${secondTest.first}" to secondTest.second,
            ".gitignore" to "build/\n.gradle/\n",
        ).forEach { (path, content) -> File(repo, path).apply { parentFile.mkdirs() }.writeText(content) }
        File(repo, "settings.gradle.kts").appendText("includeBuild(\"nested-lib\")\n")
        commit(repo, "included library build")

        // Asked for by name, so the nested task runs: a nested build has no report to finalize it with.
        val output = runner(repo, *trialArgs(dir, ":nested-lib:test")).build().output

        assertContains(output, "> Task :nested-lib:test")
        assertContains(output, ":alpha:test: recorded (1 tests)")
        assertTrue(output.trimEnd().lines().any { it.endsWith("TRIAL: PASS") }, output)
        val row = Regex("""\[yoriwake] :nested-lib:test: (recorded|declined|not-recorded|no-tests)""")
        assertFalse(row.containsMatchIn(output), output)
        assertFalse("nested-lib" in trialJson(repo), trialJson(repo))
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

    @Test
    fun `in a build configured on demand the trial fails with the reason`(@TempDir dir: File) {
        val repo = project(dir, "alpha" to module(oneClass, oneTest), "beta" to module(secondClass, secondTest))

        val output = runner(repo, *trialArgs(dir), "--configure-on-demand").buildAndFail().output

        assertContains(output, "The trial cannot run here: the build is configured on demand")
        assertContains(output, "-Dorg.gradle.configureondemand=false")
    }
}
