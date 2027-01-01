package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The table of what each setting would change, printed once as an invocation that records for the
 * first time ends, and by the doctor. The demo's tests take no 30 seconds, so [anyLength] lifts that
 * bound.
 */
class SettingsTableFunctionalTest : SelectionFunctionalFixture() {

    private val anyLength = "-Dyoriwake.internal.leastTestSeconds=0"

    private fun run(project: File, vararg arguments: String) = FunctionalMaven.run(maven, project, *arguments)

    private fun tables(output: String) = output.lines().count { "First recording done" in it }

    private fun maps(project: File) = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().filter(File::isDirectory)

    /** The tests the maps of [project] hold. */
    private fun recorded(project: File) =
        maps(project).sumOf { map -> File(map, "positions.tsv").readLines().map { it.split('\t')[2] }.distinct().size }

    @Test
    fun `the first recording ends with one table over the reactor, after Maven's own result`(@TempDir dir: File) {
        val project = committed(dir)

        val first = run(project, "verify", "-T2", anyLength).succeeded().output

        assertEquals(1, tables(first), first)
        assertContains(first, "[yoriwake] First recording done: this full test run (${recorded(project)} tests, ")
        assertTrue(first.indexOf("BUILD SUCCESS") < first.indexOf("First recording done"), first)
        assertTrue(Regex("""\[yoriwake]   none, as it is now +\d+% +no, except known limits \(see docs\) -""").containsMatchIn(first), first)
        assertContains(first, "[yoriwake]   isolatedCapture ")
        // Gradle's alone.
        assertFalse("isolatedCaptureBudget" in first, first)
        assertEquals(0, tables(run(project, "verify", anyLength).succeeded().output))
    }

    @Test
    fun `a suite of a few seconds gets one line, a failing one too, a filtered run none`(@TempDir dir: File) {
        val project = committed(dir)
        assertEquals(0, tables(run(project, "verify", "-pl", "lib", "-Dtest=CounterTest").output))
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { it.replace("return n * 2;", "return n * 3;") }

        val output = run(project, "verify", "-pl", "lib").also { assertEquals(1, it.exitCode, it.output) }.output

        assertEquals(1, tables(output), output)
        assertContains(output, "That is too little to gain from a setting; keep the defaults. The settings: mvn package -DskipTests yoriwake:doctor")
        assertFalse("What it costs" in output, output)
    }

    @Test
    fun `the doctor ends with one table over the reactor, written to the root doctor json`(@TempDir dir: File) {
        val project = captured(dir)

        val output = run(project, "package", "-DskipTests", "yoriwake:doctor").succeeded().output

        assertEquals(1, output.lines().count { "estimated from the last full test run that recorded" in it }, output)
        assertContains(output, "(${recorded(project)} tests, ")
        assertContains(output, "[yoriwake]   testWrittenPathsUnread ")
        assertContains(File(project, ".yoriwake/doctor.json").readText(), "\"settingsTable\": {\"tests\": ${recorded(project)}")
    }

    @Test
    fun `the doctor of a build whose workflow runs the action ends with how to record nightly`(@TempDir dir: File) {
        val project = committed(dir)
        // Enough classes in one JVM that recording each alone is worth a try.
        for (n in 1..6) {
            File(project, "lib/src/main/java/dev/demo/lib/Part$n.java").writeText("package dev.demo.lib;\n\npublic class Part$n {\n    public int n() {\n        return $n;\n    }\n}\n")
            File(project, "lib/src/test/java/dev/demo/lib/Part${n}Test.java").writeText(
                "package dev.demo.lib;\n\nclass Part${n}Test {\n    @org.junit.jupiter.api.Test\n    void n() {\n" +
                    "        org.junit.jupiter.api.Assertions.assertEquals($n, new Part$n().n());\n    }\n}\n",
            )
        }
        run(project, "verify", "-pl", "lib").succeeded()
        File(project, ".github/workflows/ci.yml").apply { parentFile.mkdirs() }.writeText("on: push\njobs:\n  t:\n    steps:\n      - uses: zeuspizza/yoriwake-action@v1\n")

        val output = run(project, "package", "-pl", "lib", "-DskipTests", "yoriwake:doctor", anyLength).succeeded().output

        assertContains(output, "set isolated-capture: nightly")
    }
}
