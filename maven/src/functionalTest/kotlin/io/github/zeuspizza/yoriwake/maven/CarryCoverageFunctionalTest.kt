package io.github.zeuspizza.yoriwake.maven

import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** `carryCoverage` on Maven: JaCoCo's file and the carried one, merged as the reference says, report what a full run does. */
class CarryCoverageFunctionalTest {

    private val maven = FunctionalMaven.MATRIX[1]

    private fun git(project: File, vararg arguments: String) {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
    }

    private fun write(project: File, path: String, text: String) = File(project, path).run { parentFile.mkdirs(); writeText(text) }

    private fun gamma(calls: String) = "package dev.sample;\npublic class Gamma {\n    public int go() { return Shared.$calls(); }\n}\n"

    private fun testClass(name: String, expression: String, expected: Int) = """
        package dev.sample;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        import org.junit.jupiter.api.Test;
        class $name { @Test void goes() { assertEquals($expected, $expression); } }
    """.trimIndent() + "\n"

    private fun project(dir: File): File {
        val project = File(dir, "sample")
        val execution = { id: String, goal: String, phase: String, configuration: String ->
            "<execution><id>$id</id>$phase<goals><goal>$goal</goal></goals><configuration>$configuration</configuration></execution>"
        }
        val all = "\${project.build.directory}/jacoco-all.exec"
        write(
            project, "pom.xml",
            """<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>
            <groupId>dev.sample</groupId><artifactId>sample</artifactId><version>1</version>
            <properties><maven.compiler.release>17</maven.compiler.release><project.build.sourceEncoding>UTF-8</project.build.sourceEncoding></properties>
            <dependencies><dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId>
              <version>5.11.4</version><scope>test</scope></dependency></dependencies>
            <build><plugins>
              <plugin><artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version><configuration><runOrder>alphabetical</runOrder></configuration></plugin>
              <plugin><groupId>io.github.zeuspizza</groupId><artifactId>yoriwake-maven-plugin</artifactId>
                <version>${'$'}{yoriwake.version}</version><extensions>true</extensions>
                <configuration><carryCoverage>true</carryCoverage></configuration></plugin>
              <plugin><groupId>org.jacoco</groupId><artifactId>jacoco-maven-plugin</artifactId><version>0.8.12</version><executions>
                ${execution("agent", "prepare-agent", "", "")}
                ${execution(
                "merge-carried", "merge", "<phase>verify</phase>",
                "<destFile>$all</destFile><fileSets><fileSet><directory>\${project.build.directory}</directory>" +
                    "<includes><include>jacoco.exec</include><include>yoriwake/**/carried.exec</include></includes></fileSet></fileSets>",
            )}
                ${execution("report-carried", "report", "<phase>verify</phase>", "<dataFile>$all</dataFile>")}
              </executions></plugin>
            </plugins></build></project>""",
        )
        write(project, "src/main/java/dev/sample/Alpha.java", "package dev.sample;\npublic class Alpha {\n    public int go() { return Shared.common(); }\n}\n")
        write(project, "src/main/java/dev/sample/Gamma.java", gamma("before"))
        write(
            project, "src/main/java/dev/sample/Shared.java",
            "package dev.sample;\npublic class Shared {\n    static int common() { return 1; }\n    static int before() { return 2; }\n    static int after() { return 2; }\n}\n",
        )
        write(project, "src/test/java/dev/sample/AlphaTest.java", testClass("AlphaTest", "new Alpha().go()", 1))
        write(project, "src/test/java/dev/sample/GammaTest.java", testClass("GammaTest", "new Gamma().go()", 2))
        write(project, ".gitignore", "target/\n")
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "one")
        return project
    }

    private fun report(project: File) = File(project, "target/site/jacoco/jacoco.csv").readLines()

    private fun carried(project: File) = File(project, "target/yoriwake/surefire/default-test/carried.exec")

    @ParameterizedTest(name = "Maven {0}")
    @ValueSource(strings = ["3.9.16", "4.0.0-rc-7"])
    fun `the merged report of a narrowed run is a full run's`(version: String, @TempDir dir: File) {
        val project = project(dir)
        FunctionalMaven.run(version, project, "clean", "verify").succeeded()
        assertFalse(carried(project).exists())
        write(project, "src/main/java/dev/sample/Gamma.java", gamma("after"))

        val narrowed = FunctionalMaven.run(version, project, "clean", "verify", "-Dyoriwake.select").succeeded().output

        assertContains(narrowed, "Tests run: 1,")
        assertContains(narrowed, "carried.exec holds what 1 left-out test covered of 2 classes when the map was recorded at ")
        val merged = report(project)
        assertTrue(merged.any { ",Alpha," in it && it.split(',')[4] != "0" }, "$merged")

        // No test runs, so JaCoCo's file is still the narrowed run's, and the report needs the rest of it.
        FunctionalMaven.run(version, project, "verify", "-DskipTests").succeeded()
        assertTrue(carried(project).isFile)
        assertEquals(merged, report(project))

        // Without clean, JaCoCo's file still holds the narrowed run's coverage, which nothing tells from the next run's.
        val again = FunctionalMaven.run(version, project, "verify", "-Dyoriwake.select").succeeded().output
        assertContains(again, "carried no coverage (earlier-coverage)")
        assertFalse(carried(project).exists())

        FunctionalMaven.run(version, project, "clean", "verify", "-Dyoriwake.enabled=false").succeeded()
        assertEquals(report(project), merged)
    }

    @Test
    fun `a failing test, a map recorded without the setting, and the setting turned off`(@TempDir dir: File) {
        val project = project(dir)
        FunctionalMaven.run(maven, project, "clean", "verify", "-Dyoriwake.carryCoverage=false").succeeded()
        write(project, "src/main/java/dev/sample/Gamma.java", gamma("common"))
        val none = FunctionalMaven.run(maven, project, "clean", "verify", "-Dyoriwake.select")
        assertContains(none.output, "carried no coverage (no-recorded-coverage)")

        write(project, "src/main/java/dev/sample/Gamma.java", gamma("before"))
        FunctionalMaven.run(maven, project, "clean", "verify").succeeded()
        write(project, "src/main/java/dev/sample/Gamma.java", gamma("common"))
        val failed = FunctionalMaven.run(maven, project, "clean", "verify", "-Dyoriwake.select")
        assertTrue(failed.exitCode != 0 && carried(project).isFile, failed.output)

        FunctionalMaven.run(maven, project, "verify", "-Dyoriwake.enabled=false")
        assertFalse(carried(project).exists(), "a build without yoriwake merges nothing of an earlier one")

        val off = FunctionalMaven.run(maven, project, "verify", "-Dyoriwake.select", "-Dyoriwake.carryCoverage=false")
        assertFalse("carried.exec holds" in off.output || "carried no coverage" in off.output, off.output)
        assertFalse(carried(project).exists())
    }
}
