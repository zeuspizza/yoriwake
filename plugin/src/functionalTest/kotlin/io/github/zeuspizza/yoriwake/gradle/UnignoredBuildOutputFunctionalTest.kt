package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A project whose `.gitignore` names neither `build/` nor `.gradle/`: what a build writes there is no
 * change, as where git ignores it, while a file git tracks there and one in a source tree still count.
 */
class UnignoredBuildOutputFunctionalTest : FunctionalTestSupport() {

    private val alpha = "dev.sample.AlphaTest"
    private val beta = "dev.sample.BetaTest"

    /** The two-class sample with [files] and [script] added, committed with an empty `.gitignore`. */
    private fun unignored(dir: File, vararg files: Pair<String, String>, script: String = "") {
        build(
            dir, "build.gradle.kts" to "$minimalBuild\n$script\n", oneClass, oneTest, secondClass, secondTest, classOrderByName,
            ".gitignore" to "", *files,
        )
        git(dir, "init")
        // No such file: the machine's own list may well name `build/`.
        git(dir, "config", "core.excludesFile", File(dir, ".git/no-excludes").absolutePath)
        commit(dir, "base")
    }

    /** A test class that reads the first line of [path], when there is such a file. */
    private fun reader(name: String, path: String, annotation: String = "") = "src/test/java/dev/sample/$name.java" to """
        package dev.sample;
        import java.io.*;
        class $name {
            @org.junit.jupiter.api.Test $annotation void reads() throws Exception {
                File file = new File("$path");
                if (file.exists()) try (BufferedReader in = new BufferedReader(new FileReader(file))) { in.readLine(); }
            }
        }
    """.trimIndent()

    private fun write(dir: File, path: String, text: String) = File(dir, path).apply { parentFile.mkdirs() }.writeText(text)

    // So that a test runs for what it read itself, never for what another in its JVM did.
    private val jvmPerClass = "tasks.test { setForkEvery(1) }"

    private fun assertRan(expected: String, dir: File, output: String) = assertTrue("dev.sample.$expected" in ranTests(dir), output)

    private fun select(dir: File, vararg arguments: String): String {
        File(dir, "build/test-results").deleteRecursively()
        return runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", *arguments).build().output
    }

    @Test
    fun `build output git does not ignore is no change`(@TempDir dir: File) {
        unignored(dir)
        runner(dir, "test").build()
        // Fails for a path git ignores, which would show nothing here.
        git(dir, "add", "--dry-run", "build", ".gradle")

        val unedited = select(dir)
        assertEquals(setOf(alpha, beta), ranTests(dir), unedited)
        assertEquals("empty-change-set", decisionNotes(dir)[AgentContract.FULL_RUN_KIND_NOTE], unedited)

        changeBeta(dir)
        val edited = select(dir)

        assertEquals(setOf(beta), ranTests(dir), edited)
        assertContains(edited, "0 paths coverage cannot see")
        assertFalse(edited.lines().any { "[yoriwake]" in it && ("build/classes" in it || " .gradle/" in it) }, edited)
    }

    @Test
    fun `a tracked file below the build directory counts, edited or removed from the index since the base`(@TempDir dir: File) {
        val kept = "build/kept/data.txt"
        unignored(dir, reader("KeptTest", kept), kept to "a\n", script = jvmPerClass)
        runner(dir, "test").build()
        changeBeta(dir)
        val same = select(dir)
        assertEquals(setOf(beta), ranTests(dir), same)

        write(dir, kept, "b\n")
        assertRan("KeptTest", dir, select(dir))
        git(dir, "rm", "-q", "--cached", kept)
        assertRan("KeptTest", dir, select(dir))
    }

    @Test
    fun `a new file below a directory named build or gradle's own in a source tree counts, and so does its next edit`(@TempDir dir: File) {
        // Beside a build script alone, as no settings file marks the directory for a rule of its own.
        val fixture = "fixtures/sample/build/expected.txt"
        val state = "fixtures/project/.gradle/state.txt"
        unignored(
            dir, reader("FixtureTest", fixture), reader("StateTest", state), "fixtures/sample/build.gradle" to "", script = jvmPerClass,
        )
        runner(dir, "test").build()
        changeBeta(dir)

        // The results are left in place, as deleting them runs the task again by itself.
        fun again() = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build()
        for ((test, path) in listOf("FixtureTest" to fixture, "StateTest" to state)) {
            write(dir, path, "a\n")
            assertRan(test, dir, select(dir))
            val same = again()
            assertEquals(TaskOutcome.UP_TO_DATE, same.task(":test")?.outcome, same.output)
            write(dir, path, "b\n")
            val edited = again()
            assertEquals(TaskOutcome.SUCCESS, edited.task(":test")?.outcome, edited.output)
            File(dir, path).delete()
        }
    }

