package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The line after a run whose tests were named with `--tests`: that others ran the changed classes too. */
class LeftOutTestsFunctionalTest : FunctionalTestSupport() {

    /** Reaches Alpha as AlphaTest does. */
    private val routerTest = "src/test/java/dev/sample/RouterTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertTrue;
        class RouterTest { @Test void routes() { assertTrue(new Alpha().twice(1) > 0); } }
    """.trimIndent()

    private val line = "[yoriwake] :test: beside the tests that ran here, at least 1 recorded test ran classes that changed since the map was " +
        "recorded, in RouterTest. To let yoriwake choose the tests for the change: ./gradlew :test -Pyoriwake.select."
    private val any = "beside the tests that ran here"

    private fun recorded(dir: File, buildScript: String = minimalBuild, vararg more: Pair<String, String> = arrayOf(oneTest, secondTest, routerTest)) {
        build(dir, "build.gradle.kts" to buildScript, oneClass, secondClass, *more)
        committed(dir)
        runner(dir, "test").build()
    }

    private fun alpha(dir: File, body: String) =
        File(dir, "src/main/java/dev/sample/Alpha.java").writeText("package dev.sample;\npublic class Alpha { public int twice(int n) { return $body; } }\n")

    /** The map's files but those every run writes of itself: its decisions, its start, what its task is. */
    private fun map(dir: File) = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory).let { map ->
        map.listFiles()!!.filter { it.isFile && !it.name.startsWith("decisions.tsv") && it.name !in setOf("capture-head.pending", "task-facts") }.associate { it.name to it.readBytes().toList() }
    }

    private val named = arrayOf("test", "--tests", "*AlphaTest")

    @Test
    fun `a run of one test names the other that ran the changed class, and follows a later edit`(@TempDir dir: File) {
        recorded(dir)
        val before = map(dir)
        assertFalse(any in runner(dir, *named, "--rerun").build().output, "nothing changed")
        alpha(dir, "n + n")
        assertContains(runner(dir, *named).build().output, line)
        val again = runner(dir, *named).build().output
        assertFalse(any in again, "nothing ran: $again")

        // From the stored configuration, which knows neither edit.
        File(dir, "src/main/java/dev/sample/Beta.java").appendText("// edited\n")
        alpha(dir, "n * 2")
        val reused = runner(dir, *named, "--rerun").build().output
        assertContains(reused, "Reusing configuration cache")
        assertFalse("in RouterTest." in reused, reused)
        assertContains(reused, "at least 2 recorded tests")

        assertFalse(any in runner(dir, "test", "--tests", "*AlphaTest", "--tests", "*RouterTest", "--tests", "*BetaTest").build().output, "each of them ran")
        assertEquals(before, map(dir), "a run of named tests leaves the map alone")
    }

    /** Both commands somebody is told to run, by this line and by a query. */
    @Test
    fun `the command it names, and a query's, select in a build whose properties configure it on demand`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        val whole = "-Dorg.gradle.configureondemand=false"
        build(dir, "build.gradle.kts" to "$minimalBuild\ntasks.test { setForkEvery(1) }\n", "gradle.properties" to "org.gradle.configureondemand=true\n", oneClass, secondClass, oneTest, secondTest, routerTest)
        committed(dir)
        runner(dir, "test", whole).build()
        alpha(dir, "n + n")

        val told = runner(dir, *named, whole).build().output.lines().single { any in it }.substringAfter("for the change: ").substringBefore(". Other")
        val answers = File(root, "query")
        runner(dir, "yoriwakeQuery", "--output-dir=${answers.absolutePath}", whole).build()
        val answer = answers.listFiles()!!.single { it.name.startsWith("test-") }.readText()

        assertEquals("./gradlew :test -Pyoriwake.select $whole", told)
        assertContains(answer, "\"runCommand\": \"$told\"")
        val selecting = runner(dir, *told.split(' ').drop(1).toTypedArray(), "--rerun").build().output
        assertFalse("declined" in selecting, selecting)
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.RouterTest"), ranTests(dir), selecting)
    }

    @Test
    fun `it changes nothing, and the setting or a failure leaves it out`(@TempDir dir: File) {
        recorded(dir)
        alpha(dir, "n + n")
        assertContains(runner(dir, *named).build().output, line)
        val with = map(dir)
        assertFalse(any in runner(dir, *named, "--rerun", "-Pyoriwake.namedTestsHint=false").build().output)
        assertEquals(with, map(dir))

        // A selecting run gives way to the names, and says beside the line that it verified nothing.
        val selecting = runner(dir, *named, "--rerun", "-Pyoriwake.select").build().output
        assertContains(selecting, line)
        assertContains(selecting, "This does not verify the change.")

        alpha(dir, "n + 7")
        val failed = runner(dir, *named).buildAndFail().output
        assertFalse(any in failed, failed)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { ignoreFailures = true }\nyoriwake { namedTestsHint = true }\n")
        assertFalse(any in runner(dir, *named).build().output)
        alpha(dir, "n + n")
        assertContains(runner(dir, *named).build().output, line)
        File(dir, "build.gradle.kts").appendText("\nyoriwake { namedTestsHint = false }\n")
        assertFalse(any in runner(dir, *named, "--rerun").build().output)
        assertContains(runner(dir, *named, "--rerun", "-Pyoriwake.namedTestsHint").build().output, line, message = "the command line wins")
    }

    @Test
    fun `a source directory of the build's own counts, and a test switched off since does not`(@TempDir dir: File) {
        val own = minimalBuild + "\nsourceSets.main { java.srcDir(\"code\") }\n"
        build(dir, "build.gradle.kts" to own, "code/dev/sample/Alpha.java" to oneClass.second, secondClass, oneTest, secondTest, routerTest)
        committed(dir)
        runner(dir, "test").build()
        File(dir, "code/dev/sample/Alpha.java").writeText("package dev.sample;\npublic class Alpha { public int twice(int n) { return n + n; } }\n")
        assertContains(runner(dir, *named).build().output, line)
        File(dir, "src/test/java/dev/sample/RouterTest.java").writeText(routerTest.second.replace("@Test void", "@org.junit.jupiter.api.Disabled @Test void"))
        val both = runner(dir, "test", "--tests", "*AlphaTest", "--tests", "*RouterTest").build().output
        assertFalse(any in both, both)
        assertFalse(any in runner(dir, *named, "--rerun").build().output, "the command would not run it either")
    }

    @Test
    fun `without a map, or with a filter nobody typed, nothing is said`(@TempDir dir: File) {
        recorded(dir)
        alpha(dir, "n + n")
        assertContains(runner(dir, *named).build().output, line)
        // As an IDE adds the tests it was asked to run.
        val added = """

