package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * `failFastOrder` on Maven: in a Surefire fork that narrows, the tests that reach the change run first;
 * in one that records, none is moved.
 *
 * `Calc` changes. The slow and the fast test reach it, the window one only runs in their JVM; each class
 * prints its name as it starts.
 */
class FailFastOrderFunctionalTest {

    private val maven = FunctionalMaven.MATRIX[1]
    private val base = arrayOf("verify", "-pl", "lib")
    private val select = arrayOf(*base, "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
    private val flag = "-Dyoriwake.failFastOrder"

    private fun git(project: File, vararg arguments: String) {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
    }

    private fun test(name: String, body: String) = """
        package dev.demo.lib;
        import org.junit.jupiter.api.*;
        class $name {
            @BeforeAll static void says() { System.out.println("ran $name"); }
            @Test void runs() throws Exception { $body }
        }
    """.trimIndent()

    /** The demo with three more tests, recorded, then a commit that edits what two of them reach. */
    private fun edited(dir: File, recording: Array<String> = emptyArray(), prepare: (File) -> Unit = {}): File =
        FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
            File(project, ".gitignore").writeText("target/\n")
            val main = File(project, "lib/src/main/java/dev/demo/lib")
            File(main, "Calc.java").writeText("package dev.demo.lib; public class Calc { public int one() { return 1; } }\n")
            val tests = File(project, "lib/src/test/java/dev/demo/lib")
            File(tests, "ASlowTest.java").writeText(test("ASlowTest", "Thread.sleep(400); new Calc().one();"))
            File(tests, "MWindowTest.java").writeText(test("MWindowTest", "Integer.valueOf(1);"))
            File(tests, "ZFastTest.java").writeText(test("ZFastTest", "new Calc().one();"))
            // By name, so the fast test is last without the flag on any file system.
            pom(
                project, "<artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version>",
                "<configuration><runOrder>alphabetical</runOrder></configuration>",
            )
            prepare(project)
            git(project, "init", "-q")
            git(project, "add", ".")
            git(project, "commit", "-q", "-m", "demo")
            FunctionalMaven.run(maven, project, *base, *recording).succeeded()
            File(main, "Calc.java").apply { writeText(readText().replace("return 1", "return 2 - 1")) }
            git(project, "commit", "-q", "-am", "an edit")
        }

    private fun ran(output: String) = output.lines().mapNotNull { Regex("ran (ASlow|MWindow|ZFast)Test").find(it)?.groupValues?.get(1) }

    private fun mapDir(project: File) =
        File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }

    /** The test classes of the map in the order they ran, of those this test adds. */
    private fun recorded(project: File) = File(mapDir(project), "positions.tsv").readLines().map { it.split('\t') }
        .sortedBy { it[1].toInt() }.mapNotNull { Regex("lib\\.(ASlow|MWindow|ZFast)Test").find(it[2])?.groupValues?.get(1) }.distinct()

    @Test
    fun `the tests that reach the change run first, and the same ones run`(@TempDir dir: File) {
        val project = edited(dir)

        val plain = FunctionalMaven.run(maven, project, *select).succeeded().output
        val output = FunctionalMaven.run(maven, project, *select, flag).succeeded().output

        assertEquals(ran(plain).toSet(), ran(output).toSet(), output)
        assertEquals(listOf("ZFast", "ASlow") + listOf("MWindow").filter(ran(plain)::contains), ran(output), output)
        assertContains(output, "fail-fast order: the JUnit Jupiter tests that reach the change ran first")
    }

    @Test
    fun `a fork that records keeps the suite's order`(@TempDir dir: File) {
        val plain = edited(File(dir, "plain"))
        val project = edited(File(dir, "flag"), arrayOf(flag))
        assertEquals(recorded(plain), recorded(project))

        // A new test resource runs every test, and that run records.
        val suite = recorded(project)
        File(project, "lib/src/test/resources").mkdirs()
        File(project, "lib/src/test/resources/data.txt").writeText("x")
        val output = FunctionalMaven.run(maven, project, *select, flag).succeeded().output

        assertEquals(suite, recorded(project), output)
        assertContains(output, "fail-fast order off: this run records")
    }

    @Test
    fun `a build that turns it off is not overridden, and an order the build gives Surefire wins`(@TempDir dir: File) {
        val off = edited(File(dir, "off")) { project ->
            pom(project, "<extensions>true</extensions>", "<configuration><failFastOrder>false</failFastOrder></configuration>")
        }
        val offOutput = FunctionalMaven.run(maven, off, *select, flag).succeeded().output
        assertEquals(inName.filter(ran(offOutput)::contains), ran(offOutput), offOutput)
        assertFalse("fail-fast order" in offOutput, offOutput)

        // Surefire sets the first in the test JVM itself, after the agent has started; it gives the second
        // to the launcher that runs the tests, and not to the one that finds their classes.
        val key = "junit.jupiter.testclass.order.default"
        val value = "org.junit.jupiter.api.ClassOrderer\$ClassName"
        listOf(
            "<systemPropertyVariables><$key>$value</$key></systemPropertyVariables>",
            "<properties><configurationParameters>$key=$value</configurationParameters></properties>",
        ).forEachIndexed { i, order ->
            val named = edited(File(dir, "named$i")) { project -> pom(project, "<runOrder>alphabetical</runOrder>", order) }
            val output = FunctionalMaven.run(maven, named, *select, flag).succeeded().output
            assertEquals(inName.filter(ran(output)::contains), ran(output), output)
            assertContains(output, "fail-fast order off: the build or the suite sets")
        }
    }

    private val inName = listOf("ASlow", "MWindow", "ZFast")

    /** Adds [added] after [entry] in the parent POM. */
    private fun pom(project: File, entry: String, added: String) = File(project, "pom.xml").run {
        val text = readText()
        check(entry in text) { "no $entry in $text" }
        writeText(text.replace(entry, entry + added))
    }
}
