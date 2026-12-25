package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** How Surefire forks and schedules tests, and what each shape lets a recording run date. */
class ForkingFunctionalTest {

    private val maven = FunctionalMaven.MATRIX[1]

    private fun File.edit(transform: (String) -> String) = writeText(transform(readText()))

    private fun git(project: File, vararg arguments: String): String {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
        return output.trim()
    }

    /** The demo with a third test class in `lib`, Surefire configured as [surefire], committed. */
    private fun committed(dir: File, surefire: String = ""): File = FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
        File(project, "lib/src/test/java/dev/demo/lib/ThirdTest.java").writeText(
            """
            package dev.demo.lib;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class ThirdTest {
                @org.junit.jupiter.api.Test void third() { assertEquals(6, new Counter().twice(3)); }
            }
            """.trimIndent()
        )
        if (surefire.isNotEmpty()) {
            File(project, "lib/pom.xml").edit {
                it.replace(
                    "<artifactId>lib</artifactId>",
                    "<artifactId>lib</artifactId>\n  <build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                        "<configuration>$surefire</configuration></plugin></plugins></build>",
                )
            }
        }
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "demo")
    }

    private fun libMap(project: File): File =
        File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-maven-surefire-plugin-default-test-") }

    private fun captureCommit(project: File): String? = File(libMap(project), "capture-commit").takeIf(File::isFile)?.readText()?.trim()

    private fun recorded(project: File, vararg arguments: String): String {
        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", *arguments).succeeded().output
        assertFalse("already contains records" in output, output)
        assertEquals(git(project, "rev-parse", "HEAD"), captureCommit(project), output)
        return output
    }

    @Test
    fun `parallel execution enabled for the JUnit Platform is declined and captures nothing`(@TempDir dir: File) {
        val project = committed(
            dir,
            "<properties><configurationParameters>junit.jupiter.execution.parallel.enabled=true</configurationParameters></properties>",
        )

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test) declined, in-jvm-parallelism")
        assertTrue(File(project, ".yoriwake/yoriwake").listFiles().orEmpty().none { File(it, "capture-commit").isFile })
    }

    @Test
    fun `parallel execution enabled on the command line is declined as well`(@TempDir dir: File) {
        // Surefire hands the fork the command line's user properties as system properties.
        val project = committed(dir)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Djunit.jupiter.execution.parallel.enabled=true").succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test) declined, in-jvm-parallelism")
    }

    @Test
    fun `parallel execution enabled in Surefire's systemProperties is declined as well`(@TempDir dir: File) {
        val project = committed(
            dir,
            "<systemProperties><junit.jupiter.execution.parallel.enabled>true</junit.jupiter.execution.parallel.enabled></systemProperties>",
        )

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test) declined, in-jvm-parallelism")
    }

    @Test
    fun `parallel execution enabled in the systemPropertiesFile is declined as well`(@TempDir dir: File) {
        // A relative path is the module's, also when Maven runs from the root.
        val project = committed(dir, "<systemPropertiesFile>fork.properties</systemPropertiesFile>")
        File(project, "lib/fork.properties").writeText("junit.jupiter.execution.parallel.enabled=true\n")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "parallel")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test) declined, in-jvm-parallelism")
    }

    @Test
    fun `parallel execution enabled on the command line outranks the POM's systemPropertyVariables`(@TempDir dir: File) {
        // Surefire applies the command line's user properties over its own configuration.
        val project = committed(
            dir,
            "<systemPropertyVariables><junit.jupiter.execution.parallel.enabled>false</junit.jupiter.execution.parallel.enabled></systemPropertyVariables>",
        )

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Djunit.jupiter.execution.parallel.enabled=true").succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test) declined, in-jvm-parallelism")
    }

    @Test
    fun `a command line switch Surefire does not promote leaves the POM's parallel execution declined`(@TempDir dir: File) {
        // With promotion off the fork never gets the command line's false, and runs in parallel.
        val project = committed(
            dir,
            "<promoteUserPropertiesToSystemProperties>false</promoteUserPropertiesToSystemProperties>" +
                "<systemPropertyVariables><junit.jupiter.execution.parallel.enabled>true</junit.jupiter.execution.parallel.enabled></systemPropertyVariables>",
        )

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Djunit.jupiter.execution.parallel.enabled=false").succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test) declined, in-jvm-parallelism")
    }

    @Test
    fun `a command line parallel switch Surefire does not promote leaves the run captured`(@TempDir dir: File) {
        // With promotion off the fork never gets the command line's true, and runs one test at a time.
        val project = committed(dir, "<promoteUserPropertiesToSystemProperties>false</promoteUserPropertiesToSystemProperties>")

        val output = recorded(project, "-Djunit.jupiter.execution.parallel.enabled=true")

        assertFalse("in-jvm-parallelism" in output, output)
    }

    @Test
    fun `parallel execution enabled in configurationParameters outranks system properties`(@TempDir dir: File) {
        // The launcher's configuration parameters outrank the JVM's system properties.
        val project = committed(
            dir,
            "<properties><property><name>configurationParameters</name>" +
                "<value>junit.jupiter.execution.parallel.enabled=true</value></property></properties>" +
                "<systemPropertyVariables><junit.jupiter.execution.parallel.enabled>false</junit.jupiter.execution.parallel.enabled></systemPropertyVariables>",
        )

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test) declined, in-jvm-parallelism")
    }

    @Test
    fun `parallel execution enabled through a property expression in systemPropertyVariables is declined as well`(@TempDir dir: File) {
        val project = committed(
            dir,
            "<systemPropertyVariables><junit.jupiter.execution.parallel.enabled>\${par}</junit.jupiter.execution.parallel.enabled></systemPropertyVariables>",
        )

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dpar=true").succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test) declined, in-jvm-parallelism")
    }

    @Test
    fun `parallel execution enabled through a property a plugin sets during the build is declined as well`(@TempDir dir: File) {
        // Maven leaves `${par}` in the POM as written, since nothing defines it before the build
        // starts; Surefire resolves it once build-helper has set it, and so must the check.
        val project = committed(
            dir,
            "<systemPropertyVariables><junit.jupiter.execution.parallel.enabled>\${par}</junit.jupiter.execution.parallel.enabled></systemPropertyVariables>",
        )
        File(project, "lib/pom.xml").edit {
            it.replace(
                "</plugin></plugins></build>",
                "</plugin>\n" +
                    "    <plugin><groupId>org.codehaus.mojo</groupId><artifactId>build-helper-maven-plugin</artifactId><version>3.6.0</version>\n" +
                    "      <executions><execution><id>set-par</id><phase>initialize</phase><goals><goal>regex-property</goal></goals>\n" +
                    "        <configuration><name>par</name><value>false</value><regex>false</regex><replacement>true</replacement></configuration>\n" +
                    "      </execution></executions></plugin></plugins></build>",
            )
        }
        git(project, "commit", "-q", "-am", "a property set during the build")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test) declined, in-jvm-parallelism")
    }

    @Test
    fun `parallel execution enabled in junit-platform properties is declined as well`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "lib/src/test/resources").mkdirs()
        File(project, "lib/src/test/resources/junit-platform.properties").writeText("junit.jupiter.execution.parallel.enabled=true\n")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "parallel")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test) declined, in-jvm-parallelism")
    }

    @Test
    fun `Surefire's own parallel setting does not reach the Platform, and the run dates its map`(@TempDir dir: File) {
        val project = committed(dir, "<parallel>classes</parallel><threadCount>4</threadCount>")

        val output = recorded(project)

        assertContains(output, "Surefire's parallel=classes applies to its JUnit 4.7 and TestNG providers only")
    }

    @Test
    fun `an argLine that drops JaCoCo's agent captures nothing`(@TempDir dir: File) {
        val project = committed(dir, "<argLine>-Xmx256m</argLine>")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test) declined, no-jacoco-plugin: the JaCoCo agent does not reach")
    }

    @Test
    fun `an argLine that keeps JaCoCo's agent beside its own options captures`(@TempDir dir: File) {
        val project = committed(dir, "<argLine>@{argLine} -Xmx256m</argLine>")

        recorded(project)
    }

    @Test
    fun `two forks record into two workers`(@TempDir dir: File) {
        val project = committed(dir, "<forkCount>2</forkCount><reuseForks>false</reuseForks>")

        recorded(project)
    }

    @Test
    fun `reused forks running several classes record each plan apart and date the map`(@TempDir dir: File) {
        val project = committed(dir, "<forkCount>2</forkCount><reuseForks>true</reuseForks>")

        recorded(project)
    }

    @Test
    fun `isolated capture runs a JVM per class`(@TempDir dir: File) {
        val project = committed(dir)

        recorded(project, "-Dyoriwake.isolatedCapture")

        val modes = File(libMap(project), "jvm-mode.tsv").readLines().filter(String::isNotBlank)
        assertTrue(modes.isNotEmpty() && modes.all { "isolated" in it }, modes.joinToString("\n"))
    }

    @Test
    fun `isolated capture runs no JVM for a class without a test`(@TempDir dir: File) {
        val project = committed(dir)
        val tests = File(project, "lib/src/test/java/dev/demo/lib")
        File(tests, "HelperTest.java").writeText("package dev.demo.lib;\npublic class HelperTest { public int one() { return 1; } }\n")
        File(tests, "OuterTest.java").writeText(
            "package dev.demo.lib;\nclass OuterTest {\n    @org.junit.jupiter.api.Test void own() { new HelperTest().one(); }\n" +
                "    static class SettingsTest { }\n    @org.junit.jupiter.api.Nested class InnerTest { @org.junit.jupiter.api.Test void in() { } }\n}\n",
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "helpers")

        recorded(project, "-Dyoriwake.isolatedCapture")

        fun jvms(name: String) = File(libMap(project), name).readLines().filter(String::isNotBlank).map { it.substringBefore('\t') }.toSet()
        assertEquals(jvms("positions.tsv"), jvms("jvm-mode.tsv"))
    }

    @Test
    fun `a class that failed in a JVM isolated capture gave it is told how to check, and passes that way when it needs another`(@TempDir dir: File) {
        val project = committed(dir, "<runOrder>alphabetical</runOrder>")
        fun test(name: String, body: String) = File(project, "lib/src/test/java/dev/demo/lib/$name.java")
            .writeText("package dev.demo.lib;\nclass $name { @org.junit.jupiter.api.Test void runs() { $body } }\n")
        test("A0SetsTest", "System.setProperty(\"left.behind\", \"yes\");")
        test("A1NeedsTest", "org.junit.jupiter.api.Assertions.assertEquals(\"yes\", System.getProperty(\"left.behind\"));")
        fun told(output: String) = output.lines().filter { "in a Java process (a test JVM) of its own" in it }

        val red = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.isolatedCapture")

        assertTrue(red.exitCode != 0, red.output)
        val line = told(red.output).single()
        assertContains(line, "lib surefire:test (default-test): dev.demo.lib.A1NeedsTest failed in a Java process (a test JVM) of its own, as the setting yoriwake.isolatedCapture asks for.")
        assertContains(line, "mvn verify -Dyoriwake.isolatedCapture=false -Dyoriwake.select=false. If")
        val green = recorded(project, "-Dyoriwake.isolatedCapture=false", "-Dyoriwake.select=false")
        assertTrue(told(green).isEmpty(), green)
    }

    @Test
    fun `isolated capture takes the forks setting`(@TempDir dir: File) {
        val project = committed(dir, "<forkCount>1</forkCount>")

        val output = recorded(project, "-Dyoriwake.isolatedCapture", "-Dyoriwake.isolatedCaptureForks=3", "-X")

        assertContains(output, "(f) forkCount = 3")
        assertContains(output, "up to 3 at a time")
    }

    @Test
    fun `a selecting run keeps the build's forkCount under the forks setting`(@TempDir dir: File) {
        val project = committed(dir, "<forkCount>1</forkCount>")
        recorded(project, "-Dyoriwake.isolatedCapture")
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { it.replace("n * 2", "n + n") }
        File(project, ".gitignore").writeText("target/\n")
        git(project, "add", ".gitignore")
        git(project, "commit", "-q", "-am", "an edit coverage can learn from")

        val output = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1",
            "-Dyoriwake.isolatedCapture", "-Dyoriwake.isolatedCaptureForks=3", "-X",
        ).succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test) selecting against ")
        assertContains(output, "(f) forkCount = 1")
        assertFalse("up to 3 at a time" in output, output)
        assertFalse("(f) reuseForks = false" in output, output)
    }

    @Test
    fun `a selecting run that falls back to capturing labels its map shared`(@TempDir dir: File) {
        val project = committed(dir, "<forkCount>1</forkCount><reuseForks>false</reuseForks>")

        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.isolatedCapture").succeeded()

        val modes = File(libMap(project), "jvm-mode.tsv").readLines().filter(String::isNotBlank)
        assertTrue(modes.isNotEmpty() && modes.all { "shared" in it }, modes.joinToString("\n"))
    }

    @Test
    fun `a run that keeps its in-JVM parallelism keeps the build's forkCount under the forks setting`(@TempDir dir: File) {
        val project = committed(
            dir,
            "<forkCount>1</forkCount><properties><configurationParameters>junit.jupiter.execution.parallel.enabled=true" +
                "</configurationParameters></properties>",
        )

        val output = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.observe", "-Dyoriwake.recordSequentially",
            "-Dyoriwake.isolatedCapture", "-Dyoriwake.isolatedCaptureForks=3", "-X",
        ).succeeded().output

        assertContains(output, "(f) forkCount = 1")
        assertFalse("up to 3 at a time" in output, output)
    }

    @Test
    fun `a forks value that is not a count fails the build and names the setting`(@TempDir dir: File) {
        val project = committed(dir)

        val result = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.isolatedCapture", "-Dyoriwake.isolatedCaptureForks=two")

        assertTrue(result.exitCode != 0, result.output)
        assertContains(result.output, "-Dyoriwake.isolatedCaptureForks=two")
    }

    @Test
    fun `a recording budget is Gradle-only and the run records shared`(@TempDir dir: File) {
        val project = committed(dir)

        val output = recorded(project, "-Dyoriwake.isolatedCaptureBudget=2x")

        assertContains(output, "-Dyoriwake.isolatedCaptureBudget is Gradle-only for now, so this run records every test class in shared JVMs")
        val modes = File(libMap(project), "jvm-mode.tsv").readLines().filter(String::isNotBlank)
        assertTrue(modes.isNotEmpty() && modes.all { "shared" in it }, modes.joinToString("\n"))
    }

    @Test
    fun `a budget value that is not a multiple fails the build and names the setting`(@TempDir dir: File) {
        val project = committed(dir)

        val result = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.isolatedCaptureBudget=twice")

        assertTrue(result.exitCode != 0, result.output)
        assertContains(result.output, "-Dyoriwake.isolatedCaptureBudget=twice")
    }

    @Test
    fun `a selecting run that falls back over an isolated map leaves it alone and names Maven's flags`(@TempDir dir: File) {
        val project = committed(dir)
        recorded(project, "-Dyoriwake.isolatedCapture")
        // A change coverage can learn from, beside one it cannot see, so the run falls back and would capture.
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { it.replace("n * 2", "n + n") }
        File(project, "lib/pom.xml").edit { "$it\n<!-- forces a full run -->\n" }
        File(project, ".gitignore").writeText("target/\n")
        git(project, "add", ".gitignore")
        git(project, "commit", "-q", "-am", "an edit beside one coverage cannot see")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertContains(output, "leaves it alone and nothing is instrumented")
        assertContains(output, "Only a run without -Dyoriwake.select updates it; pass -Dyoriwake.isolatedCapture there to keep it isolated.")
        assertFalse("-Pyoriwake" in output, output)
    }

    @Test
    fun `a capture records the JVM's environment and the build's files on its classpath`(@TempDir dir: File) {
        val project = committed(dir)

        recorded(project)

        assertTrue(File(libMap(project), "environment.tsv").let { it.isFile && it.length() > 0 }, libMap(project).list().orEmpty().joinToString())
        assertTrue(File(libMap(project), "resource-digests").isFile, libMap(project).list().orEmpty().joinToString())
    }

    @Test
    fun `a reactor under a path with a space captures and dates`(@TempDir dir: File) {
        val project = committed(File(dir, "with space"))

        recorded(project)
    }

    @Test
    fun `a multithreaded reactor build dates every module`(@TempDir dir: File) {
        val project = committed(dir)

        val output = FunctionalMaven.run(maven, project, "verify", "-T", "2").succeeded().output

        listOf("lib", "app", "kotlin", "modp").forEach { assertContains(output, "[yoriwake] $it surefire:test (default-test) map updated") }
        assertNull(Regex("could not update the map").find(output)?.value)
    }
}