            gradle.taskGraph.whenReady { if (providers.gradleProperty("added").isPresent) tasks.test.get().filter.includeTestsMatching("*AlphaTest") }
        """.trimIndent()
        File(dir, "build.gradle.kts").appendText("\n$added\n")
        assertFalse(any in runner(dir, "test", "-Padded").build().output)
        File(dir, ".gradle/yoriwake").deleteRecursively()
        assertFalse(any in runner(dir, *named, "--rerun").build().output)
    }

    @Test
    fun `plain JUnit 4 and TestNG tests are told by their own ids`(@TempDir dir: File) {
        for ((name, script, annotation) in listOf(
            Triple("junit4", junit4Build, "org.junit.Test"),
            Triple("testng", junit4Build.replace("useJUnit()", "useTestNG()").replace(Regex("junit:junit:[0-9.]+"), "org.testng:testng:7.10.2"), "org.testng.annotations.Test"),
        )) {
            fun test(name: String) = "src/test/java/dev/sample/$name.java" to
                "package dev.sample;\npublic class $name { @$annotation public void t() { if (new Alpha().twice(1) < 1) throw new AssertionError(); } }\n"
            val project = File(dir, name).apply { mkdirs() }
            recorded(project, script, test("AlphaTest"), test("RouterTest"))
            alpha(project, "n + n")
            val output = runner(project, *named).build().output
            assertContains(output, line)
            assertTrue(output.indexOf(line) == output.lastIndexOf(line))
        }
    }
}
