package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * A module whose tests are a module of their own runs them on the module path, where Surefire puts
 * the agent too: its tests start, are captured, and a selecting run narrows them. A library bump
 * that only the module system sees, a new service or a new package, runs every test.
 */
class ModulePathFunctionalTest : SelectionFunctionalFixture() {

    /** The demo with a module `jpms` whose tests declare a module requiring the main one, committed. */
    private fun modular(dir: File): File = FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
        File(project, "pom.xml").edit { it.replace("<module>modp</module>", "<module>modp</module>\n    <module>jpms</module>") }
        val module = File(project, "jpms")
        mapOf(
            "pom.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                    <groupId>dev.demo</groupId>
                    <artifactId>demo-maven</artifactId>
                    <version>1.0</version>
                  </parent>
                  <artifactId>jpms</artifactId>
                </project>
            """,
            "src/main/java/module-info.java" to "module dev.demo.jpms { exports dev.demo.jpms; }",
            "src/main/java/dev/demo/jpms/Alpha.java" to "package dev.demo.jpms; public class Alpha { public int value() { return 1; } }",
            "src/main/java/dev/demo/jpms/Beta.java" to "package dev.demo.jpms; public class Beta { public int value() { return 2; } }",
            "src/test/java/module-info.java" to
                "open module dev.demo.jpms.test { requires dev.demo.jpms; requires org.junit.jupiter.api; }",
            "src/test/java/dev/demo/jpms/test/AlphaTest.java" to """
                package dev.demo.jpms.test;
                class AlphaTest {
                    @org.junit.jupiter.api.Test void value() { org.junit.jupiter.api.Assertions.assertEquals(1, new dev.demo.jpms.Alpha().value()); }
                }
            """,
            // By name, so AlphaTest runs before Beta is first loaded and a change to Beta leaves it out.
            "src/test/resources/junit-platform.properties" to
                "junit.jupiter.testclass.order.default=org.junit.jupiter.api.ClassOrderer${'$'}ClassName",
            "src/test/java/dev/demo/jpms/test/BetaTest.java" to """
                package dev.demo.jpms.test;
                class BetaTest {
                    @org.junit.jupiter.api.Test void value() { org.junit.jupiter.api.Assertions.assertEquals(2, new dev.demo.jpms.Beta().value()); }
                }
            """,
        ).forEach { (path, text) -> File(module, path).apply { parentFile.mkdirs() }.writeText(text.trimIndent() + "\n") }
        File(project, ".gitignore").writeText("target/\n")
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "demo")
    }

    @Test
    fun `tests on the module path are captured and a selecting run narrows them`(@TempDir dir: File) {
        val project = modular(dir)

        val recording = FunctionalMaven.run(maven, project, "verify", "-pl", "jpms").succeeded().output
        assertContains(recording, "Running dev.demo.jpms.test.AlphaTest")
        assertContains(recording, "Running dev.demo.jpms.test.BetaTest")
        assertContains(recording, "[yoriwake] jpms surefire:test (default-test) map updated: ")

        File(project, "jpms/src/main/java/dev/demo/jpms/Beta.java").edit { it.replace("return 2;", "return 3 - 1;") }
        git(project, "commit", "-q", "-am", "an edit")

        val selecting = FunctionalMaven.run(maven, project, "verify", "-pl", "jpms", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output
        assertContains(selecting, "Running dev.demo.jpms.test.BetaTest")
        assertFalse("Running dev.demo.jpms.test.AlphaTest" in selecting, selecting)
    }

    /** Coordinates of this test's own, so no other test resolves the library it bumps. */
    private val groupId = "dev.tool${System.nanoTime()}"

    @AfterEach
    fun removeLibrary() {
        File(FunctionalMaven.localRepo, groupId.replace('.', '/')).deleteRecursively()
    }

    private fun compile(target: File, sources: Map<String, String>, vararg options: String): File {
        val files = sources.map { (path, text) -> File(target, "src/$path").apply { parentFile.mkdirs(); writeText(text) }.path }
        val classes = File(target, "classes")
        val arguments = listOf("-d", classes.path, "--release", "11") + options + files
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, *arguments.toTypedArray()))
        return classes
    }

    /** The module `dev.tool` at [version] in the `file:` repository at [repository], declaring [more], with the classes of [extra]. */
    private fun tool(work: File, repository: File, version: String, more: String = "", extra: Map<String, String> = emptyMap()) {
        val classes = compile(
            File(work, "tool-$version"),
            mapOf(
                "module-info.java" to "module dev.tool { exports dev.tool; $more }",
                "dev/tool/Tool.java" to "package dev.tool; public class Tool implements java.util.spi.ToolProvider { " +
                    "public String name() { return \"dev-tool\"; } " +
                    "public int run(java.io.PrintWriter out, java.io.PrintWriter err, String... args) { return 0; } }",
            ) + extra,
        )
        val dir = File(repository, "${groupId.replace('.', '/')}/tool/$version").apply { mkdirs() }
        JarOutputStream(File(dir, "tool-$version.jar").outputStream()).use { out ->
            classes.walkTopDown().filter(File::isFile).sorted().forEach {
                out.putNextEntry(JarEntry(it.relativeTo(classes).invariantSeparatorsPath))
                out.write(it.readBytes())
                out.closeEntry()
            }
        }
        File(dir, "tool-$version.pom").writeText(
            """<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>""" +
                """<groupId>$groupId</groupId><artifactId>tool</artifactId><version>$version</version></project>"""
        )
    }

    private fun toolDependency(repository: File) = """<artifactId>jpms</artifactId>
        <repositories><repository><id>fixture</id><url>${repository.toURI()}</url></repository></repositories>
        <dependencies><dependency><groupId>$groupId</groupId><artifactId>tool</artifactId><version>1.0</version></dependency></dependencies>"""

    /** A test class [name] of the package [inPackage] that runs [body]. */
    private fun testClass(inPackage: String, name: String, body: String) =
        "package $inPackage; class $name { @org.junit.jupiter.api.Test void checks() { $body } }"

    private val noTool = "org.junit.jupiter.api.Assertions.assertEquals(0, java.util.ServiceLoader.load(java.util.spi.ToolProvider.class)" +
        ".stream().filter(p -> p.type().getName().startsWith(\"dev.tool\")).count());"

    /** Bumps the library in `jpms`, committed. */
    private fun bump(project: File) {
        File(project, "jpms/pom.xml").edit { it.replace("<artifactId>tool</artifactId><version>1.0<", "<artifactId>tool</artifactId><version>1.1<") }
        git(project, "commit", "-q", "-am", "a bump")
    }

    /** Bumps the library in `jpms`, and checks that the run selects [probe], which the full run at that commit fails. */
    private fun assertBumpRuns(project: File, probe: String, why: String) {
        FunctionalMaven.run(maven, project, "verify", "-pl", "jpms").succeeded()
        bump(project)

        val selecting = FunctionalMaven.run(maven, project, "verify", "-pl", "jpms", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1").output
        // Last: a run without the selecting flag records, and would compare the bump with itself.
        val full = FunctionalMaven.run(maven, project, "verify", "-pl", "jpms")
        assertContains(full.output, "${probe.substringAfterLast('.')}.checks")
        assertEquals(1, full.exitCode, full.output)
        assertContains(selecting, "Running $probe")
        assertContains(selecting, why)
    }

    /** [modular]'s project on the library, with a test of `jpms` that runs [probe]. */
    private fun withTool(dir: File, probe: String): File = modular(File(dir, "project")).also { project ->
        File(project, "jpms/pom.xml").edit { it.replace("<artifactId>jpms</artifactId>", toolDependency(File(dir, "repo"))) }
        File(project, "jpms/src/test/java/module-info.java").edit { it.replace("requires dev.demo.jpms;", "requires dev.demo.jpms; requires dev.tool; uses java.util.spi.ToolProvider;") }
        File(project, "jpms/src/test/java/dev/demo/jpms/test/AaProbeTest.java").writeText(testClass("dev.demo.jpms.test", "AaProbeTest", probe))
        File(project, "jpms/src/test/java/dev/demo/jpms/test/ZzToolTest.java")
            .writeText(testClass("dev.demo.jpms.test", "ZzToolTest", "new dev.tool.Tool().name();"))
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a library")
    }

    @Test
    fun `a bumped module that gains a provider runs the test asking for one`(@TempDir dir: File) {
        tool(dir, File(dir, "repo"), "1.0")
        tool(dir, File(dir, "repo"), "1.1", "provides java.util.spi.ToolProvider with dev.tool.Tool;")

        assertBumpRuns(withTool(dir, noTool), "dev.demo.jpms.test.AaProbeTest", "changed its module descriptor")
    }

    @Test
    fun `a bumped module that gains a package runs the test probing for a class of it`(@TempDir dir: File) {
        tool(dir, File(dir, "repo"), "1.0")
        tool(dir, File(dir, "repo"), "1.1", extra = mapOf("dev/extra/Fast.java" to "package dev.extra; public class Fast { }"))
        val probe = "org.junit.jupiter.api.Assertions.assertThrows(ClassNotFoundException.class, () -> Class.forName(\"dev.extra.Fast\"));"

        assertBumpRuns(withTool(dir, probe), "dev.demo.jpms.test.AaProbeTest", "adds the package dev.extra")
    }

    @Test
    fun `with useModulePath off a bump narrows, and an argLine that hands the fork a module path runs every test`(@TempDir dir: File) {
        val service = mapOf("module-info.java" to "module dev.tool { exports dev.tool; provides java.util.spi.ToolProvider with dev.tool.Tool; }")
        for ((case, argLine) in mapOf("off" to "", "argLine" to "<argLine>@{argLine} --module-path ${dir.invariantSeparatorsPath}</argLine>")) {
            val work = File(dir, case).apply { mkdirs() }
            tool(work, File(work, "repo"), "1.0")
            tool(work, File(work, "repo"), "1.1", extra = service)
            val project = withTool(work, "new dev.demo.jpms.Alpha().value();")
            File(project, "jpms/pom.xml").edit {
                it.replace(
                    "</project>",
                    "<build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                        "<configuration><useModulePath>false</useModulePath>$argLine</configuration></plugin></plugins></build></project>",
                )
            }
            git(project, "commit", "-q", "-am", "the class path")
            FunctionalMaven.run(maven, project, "verify", "-pl", "jpms").succeeded()
            bump(project)

            val selecting = FunctionalMaven.run(maven, project, "verify", "-pl", "jpms", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1").succeeded().output

            assertContains(selecting, "Running dev.demo.jpms.test.ZzToolTest")
            assertEquals(case == "argLine", "Running dev.demo.jpms.test.AaProbeTest" in selecting, selecting)
            removeLibrary()
        }
    }

    @Test
    fun `an integration test whose module only the packaged jar declares runs over a bump that gains a provider`(@TempDir dir: File) {
        val repository = File(dir, "repo")
        tool(dir, repository, "1.0")
        tool(dir, repository, "1.1", "provides java.util.spi.ToolProvider with dev.tool.Tool;")
        val project = modular(File(dir, "project"))
        val module = File(project, "jpms")
        // As a plugin that adds the descriptor while packaging leaves it: in the jar, not in `target/classes`.
        val packaged = compile(
            File(dir, "packaged"),
            mapOf(
                "module-info.java" to "module dev.demo.jpms { exports dev.demo.jpms; requires dev.tool; uses java.util.spi.ToolProvider; }",
                "dev/demo/jpms/Alpha.java" to File(module, "src/main/java/dev/demo/jpms/Alpha.java").readText(),
            ),
            "--module-path", File(dir, "tool-1.0/classes").path,
        )
        packaged.copyRecursively(File(module, "packaged"))
        File(module, "src/main/java/module-info.java").delete()
        File(module, "src/test/java/module-info.java").delete()
        File(module, "src/test/java/dev/demo/jpms/test").deleteRecursively()
        for ((name, body) in mapOf("AaProbeIT" to noTool, "ZzToolIT" to "new dev.tool.Tool().name();")) {
            File(module, "src/test/java/dev/demo/jpms/$name.java").apply { parentFile.mkdirs() }.writeText(testClass("dev.demo.jpms", name, body))
        }
        File(module, "pom.xml").edit {
            it.replace("<artifactId>jpms</artifactId>", toolDependency(repository)).replace(
                "</project>",
                """
                <build><plugins>
                  <plugin><artifactId>maven-jar-plugin</artifactId>
                    <configuration><classesDirectory>${'$'}{project.basedir}/packaged</classesDirectory></configuration></plugin>
                  <plugin><artifactId>maven-failsafe-plugin</artifactId><version>3.5.6</version>
                    <configuration><runOrder>alphabetical</runOrder></configuration>
                    <executions><execution><goals><goal>integration-test</goal><goal>verify</goal></goals></execution></executions></plugin>
                </plugins></build></project>
                """.trimIndent(),
            )
        }
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "integration tests")

        assertBumpRuns(project, "dev.demo.jpms.AaProbeIT", "changed its module descriptor")
    }
}
