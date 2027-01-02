package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The table of what each setting would change, printed once at the end of the build that records for
 * the first time, and by the doctor. The fixtures' tests take no 30 seconds, so [anyLength] lifts
 * that bound.
 *
 * Each module runs, by class name, T0Test, whose first test uses every class, then a test class for
 * each of the others: all run after an edit to any class, and only two would were each class alone.
 */
class SettingsTableFunctionalTest : FunctionalTestSupport() {

    private val anyLength = "-Dyoriwake.internal.leastTestSeconds=0"

    private val orderedBuild = minimalBuild.replace(
        "tasks.test { useJUnitPlatform() }",
        """
        tasks.test {
            useJUnitPlatform()
            systemProperty("junit.jupiter.testclass.order.default", "org.junit.jupiter.api.ClassOrderer\${'$'}ClassName")
        }
        """.trimIndent(),
    )

    private fun test(name: String, body: String) = "src/test/java/dev/sample/$name.java" to
        "package dev.sample;\nclass $name { @org.junit.jupiter.api.Test void runs() throws Exception { $body } }\n"

    /** [classes] main classes and one test class more, each sleeping [millis]. */
    private fun sources(classes: Int, millis: Int = 0): List<Pair<String, String>> {
        val names = (1..classes).map { "C$it" }
        val sleep = if (millis > 0) "Thread.sleep($millis); " else ""
        return names.map { "src/main/java/dev/sample/$it.java" to "package dev.sample;\npublic class $it { public int one() { return 1; } }\n" } +
            test("T0Test", sleep + names.joinToString(" ") { "new $it().one();" }) +
            names.mapIndexed { i, name -> test("T${i + 1}Test", "${sleep}new $name().one();") }
    }

    private fun single(dir: File, classes: Int = 4, millis: Int = 0, script: String = orderedBuild): File {
        build(dir, "build.gradle.kts" to script, *sources(classes, millis).toTypedArray())
        committed(dir)
        return dir
    }

