package io.github.zeuspizza.yoriwake.gradle

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A selecting run over an edit nothing compiled says so, and its answer is no pass. The edit Gradle misses on
 * a Mac cannot be made on purpose: leaving the compile task out with `-x` leaves the same files behind.
 */
class UncompiledSourcesFunctionalTest : FunctionalTestSupport() {

    private val lib = "lib/src/main/java/dev/lib/Lib.java"
    private val alpha = "app/${oneClass.first}"
    private val both = arrayOf(":app:test", ":app:moreTest")
    private val uncompiled = arrayOf("-x", ":lib:compileJava", "-x", ":app:compileJava")

    private fun lib(body: String) = "package dev.lib;\npublic class Lib { public int one() { $body } }\n"

    private fun alpha(body: String) = "package dev.sample;\npublic class Alpha { public int twice(int n) { $body } }\n"

    /** `app` on the jar of `lib`, with two test tasks, recorded and committed. */
    private fun recorded(dir: File) {
        build(
            dir,
            "lib/build.gradle.kts" to "plugins { `java-library` }\n",
            lib to lib("return 1;"),
            "app/build.gradle.kts" to minimalBuild + """

                dependencies { implementation(project(":lib")) }
                val moreTest by tasks.registering(Test::class) {
                    testClassesDirs = sourceSets.test.get().output.classesDirs
                    classpath = sourceSets.test.get().runtimeClasspath
                    useJUnitPlatform()
                }
                if (providers.gradleProperty("alwaysRuns").isPresent) tasks.test { outputs.upToDateWhen { false } }
            """.trimIndent(),
            alpha to alpha("return n * 2;"),
            "app/${oneTest.first}" to oneTest.second,
            "app/src/test/java/dev/sample/LibTest.java" to """
                package dev.sample;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class LibTest {
                    @Test void passes() { assertEquals(1, new dev.lib.Lib().one()); }
                }
            """.trimIndent(),
        )
        File(dir, "settings.gradle.kts").appendText("\ninclude(\"lib\", \"app\")\nbuildCache { local { directory = file(\".gradle/build-cache\") } }\n")
        committed(dir)
        runner(dir, *both).build()
    }

    private fun write(dir: File, path: String, text: String) = File(dir, path).writeText(text)

    private fun select(dir: File, vararg arguments: String) = runner(dir, *arguments, "-Pyoriwake.select").build()

    /** The sources the run said nothing compiled, a line for each task that said it. */
    private fun named(output: String): List<String> =
        output.lines().mapNotNull { Regex("""\[yoriwake] \S+: no test of this task ran a change that nothing has compiled: (.+?)\. Gradle took""").find(it)?.groupValues?.get(1) }

    private fun lastRuns(dir: File) = File(dir, ".gradle/yoriwake").walk().filter { it.name == "last-run.json" }.map(File::readText).toList()

    @Test
    fun `an edit nothing compiled is named, and the run does not pass for one that tested it`(@TempDir dir: File) {
        recorded(dir)

        // The first edit since the recording, in the tested module and in one whose jar it loads.
        write(dir, lib, lib("return 7;"))
        write(dir, alpha, alpha("return 7;"))
        val first = select(dir, *both, *uncompiled)
        assertEquals(listOf("$alpha, $lib"), named(first.output), "once in a build: ${first.output}")
        assertEquals(2, lastRuns(dir).size)
        lastRuns(dir).forEach {
            assertContains(it, "\"taskPassed\": false")
            assertContains(it, "It ran without a change to a source that nothing has compiled.")
            assertContains(it, "{ \"kind\": \"source-not-compiled\", \"detail\": \"$lib\" }")
        }

        // The next, once one was compiled. Started again, the test task is up to date.
        write(dir, lib, lib("return 0 + 1;"))
        write(dir, alpha, alpha("return n + n;"))
        val compiled = select(dir, *both)
        assertEquals(emptyList(), named(compiled.output), compiled.output)
        lastRuns(dir).forEach { assertContains(it, "\"taskPassed\": true") }
        write(dir, alpha, alpha("return 8;"))
        for (again in listOf(false, true)) {
            val second = select(dir, *both, *uncompiled)
            if (again) assertContains(second.output, "onfiguration cache entry reused")
            assertEquals(if (again) TaskOutcome.UP_TO_DATE else TaskOutcome.SUCCESS, second.task(":app:test")?.outcome, second.output)
            assertEquals(listOf(alpha), named(second.output), second.output)
            assertEquals(2, lastRuns(dir).count { "\"taskPassed\": false" in it })
        }

        // Where nothing asks the task's other conditions, and without the configuration cache.
        for (flags in listOf(arrayOf("--rerun-tasks"), arrayOf("-PalwaysRuns", "--no-configuration-cache"))) {
            val again = runner(dir).withArguments(":app:test", *uncompiled, *flags, "-Pyoriwake.select", "--stacktrace", "--no-watch-fs").build()
            assertEquals(TaskOutcome.SUCCESS, again.task(":app:test")?.outcome, again.output)
            assertEquals(listOf(alpha), named(again.output), again.output)
            assertEquals(2, lastRuns(dir).count { "\"taskPassed\": false" in it })
        }

        fun answerFile() = File(dir, ".gradle/yoriwake").listFiles()!!.single { it.name.startsWith("app-test-") }.resolve("raw/last-run.json")
        fun answer() = answerFile().readText()
        // An edit taken back is no change since the recording, and its classes are still of the edit.
        write(dir, alpha, alpha("return n * 2;"))
        assertEquals(listOf(alpha), named(select(dir, ":app:test", *uncompiled).output))
        // A recording does not look, and says nothing of what the last run named.
        write(dir, alpha, alpha("return n + n;"))
        runner(dir, ":app:test", "--rerun").build()
        assertContains(answer(), "\"taskPassed\": true")

        // Compiled at last, a comment leaves the classes as they were and the task up to date.
        write(dir, alpha, alpha("return n + n;") + "// said\n")
        assertEquals(listOf(alpha), named(select(dir, ":app:test", *uncompiled).output))
        assertContains(answer(), "source-not-compiled")
        val told = select(dir, ":app:test")
        assertEquals(TaskOutcome.UP_TO_DATE, told.task(":app:test")?.outcome, told.output)
        assertFalse(answerFile().exists(), "the last answer says that nothing compiled it")
    }

    @Test
    fun `an edit that was compiled, whoever did, and a source saved again are not named`(@TempDir dir: File) {
        recorded(dir)
        val quiet = { step: String, flags: List<String> ->
            val run = select(dir, *both, *flags.toTypedArray())
            assertEquals(emptyList(), named(run.output), "$step: ${run.output}")
            assertFalse(lastRuns(dir).any { "source-not-compiled" in it }, step)
        }

        // The classes keep every byte, as a comment is not in them.
        write(dir, lib, lib("return 1;") + "// said\n")
        write(dir, alpha, alpha("return n * 2;") + "// said\n")
        runner(dir, ":app:classes").build()
        quiet("a comment another build compiled", emptyList())
        listOf(lib, alpha).forEach { path -> File(dir, path).let { assertTrue(it.setLastModified(System.currentTimeMillis())) } }
        quiet("saved again", emptyList())

        write(dir, alpha, alpha("return n + n;"))
        quiet("compiled by the run", listOf("--build-cache"))
        runner(dir, ":lib:clean", ":app:clean").build()
        quiet("classes from the build cache", listOf("--build-cache"))
        write(dir, alpha, alpha("return n * 2;"))
        quiet("the edit taken back", emptyList())
    }
}
