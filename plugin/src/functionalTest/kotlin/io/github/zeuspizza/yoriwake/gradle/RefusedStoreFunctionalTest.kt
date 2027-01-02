package io.github.zeuspizza.yoriwake.gradle

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** That each Gradle on the plugin's list keeps a result out of the build cache once its tests ran, which it does by a method of its own. */
class RefusedStoreFunctionalTest : FunctionalTestSupport() {

    private val listed = Regex("TESTED = setOf\\((.*)\\)")
        .find(File("../plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/RefusedStore.kt").readText())!!
        .groupValues[1].split(", ").map { it.trim('"') }
        // Gradle 8 does not run on a later Java.
        .filter { !it.startsWith("8.") || Runtime.version().feature() <= 24 }

    private val source = "beta/src/main/java/dev/beta/Max.java"
    private fun text(n: Int) = "package dev.beta;\nclass Max { int n = $n; }\n"

    /** `:app` has a test the look before the run does not see will run, and `:plain` none. */
    private fun project(dir: File) {
        dir.mkdirs()
        val module = minimalBuild
        build(
            dir, "app/build.gradle.kts" to "$module\nyoriwake { alwaysRun.add(\"*Contract*\") }\n", "plain/build.gradle.kts" to module, "beta/build.gradle.kts" to "plugins { java }\n",
            source to text(1),
            "app/${oneClass.first}" to oneClass.second, "plain/${oneClass.first}" to oneClass.second,
            "plain/src/test/java/dev/sample/PlainTest.java" to "package dev.sample;\nclass PlainTest { @org.junit.jupiter.api.Test void passes() {} }\n",
            "app/src/test/java/dev/sample/PinnedTest.java" to "package dev.sample;\nclass PinnedTest extends Contract { }\n",
            "app/src/test/java/dev/sample/Contract.java" to """
                package dev.sample;
                import java.nio.file.*;
                import org.junit.jupiter.api.*;
                abstract class Contract {
                    @Nested class Inner {
                        @Test void isNotFour() throws Exception {
                            if (Files.readString(Path.of(String.join("/", "..", "beta", "src", "main", "java", "dev", "beta", "Max.java"))).contains("n = 4")) throw new AssertionError();
                        }
                    }
                }
            """.trimIndent(),
        )
        File(dir, "settings.gradle.kts").writeText(
            "rootProject.name = \"sample\"\ninclude(\"app\", \"plain\", \"beta\")\nbuildCache { local { directory = rootDir.resolveSibling(\"cache\") } }\n",
        )
        committed(dir)
    }

    private fun BuildResult.outcomes() = listOf(task(":app:test")?.outcome, task(":plain:test")?.outcome)

    @Test
    fun `a result refused after its tests ran is taken neither in the same checkout nor in a clean one`(@TempDir root: File) {
        assertTrue(listed.size > 1, "$listed")
        val wrong = listed.flatMap { version -> listOf("--configuration-cache", "--no-configuration-cache").map { version to it } }.mapNotNull { (version, cached) ->
            val dir = File(root, "$version$cached/build")
            fun run(vararg args: String) = GradleRunner.create().withProjectDir(dir).withPluginClasspath().withGradleVersion(version)
                .withTestKitDir(FunctionalGradle.testKitDir()).withArguments("test", "--continue", "--build-cache", "--info", cached, "--no-watch-fs", *args).forwardOutput()
            fun push(n: Int, clean: Boolean): BuildResult {
                File(dir, source).writeText(text(n))
                if (clean) listOf("app", "plain", "beta").forEach { File(dir, "$it/build").deleteRecursively() }
                // A clean checkout has no note of a run another one refused.
                if (clean) File(dir, ".gradle/yoriwake-may-run").deleteRecursively()
                return run("-Pyoriwake.select", "-Pyoriwake.base=HEAD").run()
            }
            project(dir)
            run().build()
            val first = push(2, clean = true)
            val outcomes = listOf(first, push(4, clean = true), push(3, clean = true), push(4, clean = false)).map { it.outcomes() }
            val expected = listOf(
                listOf(TaskOutcome.SUCCESS, TaskOutcome.SUCCESS), listOf(TaskOutcome.FAILED, TaskOutcome.FROM_CACHE),
                listOf(TaskOutcome.SUCCESS, TaskOutcome.FROM_CACHE), listOf(TaskOutcome.FAILED, TaskOutcome.SUCCESS),
            )
            when {
                outcomes != expected -> "Gradle $version, $cached: $outcomes"
                "this result stands for no other change, as a test started" !in first.output -> "Gradle $version, $cached, was not refused:\n${first.output}"
                else -> null
            }
        }
        assertEquals(emptyList(), wrong)
    }
}