    /** One build of [modules], by name, each with so many main classes. */
    private fun modules(dir: File, vararg modules: Pair<String, Int>): File {
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"sample\"\n" + modules.joinToString("\n") { "include(\"${it.first}\")" })
        for ((name, classes) in modules) for ((path, text) in sources(classes) + ("build.gradle.kts" to orderedBuild)) {
            File(dir, "$name/$path").apply { parentFile.mkdirs() }.writeText(text)
        }
        committed(dir)
        return dir
    }

    private fun tables(output: String) = output.lines().count { "First recording done" in it }

    private fun yoriwakeLines(output: String) = output.lines().filter { it.startsWith("[yoriwake] ") }

    private fun maps(dir: File) = File(dir, ".gradle/yoriwake").listFiles().orEmpty().filter(File::isDirectory)

    @Test
    fun `the first recording ends with the table, and no later run repeats it`(@TempDir dir: File) {
        single(dir)

        val first = runner(dir, "test", anyLength).build().output

        assertEquals(1, tables(first), first)
        assertContains(first, "[yoriwake] First recording done: this full test run (5 tests, ")
        assertTrue(Regex("""\[yoriwake]   none, as it is now +100% +no, except known limits \(see docs\) -""").containsMatchIn(first), first)
        assertTrue(Regex("""\[yoriwake]   isolatedCapture +40%, or far more +only one relying on test order""").containsMatchIn(first), first)
        assertContains(yoriwakeLines(first).last(), "./gradlew yoriwakeDoctor --replay")
        assertFalse(dir.canonicalPath in first.substringAfter("First recording done").substringBefore("BUILD SUCCESSFUL"), first)

        assertEquals(0, tables(runner(dir, "test", "--rerun", anyLength).build().output))
        File(dir, "src/main/java/dev/sample/C1.java").appendText("// edited\n")
        assertEquals(0, tables(runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", anyLength).build().output))
    }

    @Test
    fun `a suite of a few seconds gets one line`(@TempDir dir: File) {
        val output = runner(single(dir), "test").build().output

        assertTrue(
            Regex("""\[yoriwake] First recording done: 5 tests, \d+ s\. That is too little to gain from a setting; keep the defaults\. The settings: \./gradlew yoriwakeDoctor""")
                .containsMatchIn(output),
            output,
        )
        assertFalse("What it costs" in output, output)
    }

    @Test
    fun `parallel modules get one table over all their tests, from a stored and from a reused configuration`(@TempDir dir: File) {
        modules(dir, "a" to 2, "b" to 3, "c" to 4)

        repeat(2) { round ->
            maps(dir).forEach { assertTrue(it.deleteRecursively()) }
            val output = runner(dir, "test", "--rerun", "--parallel", anyLength).build().output

            if (round == 1) assertContains(output, "Reusing configuration cache")
            assertEquals(1, tables(output), output)
            assertContains(output, "this full test run (12 tests, ")
        }
    }

    @Test
    fun `a doctor before it, or a map of an older format, leaves the recording the first`(@TempDir dir: File) {
        single(dir)
        assertFalse("What it costs" in runner(dir, "yoriwakeDoctor", anyLength).build().output)
        assertEquals(1, tables(runner(dir, "test", anyLength).build().output))

        File(maps(dir).single(), "schema-version").writeText("1\n")
        assertEquals(1, tables(runner(dir, "test", "--rerun", anyLength).build().output))
    }

    @Test
    fun `a small module does not use the table up, and a new one does not repeat it`(@TempDir dir: File) {
        modules(dir, "large" to 5, "small" to 1)

        runner(dir, ":small:test", anyLength).build()
        assertEquals(1, tables(runner(dir, "test", "--rerun", anyLength).build().output))

        assertTrue(maps(dir).single { it.name.startsWith("small-") }.deleteRecursively())
        assertEquals(0, tables(runner(dir, ":small:test", "--rerun", anyLength).build().output))
    }

    @Test
    fun `a failing test keeps the table and still fails the build, a filtered run prints none`(@TempDir dir: File) {
        single(dir)
        assertEquals(0, tables(runner(dir, "test", "--tests", "dev.sample.T1Test", anyLength).build().output))
        val (path, text) = test("T9Test", "throw new IllegalStateException();")
        File(dir, path).writeText(text)

        val output = runner(dir, "test", anyLength).buildAndFail().output

        assertEquals(1, tables(output), output)
        assertContains(output, "BUILD FAILED")
    }

    @Test
    fun `the command it prints records the test classes that gain most alone`(@TempDir dir: File) {
        val renamed = orderedBuild + "\ntasks.register<Test>(\"slowTest\") {\n    useJUnitPlatform()\n    testClassesDirs = sourceSets.test.get().output.classesDirs\n" +
            "    classpath = sourceSets.test.get().runtimeClasspath\n" +
            "    systemProperty(\"junit.jupiter.testclass.order.default\", \"org.junit.jupiter.api.ClassOrderer\\${'$'}ClassName\")\n}\n"
        single(dir, millis = 1500, script = renamed)

        val output = runner(dir, "slowTest", anyLength).build().output

        assertContains(output, "Worth trying: isolatedCaptureBudget=2x. Your tests share one Java process, through which an edit may affect any of them, so nearly all run.")
        val command = output.lines().map(String::trim).single { it.startsWith("[yoriwake]     ./gradlew ") }.substringAfter("./gradlew ").split(' ')
        assertEquals(listOf(":slowTest", "--rerun", "-Pyoriwake.isolatedCaptureBudget=2x"), command)
        val again = runner(dir, *command.toTypedArray()).build().output
        assertTrue(Regex("""recording [1-4] test classes in their own JVM""").containsMatchIn(again), again)
        assertEquals(0, tables(again))
        assertContains(maps(dir).single().resolve("jvm-mode.tsv").readText(), "isolated")
    }

    @Test
    fun `a map that cannot be worked out costs one line, not the build`(@TempDir dir: File) {
        modules(dir, "a" to 3, "b" to 1)
        // Written by the last task of the build, over what a's recording just wrote.
        File(dir, "b/build.gradle.kts").appendText(
            """

            // The plugin registers it once this script has run.
            tasks.matching { it.name == "yoriwakeDecodeTest" }.configureEach {
                val broken = rootDir.resolve(".gradle/yoriwake")
                mustRunAfter(":a:yoriwakeDecodeTest")
                doLast { broken.listFiles()!!.single { it.name.startsWith("a-") }.resolve("coverage.tsv").writeText("not a record\n") }
            }
            """.trimIndent(),
        )

        val output = runner(dir, "test", anyLength).build().output

        assertContains(output, "[yoriwake] First recording done. The table of what each setting would change could not be worked out here; see ./gradlew yoriwakeDoctor")
        assertContains(output, "BUILD SUCCESSFUL")
    }

    @Test
    fun `the doctor ends with the table once there is a map, and names a task without one`(@TempDir dir: File) {
        modules(dir, "a" to 3, "b" to 1)
        runner(dir, ":a:test").build()

        val output = runner(dir, "yoriwakeDoctor").build().output

        assertEquals(1, output.lines().count { "estimated from the last full test run that recorded" in it }, output)
        assertContains(output, "(4 tests, ")
        assertContains(output, "Not counted, as no map of it can be read: :b:test")
        assertContains(yoriwakeLines(output).last(), "That is too little to gain from a setting; keep the defaults.")
        val json = File(dir, ".gradle/yoriwake/doctor.json").readText()
        assertContains(json, "\"settingsTable\": {\"tests\": 4")
        assertContains(json, "\"leftOut\": [\":b:test\"]")
    }

    @Test
    fun `the doctor of a build whose workflow runs the action ends with how to record nightly`(@TempDir dir: File) {
        modules(dir, "a" to 3)
        runner(dir, "test").build()
        File(dir, ".github/workflows/ci.yml").apply { parentFile.mkdirs() }.writeText("on: push\njobs:\n  t:\n    steps:\n      - uses: zeuspizza/yoriwake-action@v1\n")

        val output = runner(dir, "yoriwakeDoctor", anyLength).build().output

        assertContains(output, "set isolated-capture: nightly")
    }

    @Test
    fun `the doctor prints no table where a replay measured the settings`(@TempDir dir: File) {
        single(dir)
        runner(dir, "test").build()
        val head = ProcessBuilder("git", "rev-parse", "HEAD").directory(dir).start().inputStream.bufferedReader().use { it.readText().trim() }
        val version = requireNotNull(System.getProperty("yoriwake.pluginVersion"))
        fun row(name: String, run: Int) =
            """{"name":"$name","missed":0,"inducedAtRisk":3,"testsRunMedian":$run,"shareMedian":${run / 200.0},"recordingCost":"none"}"""
        val together = row("A", 40).dropLast(1) + ""","settings":["narrowDependencies"]}"""
        File(dir, "build/yoriwake-replay").mkdirs()
        File(dir, "build/yoriwake-replay/replay.json").writeText(
            """{"version":1,"key":{"chainLast":"$head","commits":10,"pluginVersion":"$version"},""" +
                """"settings":{"rows":[${row("default", 120)}],"combined":[$together],"notJudged":[]}}""",
        )

        val output = runner(dir, "yoriwakeDoctor").build().output

        assertContains(output, "missed 0 of 3 failures")
        assertFalse("What it costs" in output, output)
        assertContains(File(dir, ".gradle/yoriwake/doctor.json").readText(), "\"settingsTable\": null")
    }
}
