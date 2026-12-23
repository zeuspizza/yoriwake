package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * GraalVM's native plugin builds the native test image from the ids of the tests `test` ran, so a
 * test left out of `test` is missing from the image too: a build that makes the image runs them all.
 */
class NativeTestIdsFunctionalTest : FunctionalTestSupport() {

    /**
     * [minimalBuild] with GraalVM's native plugin. The arguments that look for a GraalVM are emptied
     * and the image builds only list the ids they are given, so none is needed.
     */
    private val graalVmBuild = minimalBuild.replace(
        "id(\"io.github.zeuspizza.yoriwake\")",
        "id(\"org.graalvm.buildtools.native\") version \"1.1.21\"\n    id(\"io.github.zeuspizza.yoriwake\")",
    ) + "\n" + """
        graalvmNative {
            metadataRepository { enabled = false }
            binaries.all {
                runtimeArgs.set(emptyList<String>())
                buildArgs.set(emptyList<String>())
            }
        }
        listOf("nativeCompile", "nativeTestCompile").forEach { name ->
            tasks.named(name) {
                actions = emptyList()
                val ids = layout.buildDirectory.dir("test-results/test/testlist").get().asFile
                val image = layout.buildDirectory.file(name + ".txt").get().asFile
                doLast { image.writeText(ids.listFiles().orEmpty().joinToString("") { it.readText() }) }
            }
        }
    """.trimIndent()

    private val both = setOf("dev.sample.AlphaTest", "dev.sample.BetaTest")

    private val line = "builds its image from the tests that run here"

    private fun recorded(dir: File) {
        build(dir, "build.gradle.kts" to graalVmBuild, oneClass, oneTest, secondClass, secondTest, classOrderByName)
        committed(dir)
        runner(dir, "test").build()
    }

    private fun selecting(dir: File, vararg args: String): String =
        runner(dir, *args, "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

    private fun classesIn(ids: String): Set<String> =
        Regex("\\[class:([^\\]]+)]").findAll(ids).map { it.groupValues[1] }.toSet()

    /** The test classes the ids the native test image was built from name. */
    private fun inTheImage(dir: File) = classesIn(File(dir, "build/nativeTestCompile.txt").readText())

    private fun idText(dir: File) = File(dir, "build/test-results/test/testlist").listFiles().orEmpty().joinToString("") { it.readText() }

    /** The test classes JUnit listed as `test` last ran. */
    private fun ids(dir: File) = classesIn(idText(dir))

    private fun refusal(dir: File) = decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE]

    @Test
    fun `a build that makes the native test image runs every test, so the image holds them all`(@TempDir dir: File) {
        recorded(dir)
        changeBeta(dir)

        val output = selecting(dir, "test", "nativeTestCompile")

        assertEquals(both, inTheImage(dir), output)
        assertEquals("native-test-ids", refusal(dir), output)
        assertContains(output, "[yoriwake] :test: :nativeTestCompile $line")
        assertContains(output, "running everything, so this run also captures")
    }

    @Test
    fun `the image holds every test after a run that left some out of the same tree`(@TempDir dir: File) {
        recorded(dir)
        changeBeta(dir)
        val narrowed = selecting(dir, "test")
        assertEquals(setOf("dev.sample.BetaTest"), ids(dir), narrowed)
        assertFalse(line in narrowed, narrowed)

        val output = selecting(dir, "test", "nativeTestCompile")

        assertEquals(both, inTheImage(dir), output)
        assertEquals("native-test-ids", refusal(dir), output)
    }

