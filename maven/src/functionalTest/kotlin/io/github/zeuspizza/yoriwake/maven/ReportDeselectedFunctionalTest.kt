package io.github.zeuspizza.yoriwake.maven

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.w3c.dom.Element

/** `reportDeselected` on Maven: Surefire's and Failsafe's reports list the left-out tests under the names they have when they run. */
class ReportDeselectedFunctionalTest {

    private val maven = FunctionalMaven.MATRIX[1]

    private fun git(project: File, vararg arguments: String) {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
    }

    private fun write(project: File, path: String, text: String) = File(project, path).run { parentFile.mkdirs(); writeText(text) }

    private fun gamma(project: File, value: Int, more: String = "") =
        write(project, "src/main/java/dev/sample/Gamma.java", "package dev.sample;\npublic class Gamma { public int go() { int of = $value; return of; }$more }\n")

    private fun project(dir: File, surefire: String = "3.5.6", configuration: String = "", executions: String = ""): File {
        val project = File(dir, "sample")
        write(
            project, "pom.xml",
            """<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>
            <groupId>dev.sample</groupId><artifactId>sample</artifactId><version>1</version>
            <properties><maven.compiler.release>17</maven.compiler.release><project.build.sourceEncoding>UTF-8</project.build.sourceEncoding></properties>
            <dependencies>
              <dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId><version>5.11.4</version><scope>test</scope></dependency>
              <dependency><groupId>org.junit.vintage</groupId><artifactId>junit-vintage-engine</artifactId><version>5.11.4</version><scope>test</scope></dependency>
            </dependencies>
            <build><plugins>
              <plugin><artifactId>maven-surefire-plugin</artifactId><version>$surefire</version><configuration><reuseForks>false</reuseForks>$configuration</configuration>$executions</plugin>
              <plugin><artifactId>maven-failsafe-plugin</artifactId><version>$surefire</version><configuration><reuseForks>false</reuseForks></configuration>
                <executions><execution><goals><goal>integration-test</goal><goal>verify</goal></goals></execution></executions></plugin>
              <plugin><groupId>io.github.zeuspizza</groupId><artifactId>yoriwake-maven-plugin</artifactId>
                <version>${'$'}{yoriwake.version}</version><extensions>true</extensions>
                <configuration><reportDeselected>true</reportDeselected></configuration></plugin>
            </plugins></build></project>""",
        )
        gamma(project, 1)
        write(project, "src/main/java/dev/sample/Alpha.java", "package dev.sample;\npublic class Alpha { public int go() { return 2; } }\n")
        write(
            project, "src/test/java/dev/sample/GammaTest.java",
            """
            package dev.sample;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            import org.junit.jupiter.api.*;
            @TestMethodOrder(MethodOrderer.MethodName.class)
            class GammaTest { @Test void goes() { assertEquals(1, new Gamma().go()); } @Test void alone() { assertEquals(2, new Alpha().go()); } }
            """.trimIndent(),
        )
        write(
            project, "src/test/java/dev/sample/ShownTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.*;
            @DisplayName("A shown class")
            class ShownTest {
                @Test void plain() { new Alpha().go(); }
                @Test @DisplayName("shown <as> this") void named() { }
                @Test void takes(TestInfo info) { }
                @Nested class Under { @Test void within() { } }
            }
            """.trimIndent(),
        )
        write(project, "src/test/java/dev/sample/OldTest.java", "package dev.sample;\npublic class OldTest { @org.junit.Test public void old() { } }\n")
        write(project, "src/test/java/dev/sample/AlphaIT.java", "package dev.sample;\nclass AlphaIT { @org.junit.jupiter.api.Test void all() { new Alpha().go(); } }\n")
        write(project, "src/test/java/dev/sample/GammaIT.java", "package dev.sample;\nclass GammaIT { @org.junit.jupiter.api.Test void all() { new Gamma().go(); } }\n")
        write(project, ".gitignore", "target/\n")
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "one")
        return project
    }

    /** Each test's class name and name, with how it ended: `passed`, `failure` or the message of its `skipped`. */
    private fun cases(project: File, kind: String = "surefire"): Map<Pair<String, String>, String> {
        val found = mutableMapOf<Pair<String, String>, String>()
        reports(project, kind).forEach { file ->
            val suite = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
            val tests = suite.getElementsByTagName("testcase")
            assertEquals(suite.getAttribute("tests").toInt(), tests.length, file.name)
            for (index in 0 until tests.length) {
                val test = tests.item(index) as Element
                val skipped = test.getElementsByTagName("skipped").item(0) as Element?
                val how = skipped?.getAttribute("message") ?: if (test.getElementsByTagName("failure").length > 0) "failure" else "passed"
                assertEquals(null, found.put(test.getAttribute("classname") to test.getAttribute("name"), how), "${file.name} repeats a test")
            }
        }
        return found
    }

    private fun reports(project: File, kind: String = "surefire") =
        File(project, "target/$kind-reports").listFiles { file -> file.name.startsWith("TEST-") && file.extension == "xml" }.orEmpty().sortedBy { it.name }

    /** The versions whose reports name a class or its file each in their own way. */
    @ParameterizedTest(name = "Surefire {0}")
    @ValueSource(strings = ["3.0.0", "3.5.6", "3.6.1"])
    fun `a narrowed run's reports hold every test of a full run's, under the same names`(surefire: String, @TempDir dir: File) {
        val project = project(dir, surefire)
        FunctionalMaven.run(maven, project, "verify").succeeded()
        val full = cases(project)
        val integration = cases(project, "failsafe")
        assertEquals(2, integration.size)
        gamma(project, 1, " public int more() { return 3; }")

        // Without clean: the full run's reports of the classes this run leaves out are still there.
        val narrowed = FunctionalMaven.run(maven, project, "verify", "-Dyoriwake.select").succeeded().output

        assertContains(narrowed, "added 6 left-out tests to the JUnit XML report as skipped")
        assertEquals(full.keys, cases(project).keys)
        assertEquals(listOf("goes"), cases(project).filterValues { it == "passed" }.keys.map { it.second })
        assertEquals(integration.keys, cases(project, "failsafe").keys)
        assertEquals(
            mapOf("dev.sample.AlphaIT" to "not selected: SKIPPED", "dev.sample.GammaIT" to "passed"),
            cases(project, "failsafe").mapKeys { it.key.first }, narrowed,
        )
        // `verify` read a summary of the one that ran.
        assertContains(File(project, "target/failsafe-reports/failsafe-summary.xml").readText(), "<completed>1</completed>")

        FunctionalMaven.run(maven, project, "verify", "-Dyoriwake.enabled=false").succeeded()
        assertEquals(full, cases(project))
    }

    @Test
    fun `a failing run, a suffix, and a later build without the setting`(@TempDir dir: File) {
        val project = project(dir, configuration = "<reportNameSuffix>extra</reportNameSuffix><rerunFailingTestsCount>1</rerunFailingTestsCount>")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        val full = cases(project)
        gamma(project, 2)

        val failed = FunctionalMaven.run(maven, project, "clean", "verify", "-Dyoriwake.select")

        assertTrue(failed.exitCode != 0, failed.output)
        assertEquals(full.keys, cases(project).keys)
        assertEquals("failure", cases(project).entries.single { it.key.second == "goes" }.value)
        assertEquals(listOf("GammaTest", "OldTest", "ShownTest").map { "TEST-dev.sample.$it-extra.xml" }, reports(project).map { it.name })

        gamma(project, 1, " public int more() { return 3; }")
        val off = FunctionalMaven.run(maven, project, "verify", "-Dyoriwake.select", "-Dyoriwake.reportDeselected=false").succeeded().output
        assertFalse("left-out" in off, off)
        assertEquals(listOf("TEST-dev.sample.GammaTest-extra.xml"), reports(project).map { it.name }, "a report of classes that ran nothing is gone")
    }

    @Test
    fun `what another execution of the build reported in the same directory stays`(@TempDir dir: File) {
        val second = "<executions><execution><id>again</id><goals><goal>test</goal></goals>" +
            "<configuration><systemPropertyVariables><again>true</again></systemPropertyVariables></configuration></execution></executions>"
        val project = project(dir, executions = second)
        // Reaches the change in the first execution alone, where it fails.
        write(
            project, "src/test/java/dev/sample/EitherTest.java",
            "package dev.sample;\nclass EitherTest { @org.junit.jupiter.api.Test void either() {\n" +
                "    if (!Boolean.getBoolean(\"again\")) org.junit.jupiter.api.Assertions.assertEquals(1, new Gamma().go()); } }\n",
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "two executions")
        FunctionalMaven.run(maven, project, "test").succeeded()
        gamma(project, 2)

        val narrowed = FunctionalMaven.run(maven, project, "test", "-Dyoriwake.select", "-Dmaven.test.failure.ignore=true").succeeded().output

        assertEquals("failure", cases(project).entries.single { it.key.second == "either" }.value, narrowed)
    }

    @Test
    fun `a report that is switched off, or names tests by their display names, is left alone`(@TempDir dir: File) {
        val reporter = "<statelessTestsetReporter implementation=\"org.apache.maven.plugin.surefire.extensions.junit5.JUnit5Xml30StatelessReporter\">" +
            "<usePhrasedTestCaseMethodName>\${phrased}</usePhrasedTestCaseMethodName></statelessTestsetReporter>"
        val project = project(dir, configuration = reporter)
        FunctionalMaven.run(maven, project, "test", "-Dphrased=true").succeeded()
        gamma(project, 1, " public int more() { return 3; }")

        val phrased = FunctionalMaven.run(maven, project, "clean", "test", "-Dphrased=true", "-Dyoriwake.select").succeeded().output
        assertContains(phrased, "not added to its XML report: its reporter is set to name tests by their display names")
        assertEquals(listOf("TEST-dev.sample.GammaTest.xml"), reports(project).map { it.name })

        val off = FunctionalMaven.run(maven, project, "clean", "test", "-Dphrased=false", "-DdisableXmlReport=true", "-Dyoriwake.select").succeeded().output
        assertContains(off, "not added to its XML report: the report is switched off")
        assertTrue(reports(project).isEmpty())
    }
}
