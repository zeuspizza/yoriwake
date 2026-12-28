package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `yoriwakeSurvey` and `yoriwakeRank`: reports read from the map a real run left. */
class MapReportFunctionalTest : FunctionalTestSupport() {

    /** Reaches Beta too, takes long, and fails while a file says so. */
    private val slowTest = "src/test/java/dev/sample/SlowTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Disabled;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class SlowTest {
            @Test void sleeps() throws Exception {
                Thread.sleep(400);
                assertEquals(3, new Helper().beta().thrice(1));
                assertEquals(false, new java.io.File("build/break").exists());
            }
            @Disabled @Test void notNow() {}
        }
    """.trimIndent()

    private val helper = "src/test/java/dev/sample/Helper.java" to """
        package dev.sample;
        class Helper { Beta beta() { return new Beta(); } }
    """.trimIndent()

    private fun recorded(dir: File) {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest, helper, slowTest)
        committed(dir)
        runner(dir, "test").build()
    }

    private fun report(dir: File, kind: String, extension: String = "md") = File(dir, "build/reports/yoriwake/$kind/test.$extension").readText()

    /** The section of [text] under [title]. */
    private fun section(text: String, title: String) = text.split("## $title\n").also { assertEquals(2, it.size, "no list \"$title\" in $text") }[1].substringBefore("\n## ")

    @Test
    fun `both reports read a recorded map, run no test, leave the map alone and answer again from the configuration cache`(@TempDir dir: File) {
        recorded(dir)
        val maps = File(dir, ".gradle/yoriwake")
        fun mapFiles() = maps.walkTopDown().filter(File::isFile).associate { it.relativeTo(maps).path to it.readBytes().toList() }
        val before = mapFiles()
        // No XML report of a test comes back once deleted, unless a test runs.
        assertTrue(File(dir, "build/test-results").deleteRecursively())

        val output = runner(dir, "yoriwakeSurveyTest", "yoriwakeRankTest").build().output

        assertContains(output, "[yoriwake] :test: survey written to ")
        assertContains(output, "[yoriwake] :test: ranking written to ")
        assertEquals(before, mapFiles())
        assertFalse(File(dir, "build/test-results").exists(), "a report ran the tests")

        val survey = report(dir, "survey")
        assertFalse("not compiled here" in survey, survey)
        val alone = section(survey, "Classes one test ran")
        assertContains(alone, "| `dev.sample.Alpha` | `dev.sample.AlphaTest.passes()` |")
        for (kept in listOf("dev.sample.Beta`", "Helper", "| `dev.sample.AlphaTest`")) assertFalse(kept in alone, alone)
        val shared = section(survey, "Tests with no class of their own")
        assertContains(shared, "| `dev.sample.BetaTest.passes()` | 1 | 2 |")
        assertContains(shared, "| `dev.sample.SlowTest.sleeps()` | 1 | 2 |")
        assertContains(section(survey, "Tests with no coverage recorded"), "| `dev.sample.SlowTest.notNow()` | no duration | 1 of 1 |")
        assertContains(section(survey, "Slowest tests behind each class"), "| `dev.sample.Beta` | 2 | `dev.sample.SlowTest.sleeps()` ")

        val rank = report(dir, "rank")
        val rows = section(rank, "Slowest tests").lines().filter { it.startsWith("| `") }
        assertTrue(rows.first().startsWith("| `dev.sample.SlowTest.sleeps()` |"), rank)
        assertEquals(3, rows.size, rank)
        assertContains(rank, "which are not ranked: 1.")
        assertContains(rank, "the test JVMs that ran the tests took ")
        assertContains(section(rank, "Tests that failed"), "None is listed by the last run")

        val again = runner(dir, "yoriwakeSurveyTest", "yoriwakeRankTest").build().output
        assertContains(again, "Configuration cache entry reused")
        assertContains(again, "[yoriwake] :test: ranking written to ")
        assertEquals(survey, report(dir, "survey"))
    }

    @Test
    fun `asked for beside the tests, a report reads what they leave`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest)
        committed(dir)

        val output = runner(dir, "clean", "yoriwakeSurveyTest", "test").build().output

        assertContains(output, "[yoriwake] :test: survey written to ")
        assertContains(section(report(dir, "survey"), "Classes one test ran"), "| `dev.sample.Alpha` |")
    }

    @Test
    fun `a failure of a selecting run is listed beside what the map holds, and stands until a recording passes`(@TempDir dir: File) {
        recorded(dir)
        changeBeta(dir)
        File(dir, "build/break").writeText("")
        runner(dir, "test", "-Pyoriwake.select").buildAndFail()

        runner(dir, "yoriwakeRankTest").build()
        val failed = section(report(dir, "rank"), "Tests that failed")
        assertTrue(Regex("""\| `dev\.sample\.SlowTest\.sleeps\(\)` \| failed \| \w+ \|""").containsMatchIn(failed), failed)

        File(dir, "build/break").delete()
        commit(dir, "beta")
        runner(dir, "test", "-Pyoriwake.fullRun").build()
        runner(dir, "yoriwakeRankTest").build()
        assertContains(section(report(dir, "rank"), "Tests that failed"), "None is listed by the last run")
    }

    @Test
    fun `the rows of a list are as many as asked for, and no other word is taken`(@TempDir dir: File) {
        recorded(dir)

        runner(dir, "yoriwakeRankTest", "--top=1").build()
        assertEquals(2, Regex("2 more are in the JSON file").findAll(report(dir, "rank")).count())
        assertContains(report(dir, "rank", "json"), "dev.sample.AlphaTest.passes()")

        assertContains(runner(dir, "yoriwakeRankTest", "--top=all").buildAndFail().output, "--top=all is not a number of rows")
    }

    @Test
    fun `without a map each report says how to get one, and declined why none will come`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest)

        val none = runner(dir, "yoriwakeSurveyTest", "yoriwakeRankTest").build().output
        assertEquals(2, Regex("nothing to list, no-map: there is no map yet\\. Run `./gradlew :test`").findAll(none).count(), none)
        assertContains(report(dir, "survey", "json"), "\"status\": \"no-map\"")

        File(dir, "gradle.properties").writeText("org.gradle.unsafe.isolated-projects=true\norg.gradle.isolated-projects=true\n")
        val declined = runner(dir, "yoriwakeSurveyTest", "yoriwakeRankTest").build().output
        assertEquals(2, Regex("nothing to list, isolated-projects: ").findAll(declined).count(), declined)
        assertContains(report(dir, "rank", "json"), "\"status\": \"isolated-projects\"")
    }

    @Test
    fun `a project without a host plugin is told so by both reports`(@TempDir dir: File) {
        build(
            dir,
            "build.gradle.kts" to """
                plugins {
                    base
                    id("io.github.zeuspizza.yoriwake")
                }
                tasks.register<Test>("test") {
                    testClassesDirs = files()
                    classpath = files()
                }
            """.trimIndent(),
        )

        val output = runner(dir, "yoriwakeSurveyTest", "yoriwakeRankTest").build().output

        assertEquals(2, Regex("nothing to list, no-host-plugin: ").findAll(output).count(), output)
    }
}