    @Test
    fun `an application image takes no test ids, so the run narrows`(@TempDir dir: File) {
        recorded(dir)
        changeBeta(dir)

        val output = selecting(dir, "test", "nativeCompile")

        assertEquals(setOf("dev.sample.BetaTest"), ids(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        assertFalse(line in output, output)
    }

    @Test
    fun `a reused configuration still runs every test for the image`(@TempDir dir: File) {
        recorded(dir)
        changeBeta(dir)
        // Optimistic mode leaves the map as it is, so the next run finds the inputs it was stored with.
        selecting(dir, "test", "nativeTestCompile", "-Pyoriwake.mode=optimistic")
        File(dir, "build/test-results").deleteRecursively()
        File(dir, "build/nativeTestCompile.txt").delete()

        val output = selecting(dir, "test", "nativeTestCompile", "-Pyoriwake.mode=optimistic")

        assertContains(output, "Reusing configuration cache")
        assertEquals(both, inTheImage(dir), output)
        assertEquals("native-test-ids", refusal(dir), output)
    }

    @Test
    fun `a complement run that makes the image runs every test`(@TempDir dir: File) {
        recorded(dir)
        changeBeta(dir)
        commit(dir, "change beta")
        runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD~1").build()
        assertEquals(setOf("dev.sample.BetaTest"), ids(dir))

        val output = runner(dir, "test", "nativeTestCompile", "-Pyoriwake.complement").build().output

        assertEquals(both, inTheImage(dir), output)
        assertEquals("native-test-ids", refusal(dir), output)
        assertContains(output, "map updated")
    }

    @Test
    fun `a budgeted recording that makes the image leaves no class to a later task`(@TempDir dir: File) {
        recorded(dir)
        // More than a recording takes, so a class it could pick is picked.
        val budget = "-Pyoriwake.isolatedCaptureBudget=100x"
        changeBeta(dir)

        val output = runner(dir, "test", "nativeTestCompile", budget).build().output

        assertEquals(both, inTheImage(dir), output)
        assertContains(output, "isolates no class, as :nativeTestCompile $line")
    }

    @Test
    fun `the image holds the classes a budgeted recording left to a task that never ran`(@TempDir dir: File) {
        val budget = "-Pyoriwake.isolatedCaptureBudget=100x"
        listOf(emptyArray(), arrayOf(budget)).forEachIndexed { index, flags ->
            val root = File(dir, "case$index").apply { mkdirs() }
            recorded(root)
            changeBeta(root)
            runner(root, "test", budget, "-x", "testYoriwakeIsolated").build()
            assertTrue(ids(root).size < both.size, "the recording picked no class")

            val output = runner(root, "test", "nativeTestCompile", *flags).build().output

            assertEquals(both, inTheImage(root), output)
        }
    }

    @Test
    fun `a second test task the image is not made from still narrows`(@TempDir dir: File) {
        val second = """

            tasks.register<Test>("otherTest") {
                useJUnitPlatform()
                testClassesDirs = sourceSets.test.get().output.classesDirs
                classpath = sourceSets.test.get().runtimeClasspath
            }
        """.trimIndent()
        build(dir, "build.gradle.kts" to graalVmBuild + "\n" + second, oneClass, oneTest, secondClass, secondTest, classOrderByName)
        committed(dir)
        runner(dir, "test", "otherTest").build()
        changeBeta(dir)

        val output = selecting(dir, "test", "otherTest", "nativeTestCompile")

        assertEquals(both, inTheImage(dir), output)
        assertFalse(":otherTest: :nativeTestCompile" in output, output)
        assertContains(output, "[yoriwake] :otherTest: narrowing")
    }

    @Test
    fun `an image build whose test ids cannot be read runs every test`(@TempDir dir: File) {
        val unreadable = "buildSrc/src/main/java/org/graalvm/buildtools/gradle/tasks/BuildNativeImageTask.java" to """
            package org.graalvm.buildtools.gradle.tasks;
            public abstract class BuildNativeImageTask extends org.gradle.api.DefaultTask {}
        """.trimIndent()
        val script = minimalBuild + "\ntasks.register<org.graalvm.buildtools.gradle.tasks.BuildNativeImageTask>(\"nativeTestCompile\")\n"
        build(dir, "build.gradle.kts" to script, oneClass, oneTest, secondClass, secondTest, classOrderByName, unreadable)
        committed(dir)
        runner(dir, "test").build()
        changeBeta(dir)

        val output = selecting(dir, "test", "nativeTestCompile")

        assertEquals(both, ranTests(dir), output)
        assertEquals("native-test-ids", refusal(dir), output)
    }

    @Test
    fun `the image holds every test after a run that left them all out`(@TempDir dir: File) {
        recorded(dir)
        File(dir, "build.gradle.kts").appendText("\n// a comment the build ignores\n")
        val narrowed = selecting(dir, "test")
        // An image build runs whenever the directory exists, and fails on one with no id.
        assertTrue(File(dir, "build/test-results/test/testlist").isDirectory, narrowed)
        assertEquals("", idText(dir), narrowed)

        val output = selecting(dir, "test", "nativeTestCompile")

        assertEquals(both, inTheImage(dir), output)
    }
}
