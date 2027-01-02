package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `pitest-maven` with `yoriwake-pitest` among its dependencies: the changed classes, covered by the tests that reach them. */
class PitestFunctionalTest {

    private val goal = "org.pitest:pitest-maven:mutationCoverage"

    private fun git(project: File, vararg arguments: String) {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
    }

    /** The demo's `lib` module with PIT, recorded; [change] edits its POM first. */
    private fun recorded(dir: File, maven: String, pit: String, junit5: String, change: (String) -> String = { it }): File =
        FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
            File(project, ".gitignore").writeText("target/\n")
            File(project, "lib/pom.xml").apply {
                writeText(
                    change(
                        readText().replace(
                            "</project>",
                            """
                            <build><plugins><plugin>
                              <groupId>org.pitest</groupId>
                              <artifactId>pitest-maven</artifactId>
                              <version>$pit</version>
                              <configuration>
                                <targetClasses><param>${'$'}{mutated}</param></targetClasses>
                                <targetTests><param>dev.demo.*</param></targetTests>
                                <outputFormats><param>XML</param></outputFormats>
                                <fullMutationMatrix>true</fullMutationMatrix>
                                <exportLineCoverage>true</exportLineCoverage>
                                <timestampedReports>false</timestampedReports>
                                <pluginConfiguration><kept>yes</kept></pluginConfiguration>
                              </configuration>
                              <dependencies>
                                <dependency><groupId>org.pitest</groupId><artifactId>pitest-junit5-plugin</artifactId><version>$junit5</version></dependency>
                                <dependency><groupId>io.github.zeuspizza</groupId><artifactId>yoriwake-pitest</artifactId><version>${'$'}{yoriwake.version}</version></dependency>
                              </dependencies>
                            </plugin></plugins></build>
                            <properties><mutated>dev.demo.*</mutated></properties>
                            </project>
                            """.trimIndent(),
                        ),
                    ),
                )
            }
            git(project, "init", "-q")
            git(project, "add", ".")
            git(project, "commit", "-q", "-m", "demo")
            FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        }

    private fun editGreeter(project: File) = File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").apply {
        writeText(readText().replaceFirst("{", "{\n    static int sign(int n) { return n < 0 ? -1 : 1; }\n"))
    }

    private fun elements(file: File, tag: String): List<Element> {
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun testClassesRun(output: String): Int = Regex("Sending (\\d+) test classes to minion").find(output)!!.groupValues[1].toInt()

    private fun Element.text(tag: String) = getElementsByTagName(tag).item(0)?.textContent.orEmpty()

    /** Each mutant with its status and the tests it ran, whatever their order. */
    private fun mutants(project: File): Map<String, List<Any>> = elements(File(project, "lib/target/pit-reports/mutations.xml"), "mutation").associate { mutant ->
        listOf("mutatedClass", "mutatedMethod", "methodDescription", "lineNumber", "mutator", "indexes").joinToString(" ") { mutant.text(it) } to
            listOf(mutant.getAttribute("status")) + listOf("killingTests", "succeedingTests").map { mutant.text(it).split("|").toSet() }
    }

    private fun coverage(project: File, type: String): Map<String, Set<String>> =
        elements(File(project, "lib/target/pit-reports/linecoverage.xml"), "block").filter { it.getAttribute("classname").replace('/', '.') == type }
            .associate { block ->
                val tests = block.getElementsByTagName("test")
                block.getAttribute("method") + block.getAttribute("number") to (0 until tests.length).map { (tests.item(it) as Element).getAttribute("name") }.toSet()
            }

    @ParameterizedTest
    @CsvSource("3.9.0, 1.15.0, 1.2.1", "3.9.16, 1.31.1, 1.2.3", "4.0.0-rc-7, 1.31.1, 1.2.3")
    fun `PIT mutates the changed class alone, and each mutant fares as over every test`(maven: String, pit: String, junit5: String, @TempDir dir: File) {
        val project = recorded(dir, maven, pit, junit5)
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "test-compile", goal, "-pl", "lib").succeeded().output

        assertContains(output, "[yoriwake] PIT mutates 1 class ")
        val narrowed = mutants(project)
        val coverage = coverage(project, "dev.demo.lib.Greeter")
        assertEquals(setOf("dev.demo.lib.Greeter"), narrowed.keys.map { it.substringBefore(' ') }.toSet())
        assertTrue(narrowed.values.any { it[0] == "KILLED" }, narrowed.toString())

        // Typed alone, it mutates classes this build did not compile: every test, and no earlier answer.
        val whole = FunctionalMaven.run(maven, project, goal, "-pl", "lib", "-Dmutated=dev.demo.lib.Greeter").succeeded().output
        assertContains(whole, "PIT runs as configured: this build did not compile the module's classes and tests")
        assertTrue(testClassesRun(output) < testClassesRun(whole), "every test was run for the coverage: $output")
        assertEquals(mutants(project), narrowed)
        assertEquals(coverage(project, "dev.demo.lib.Greeter"), coverage)
        assertTrue(coverage.isNotEmpty())
    }

    @Test
    fun `a module yoriwake gives its JaCoCo agent is answered for, and PIT does not get the agent`(@TempDir dir: File) {
        val maven = FunctionalMaven.MATRIX[1]
        val project = recorded(dir, maven, "1.31.1", "1.2.3")
        File(project, "pom.xml").apply { writeText(readText().replace(Regex("(?s)<plugin>\\s*<groupId>org.jacoco</groupId>.*?</plugin>"), "")) }
        git(project, "commit", "-qam", "no JaCoCo")
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        editGreeter(project)

        for (phase in listOf(arrayOf("test-compile"), arrayOf("package", "-Dmaven.test.skip.exec=true"))) {
            val output = FunctionalMaven.run(maven, project, *phase, goal, "-pl", "lib").succeeded().output

            assertContains(output, "[yoriwake] PIT mutates 1 class ")
            assertFalse("-javaagent" in output.substringAfter("PIT mutates"), output)
        }
    }

    @Test
    fun `without yoriwake-pitest among its dependencies, or under a setting that leaves out a reaching test, PIT runs as configured`(@TempDir dir: File) {
        val maven = FunctionalMaven.MATRIX[1]
        val without = recorded(File(dir, "without").apply { mkdirs() }, maven, "1.31.1", "1.2.3") {
            it.replace(Regex("<dependency><groupId>io.github.zeuspizza</groupId>.*?</dependency>"), "")
        }
        editGreeter(without)
        val plain = FunctionalMaven.run(maven, without, "test-compile", goal, "-pl", "lib").succeeded().output
        assertFalse("[yoriwake] PIT" in plain, plain)
        assertEquals(setOf("dev.demo.lib.Greeter", "dev.demo.lib.Counter"), mutants(without).keys.map { it.substringBefore(' ') }.toSet())

        val narrowing = recorded(File(dir, "narrowing").apply { mkdirs() }, maven, "1.31.1", "1.2.3")
        editGreeter(narrowing)
        assertContains(
            FunctionalMaven.run(maven, narrowing, "test-compile", goal, "-pl", "lib", "-Dyoriwake.narrowLineOnlyChanges").succeeded().output,
            "PIT runs as configured: the build sets narrowLineOnlyChanges",
        )
    }

    /** By a tag set on the execution alone, where pitest-maven does not look for it. */
    @Test
    fun `a test Surefire left out of a class it ran is among those that cover the change`(@TempDir dir: File) {
        val maven = FunctionalMaven.MATRIX[1]
        val project = recorded(dir, maven, "1.31.1", "1.2.3") { pom ->
            File(dir, "fixture/lib/src/test/java/dev/demo/lib/MixedTest.java").writeText(
                """
                package dev.demo.lib;
                import org.junit.jupiter.api.*;
                class MixedTest {
                    @Test void quick() { }
                    @Test @Tag("slow") void slow() { Assertions.assertNotNull(new Greeter()); }
                }
                """.trimIndent(),
            )
            pom.replace(
                "<build><plugins>",
                "<build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId><executions><execution><id>default-test</id>" +
                    "<configuration><excludedGroups>slow</excludedGroups></configuration></execution></executions></plugin>",
            )
        }
        editGreeter(project)

        FunctionalMaven.run(maven, project, "test-compile", goal, "-pl", "lib").succeeded()

        assertContains(File(project, "lib/target/pit-reports/linecoverage.xml").readText(), "MixedTest")
    }
}
