package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.FieldSource
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A project whose `.gitignore`, if it has one, does not name `target/`: what a build writes there is
 * no change, as where git ignores it, while a file git tracks there and a source still count.
 */
class UnignoredBuildOutputFunctionalTest : SelectionFunctionalFixture() {

    private fun write(project: File, path: String, text: String) =
        File(project, path).apply { parentFile.mkdirs() }.writeText(text)

    /** The demo without a `.gitignore`, changed by [edit] and committed. */
    private fun unignored(dir: File, edit: (File) -> Unit = {}): File = FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
        project.walkTopDown().filter { it.name == "target" && it.isDirectory }.toList().forEach { it.deleteRecursively() }
        edit(project)
        git(project, "init", "-q")
        // No such file: the machine's own list may well name `target/`.
        git(project, "config", "core.excludesFile", File(project, ".git/no-excludes").absolutePath)
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "demo")
    }

    private fun changeGreeter(project: File) = File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").appendText("\n// edited\n")

    private fun selecting(project: File, vararg arguments: String): String =
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD", *arguments)
            .succeeded().output

    @ParameterizedTest
    @FieldSource("io.github.zeuspizza.yoriwake.maven.FunctionalMaven#MATRIX")
    fun `after verify a change to one class narrows as where git ignores target`(version: String, @TempDir dir: File) {
        val project = unignored(dir)
        FunctionalMaven.run(version, project, "verify").succeeded()
        assertContains(git(project, "status", "--porcelain", "--untracked-files=all"), "lib/target/maven-archiver/pom.properties")
        editGreeter(project)

        val output = FunctionalMaven.run(version, project, "verify", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1").succeeded().output

        listOf("lib", "app", "kotlin", "modp").forEach { assertContains(selectingLine(output, it), "0 paths coverage cannot see", message = output) }
        assertFalse("Running dev.demo.kt.AreaTest" in output, output)
        assertFalse("Running dev.demo.modp.ModTest" in output, output)
        assertContains(output, "Running dev.demo.lib.GreeterTest")
        assertFalse("Running dev.demo.lib.CounterTest" in output, output)
        assertFalse(output.lines().any { "[yoriwake]" in it && "pom.properties" in it }, output)
    }

    /** A test class of `lib` that runs [body], sorted before the test of the edited class, which would keep it. */
    private fun readerTest(project: File, name: String, body: String, tag: String = "") = write(
        project, "lib/src/test/java/dev/demo/lib/$name.java",
        """
        package dev.demo.lib;
        import java.nio.file.*;
        class $name {
            @org.junit.jupiter.api.Test $tag void reads() throws Exception { $body }
        }
        """.trimIndent(),
    )

    private fun ran(output: String, test: String) = "Running dev.demo.lib.$test" in output

    @Test
    fun `below target a tracked file and one on the test classpath still count, an untracked one read by path under buildOutputStrict alone`(@TempDir dir: File) {
        val stamp = "lib/target/fixture/stamp.txt"
        val tracked = "lib/target/kept/data.txt"
        val onClasspath = "lib/target/classes/generated.txt"
        val project = unignored(dir) {
            readerTest(it, "DataTest", "Files.readString(Path.of(\"target/kept/data.txt\"));")
            readerTest(it, "EntryTest", "EntryTest.class.getResourceAsStream(\"/generated.txt\").readAllBytes();")
            readerTest(it, "FixtureTest", "Files.readString(Path.of(\"target/fixture/stamp.txt\"));", "@org.junit.jupiter.api.Tag(\"yoriwake-depends-on:/$stamp\")")
            write(it, tracked, "a\n")
            intoPom(
                it, "lib",
                "<build><plugins><plugin><groupId>io.github.zeuspizza</groupId><artifactId>yoriwake-maven-plugin</artifactId><configuration>" +
                    "<dependsOn><entry>default-test=/$stamp</entry></dependsOn></configuration></plugin></plugins></build>",
            )
        }
        write(project, stamp, "a\n")
        write(project, onClasspath, "a\n")
        Thread.sleep(50)
        val strict = "-Dyoriwake.buildOutputStrict"
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", strict).succeeded()
        changeGreeter(project)

        val same = selecting(project, strict)
        assertEquals(emptyList(), listOf("DataTest", "EntryTest", "FixtureTest").filter { ran(same, it) }, same)

        write(project, stamp, "b\n")
        val plain = selecting(project)
        assertEquals(emptyList(), listOf("DataTest", "EntryTest", "FixtureTest").filter { ran(plain, it) }, plain)
        assertContains(plain, "dependsOn entry '/$stamp' matches no file")
        assertContains(plain, Regex("tag 'yoriwake-depends-on:/$stamp' on \\S+ matches no file"))
        val explained = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:explain", "-pl", "lib", "-Dyoriwake.base=HEAD").succeeded().output
        assertContains(explained, "dependsOn entry '/$stamp' matches no file")
        assertTrue(ran(selecting(project, strict), "FixtureTest"))

        write(project, onClasspath, "b\n")
        assertTrue(ran(selecting(project), "EntryTest"))
        write(project, onClasspath, "a\n")

        write(project, tracked, "b\n")
        assertTrue(ran(selecting(project), "DataTest"))
        // Untracked now, but tracked at the base.
        git(project, "rm", "-q", "--cached", tracked)
        assertTrue(ran(selecting(project), "DataTest"))
    }

    @Test
    fun `a new file in a module that builds into its own directory counts`(@TempDir dir: File) {
        val project = unignored(dir) { intoPom(it, "lib", "<build><directory>\${project.basedir}</directory></build>") }
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        changeGreeter(project)
        write(project, "lib/notes.txt", "a\n")

        val output = selecting(project)

        assertTrue(ran(output, "CounterTest"), output)
        assertFalse("0 paths coverage cannot see" in selectingLine(output, "lib"), output)
    }

    @Test
    fun `the doctor names no file below target, and the untracked file beside it`(@TempDir dir: File) {
        val project = unignored(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        write(project, "fixture-data.txt", "read by no one\n")

        val output = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib").succeeded().output

        assertContains(output, "fixture-data.txt")
        assertFalse("pom.properties" in output, output)
    }
}
