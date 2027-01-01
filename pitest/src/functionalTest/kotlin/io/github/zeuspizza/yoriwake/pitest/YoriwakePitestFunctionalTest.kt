package io.github.zeuspizza.yoriwake.pitest

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the Gradle plugin hands PIT, and when PIT is left as the build configures it. */
class YoriwakePitestFunctionalTest {

    private fun PitestBuild.editAlpha(body: String = "n * 3") = edit("src/main/java/dev/demo/Alpha.java", "n * 2", body)

    private fun PitestBuild.mutated() = mutants().keys.map { it.substringBefore(' ') }.toSet()

    @ParameterizedTest
    @MethodSource("io.github.zeuspizza.yoriwake.pitest.Tools#both")
    fun `an answer serves the build that asked for it alone, from the configuration cache too`(tools: Tools, @TempDir dir: File) {
        // Assigned after the plugins, as a build script does, and another plugin of PIT's beside yoriwake's.
        val build = PitestBuild(dir, "demo", tools, extra = "pitest { features = listOf(\"+CLASSLIMIT(limit[1])\") }").recorded()
        build.editAlpha("n + n")

        val first = build.run("pitest", "--configuration-cache").output
        assertEquals(setOf("dev.demo.Alpha"), build.mutated(), first)
        assertEquals(1, build.mutants().size, "the build's own feature is gone: $first")

        build.edit("src/main/java/dev/demo/Beta.java", "n * 2", "n + n")
        val second = build.run("pitest", "--configuration-cache").output
        assertContains(second, "Reusing configuration cache.")
        assertEquals(setOf("dev.demo.Alpha", "dev.demo.Beta"), build.mutated(), second)

        val without = build.run("pitest", "-x", "yoriwakeQueryTest").output
        assertContains(without, "PIT runs as configured: there is no answer at ")
        assertEquals(setOf("Alpha", "Beta", "Gamma", "Delta", "Epsilon").map { "dev.demo.$it" }.toSet(), build.mutated(), without)
    }

    @Test
    fun `PIT's own history plugin keeps its results beside the narrowing`(@TempDir dir: File) {
        val build = PitestBuild(
            dir, "demo", Tools.NEWEST,
            extra = "dependencies { \"pitest\"(\"org.pitest:pitest-history-plugin:0.0.1\") }\npitest { enableDefaultIncrementalAnalysis = true }",
        ).recorded()
        build.editAlpha("n + n")

        build.run("pitest")
        val first = build.mutants()
        val again = build.run("pitest", "--rerun-tasks", "-x", "test").output

        assertEquals(setOf("dev.demo.Alpha"), build.mutated(), again)
        assertEquals(first, build.mutants())
        assertTrue(build.file("build/pitHistory.txt").length() > 0, again)
    }

    @Test
    fun `a change to no class PIT mutates passes with no mutant`(@TempDir dir: File) {
        val build = PitestBuild(dir, "demo", Tools.NEWEST, extra = "pitest { failWhenNoMutations = true }").recorded()
        build.edit("src/test/java/dev/demo/AlphaTest.java", "assertEquals(2,", "assertEquals(1 + 1,")

        val output = build.run("pitest").output

        assertContains(output, " touches no class PIT is configured to mutate, so nothing is mutated; failWhenNoMutations is off for this run")
        assertContains(output, "no mutations found")
    }

    @Test
    fun `a change yoriwake runs everything for, and a setting that leaves out a reaching test, leave PIT as configured`(@TempDir dir: File) {
        val build = PitestBuild(dir, "demo", Tools.NEWEST).recorded()
        build.editAlpha()

        assertContains(
            build.fail("pitest", "-Pyoriwake.narrowLineOnlyChanges", "-Pmutated=dev.demo.Gamma", "--rerun-tasks", "-x", "test").output,
            "PIT runs as configured: the build sets narrowLineOnlyChanges",
        )
        build.write("build.gradle.kts", build.file("build.gradle.kts").readText() + "\ntasks.test { systemProperty(\"a\", \"b\") }\n")
        assertContains(build.fail("pitest", "-Pmutated=dev.demo.Gamma").output, "PIT runs as configured: a selecting run would run every test: ")
    }

    @Test
    fun `classes of elsewhere that PIT mutates, and the feature turned off, leave PIT as configured`(@TempDir dir: File) {
        val build = PitestBuild(
            dir, "demo", Tools.NEWEST,
            extra = "pitest { if (project.hasProperty(\"other\")) additionalMutableCodePaths = setOf(file(\"lib/classes\")) else features = listOf(\"-yoriwake\") }",
        ).recorded()
        build.editAlpha("n + n")

        assertContains(build.run("pitest", "-Pother").output, "PIT runs as configured: PIT mutates ")
        val off = build.run("pitest").output
        assertFalse("[yoriwake] PIT" in off, off)
        assertEquals(5, build.mutated().size, off)
    }

    @Test
    fun `it names the plugin it misses`(@TempDir dir: File) {
        val build = PitestBuild(dir, "demo", Tools.NEWEST)
        build.edit("build.gradle.kts", "id(\"info.solidsoft.pitest\") version \"${Tools.NEWEST.pitestPlugin}\"", "")
        build.write("build.gradle.kts", build.file("build.gradle.kts").readText().replace(Regex("(?s)\\n\\s*pitest \\{.*"), "\n"))

        val output = build.fail("help").output

        assertContains(output, "does not apply info.solidsoft.pitest")
        assertFalse("NullPointerException" in output)
        assertTrue(output.isNotEmpty())
    }
}
