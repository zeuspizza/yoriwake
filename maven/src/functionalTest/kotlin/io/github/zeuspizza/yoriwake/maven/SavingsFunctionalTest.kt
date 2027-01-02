package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `mvn yoriwake:savings`: what the runs of an execution left out, and what later ones found in it. */
class SavingsFunctionalTest : SelectionFunctionalFixture() {

    private val name = "lib surefire:test (default-test)"

    private fun report(project: File) = File(project, "lib/target/reports/yoriwake/savings/default-test.md").readText()

    /** A test of its own class that fails while a file git ignores says so. */
    private fun selected(version: String, dir: File): File {
        val project = committed(dir)
        File(project, "lib/src/test/java/dev/demo/lib/AardvarkTest.java").writeText(
            """
            package dev.demo.lib;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertFalse;
            class AardvarkTest { @Test void digs() throws Exception { Thread.sleep(50); assertFalse(new java.io.File("target/break").exists()); } }
            """.trimIndent(),
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "another test")
        FunctionalMaven.run(version, project, "verify", "-pl", "lib").succeeded()
        editGreeter(project)
        FunctionalMaven.run(version, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1").succeeded().output.let { output ->
            assertTrue(Regex("""\[yoriwake] ${Regex.escape(name)}: the (test|\d+ tests) left out would take about \d.* The last 30 days: mvn yoriwake:savings""").containsMatchIn(output), output)
        }
        return project
    }

    @ParameterizedTest
    @MethodSource("versions")
    fun `a failure only the complement run sees is listed first, and the goal runs no test and changes no file`(version: String, @TempDir dir: File) {
        val project = selected(version, dir)
        File(project, "lib/target/break").writeText("")
        val complement = FunctionalMaven.run(version, project, "verify", "-pl", "lib", "-Dyoriwake.complement")
        assertTrue(complement.exitCode != 0, complement.output)
        val home = File(project, ".yoriwake")
        fun files() = home.walkTopDown().filter(File::isFile).associate { it.relativeTo(home).path to it.readBytes().toList() }
        val before = files()
        assertEquals(3, before.keys.count { "yoriwake-runs" in it })
        File(project, "lib/target/surefire-reports").deleteRecursively()

        val output = FunctionalMaven.run(version, project, "yoriwake:savings", "-pl", "lib").succeeded().output

        assertContains(output, "[yoriwake] $name: savings report written to ")
        assertEquals(before, files())
        assertFalse(File(project, "lib/target/surefire-reports").exists(), "the report ran the tests")
        val text = report(project)
        assertContains(text, "1 found.")
        assertContains(text, "| `dev.demo.lib.AardvarkTest.digs()` |")
        assertContains(text, "completing that run")
    }

    @Test
    fun `runs of another checkout check what was left out here, and a wrong number of days is refused`(@TempDir root: File) {
        val project = selected(maven, File(root, "one").apply { mkdirs() })
        val other = File(root, "other")
        git(root, "clone", "-q", "-c", "core.autocrlf=true", project.absolutePath, other.absolutePath)
        FunctionalMaven.run(maven, other, "verify", "-pl", "lib").succeeded()

        FunctionalMaven.run(maven, project, "yoriwake:savings", "-pl", "lib", "-Dyoriwake.runs=${File(other, ".yoriwake/yoriwake-runs")}").succeeded()

        assertContains(report(project), "None found. Of 1 selecting run that left tests out, 1 had some of them run at the same state")
        assertContains(
            FunctionalMaven.run(maven, project, "yoriwake:savings", "-pl", "lib", "-Dyoriwake.execution=other").succeeded().output,
            "no Surefire or Failsafe execution with id other to report on",
        )
        val refused = FunctionalMaven.run(maven, project, "yoriwake:savings", "-pl", "lib", "-Dyoriwake.days=0")
        assertTrue(refused.exitCode != 0, refused.output)
        assertContains(refused.output, "-Dyoriwake.days=0 is not a number of days")
    }

    companion object {
        @JvmStatic
        fun versions() = FunctionalMaven.MATRIX
    }
}