    @Test
    fun `generated output counts on the test classpath, and read by path under buildOutputStrict alone`(@TempDir dir: File) {
        val generated = "build/fixture/stamp.txt"
        val entry = "src/test/java/dev/sample/EntryTest.java" to """
            package dev.sample;
            class EntryTest {
                @org.junit.jupiter.api.Test void reads() throws Exception {
                    try (java.io.InputStream in = EntryTest.class.getResourceAsStream("/entry.txt")) { in.read(); }
                }
            }
        """.trimIndent()
        val tag = "@org.junit.jupiter.api.Tag(\"yoriwake-depends-on:/$generated\")"
        unignored(
            dir, entry, reader("StampTest", generated, tag),
            script = """
                val generate by tasks.registering {
                    val entry = providers.gradleProperty("entry").orElse("a")
                    val stamp = providers.gradleProperty("stamp").orElse("a")
                    val resources = layout.buildDirectory.dir("generated/entry")
                    val fixture = layout.buildDirectory.file("fixture/stamp.txt")
                    inputs.property("entry", entry)
                    inputs.property("stamp", stamp)
                    outputs.dir(resources)
                    outputs.file(fixture)
                    doLast {
                        resources.get().file("entry.txt").asFile.writeText(entry.get() + "\n")
                        fixture.get().asFile.writeText(stamp.get() + "\n")
                        // Past a coarse clock's tick: a file as new as the test task's start counts as written while its tests ran.
                        Thread.sleep(50)
                    }
                }
                sourceSets.test { output.dir(mapOf("builtBy" to generate), layout.buildDirectory.dir("generated/entry")) }
                tasks.test { dependsOn(generate) }
                $jvmPerClass
                yoriwake { dependsOn("test", "/$generated") }
            """.trimIndent(),
        )
        val strict = "-Pyoriwake.buildOutputStrict"
        runner(dir, "test", strict).build()
        changeBeta(dir)

        val moved = select(dir, "-Pstamp=b")
        assertEquals(setOf(beta), ranTests(dir), moved)
        assertContains(moved, "dependsOn entry '/$generated' matches no file")
        assertContains(moved, Regex("tag 'yoriwake-depends-on:/$generated' on \\S+ matches no file"))
        val explained = runner(dir, "yoriwakeExplainTest", "-Pyoriwake.base=HEAD", "-Pstamp=b").build().output
        assertContains(explained, "dependsOn entry '/$generated' matches no file")
        assertFalse(explained.lines().any { "[yoriwake]" in it && "build/classes" in it }, explained)

        assertRan("StampTest", dir, select(dir, strict, "-Pstamp=c"))
        assertRan("EntryTest", dir, select(dir, "-Pentry=b"))
    }

    @Test
    fun `a build directory of another name or shared by two modules is build output, one that holds sources is not`(@TempDir dir: File) {
        val modules = listOf("a", "b", "c")
        unignored(
            dir, *modules.flatMap { module -> listOf(oneClass, oneTest, secondClass, secondTest, classOrderByName).map { (path, text) -> "$module/$path" to text } }.toTypedArray(),
            "a/build.gradle.kts" to "$minimalBuild\nlayout.buildDirectory.set(rootDir.resolve(\"out\"))\n",
            "b/build.gradle.kts" to "$minimalBuild\nlayout.buildDirectory.set(rootDir.resolve(\"out\"))\n",
            "c/build.gradle.kts" to "$minimalBuild\nlayout.buildDirectory.set(projectDir)\n",
        )
        File(dir, "settings.gradle.kts").appendText("\ninclude(\"a\", \"b\", \"c\")\n")
        commit(dir, "modules")
        fun edit(module: String) = File(dir, "$module/${secondClass.first}").appendText("\n// edited\n")
        fun selected(module: String, results: String): Set<String> {
            File(dir, "$results/test-results").deleteRecursively()
            runner(dir, ":$module:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build()
            return File(dir, "$results/test-results/test").list().orEmpty().filter { it.endsWith(".xml") }.map { it.removePrefix("TEST-").removeSuffix(".xml") }.toSet()
        }

        runner(dir, ":a:test").build()
        edit("a")
        assertEquals(setOf(beta), selected("a", "out"))

        // Last, as what this one writes counts for the others too.
        runner(dir, ":c:test").build()
        edit("c")
        write(dir, "c/notes.txt", "a\n")
        assertEquals(setOf(alpha, beta), selected("c", "c"))
    }

    @Test
    fun `the output of buildSrc and of an included build is no change, and the doctor names none`(@TempDir dir: File) {
        unignored(
            dir, "buildSrc/build.gradle.kts" to "plugins { java }\n", "buildSrc/src/main/java/Conventions.java" to "class Conventions {}\n",
            // Named in `pluginManagement`, and by the included build alone.
            "conventions/settings.gradle.kts" to "", "conventions/build.gradle.kts" to "",
            "logic/nested/settings.gradle.kts" to "", "logic/nested/build.gradle.kts" to "",
            "logic/settings.gradle.kts" to "rootProject.name = \"logic\"\nincludeBuild(\"nested\")\n", "logic/build.gradle.kts" to "plugins { java }\ngroup = \"dev.logic\"\n",
            "logic/src/main/java/Logic.java" to "public class Logic {}\n",
            script = "dependencies { implementation(\"dev.logic:logic\") }",
        )
        File(dir, "settings.gradle.kts").writeText(
            "pluginManagement { includeBuild(\"conventions\") }\nrootProject.name = \"sample\"\nincludeBuild(\"logic\")\n",
        )
        commit(dir, "included")
        runner(dir, "test").build()
        write(dir, "conventions/build/out.txt", "a\n")
        write(dir, "logic/nested/build/out.txt", "a\n")
        assertTrue(File(dir, "logic/build").isDirectory && File(dir, "buildSrc/build").isDirectory)
        changeBeta(dir)

        val output = select(dir)
        assertEquals(setOf(beta), ranTests(dir), output)
        assertContains(output, "0 paths coverage cannot see")

        write(dir, "logic/build/new.txt", "a\n")
        assertContains(select(dir), "Configuration cache entry reused")

        val explained = runner(dir, "yoriwakeExplainTest", "-Pyoriwake.base=HEAD").build().output
        assertContains(explained, "would run 1 of 2 known tests")

        write(dir, "fixture-data.txt", "read by no one\n")
        val doctor = runner(dir, "yoriwakeDoctorTest", "-Pyoriwake.base=HEAD").build().output
        assertContains(doctor, "fixture-data.txt")
        assertFalse("build/classes" in doctor || "logic/build" in doctor, doctor)
    }
}
