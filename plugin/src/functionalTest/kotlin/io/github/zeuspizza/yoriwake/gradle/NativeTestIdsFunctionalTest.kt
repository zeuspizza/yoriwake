package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * GraalVM's native plugin builds the native test image from the ids `test` lists, with no discovery
 * of its own: a test left out of `test` must be listed too, or it is missing from the image.
 */
class NativeTestIdsFunctionalTest : FunctionalTestSupport() {

    /**
     * [minimalBuild] with GraalVM's native plugin. The arguments that look for a GraalVM are emptied,
     * the tests' image only lists the ids it is given and the application's does nothing, so none is needed.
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
        // An application's image reads no test ids and does not wait for `test`, which empties their
        // directory as it starts.
        tasks.named("nativeCompile") { actions = emptyList() }
        tasks.named("nativeTestCompile") {
            actions = emptyList()
            val ids = layout.buildDirectory.dir("test-results/test/testlist").get().asFile
            val image = layout.buildDirectory.file("nativeTestCompile.txt").get().asFile
            doLast {
                val lists = ids.listFiles().orEmpty().filter { it.name.startsWith("junit-platform-unique-ids") }
                image.writeText(lists.joinToString("") { it.readText() })
            }
        }
    """.trimIndent()

    private val both = setOf("dev.sample.AlphaTest", "dev.sample.BetaTest")

    private val line = "builds its image from the tests that run here"

    /** More than a recording takes, so a class it could pick is picked. */
    private val budget = "-Pyoriwake.isolatedCaptureBudget=100x"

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

    private fun idText(dir: File, lists: (File) -> Boolean) =
        File(dir, "build/test-results/test/testlist").listFiles().orEmpty().filter(lists).joinToString("") { it.readText() }

    /** The test classes JUnit listed as `test` last ran. */
    private fun ids(dir: File) = classesIn(idText(dir) { "-yoriwake-" !in it.name })

    /** The test classes listed as left out of `test`'s last run. */
    private fun leftOut(dir: File) = classesIn(idText(dir) { "-yoriwake-" in it.name })

    @Test
    fun `an image made in the build that narrows holds the tests left out`(@TempDir dir: File) {
        recorded(dir)
        changeBeta(dir)

        val output = selecting(dir, "test", "nativeTestCompile")

        assertEquals(both, inTheImage(dir), output)
        assertEquals(setOf("dev.sample.BetaTest"), ids(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
    }

    @Test
    fun `the image holds every test after a run that left some out of the same tree`(@TempDir dir: File) {
        recorded(dir)
        changeBeta(dir)
        val narrowed = selecting(dir, "test")
        assertEquals(setOf("dev.sample.BetaTest"), ids(dir), narrowed)

        val output = selecting(dir, "test", "nativeTestCompile")

        assertEquals(both, inTheImage(dir), output)
    }

    @Test
    fun `an image a later build makes without the tests holds those an earlier run left out`(@TempDir dir: File) {
        recorded(dir)
        changeBeta(dir)
        val narrowed = selecting(dir, "test")
        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), narrowed)

        val output = runner(dir, "nativeTestCompile", "-x", "test").build().output

        assertEquals(both, inTheImage(dir), output)
    }

    @Test
    fun `an image a later build makes holds the tests a complement run left out`(@TempDir dir: File) {
        recorded(dir)
        changeBeta(dir)
        commit(dir, "change beta")
        runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD~1").build()
        val complement = runner(dir, "test", "-Pyoriwake.complement").build().output
        assertEquals(setOf("dev.sample.AlphaTest"), ids(dir), complement)

        val output = runner(dir, "nativeTestCompile", "-x", "test").build().output

        assertEquals(both, inTheImage(dir), output)
    }

    @Test
    fun `a test the build itself leaves out is not in the image either`(@TempDir dir: File) {
        // Recorded with every test, so selection knows the two the later build leaves out.
        val filtered = """

            if (providers.gradleProperty("fast").isPresent) {
                tasks.test { useJUnitPlatform { excludeTags("slow") }; filter { excludeTestsMatching("*.unwanted") } }
            }
        """.trimIndent()
        val three = "src/test/java/dev/sample/AlphaTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Tag;
            import org.junit.jupiter.api.Test;
            class AlphaTest {
                @Test void passes() { new Alpha().twice(1); }
                @Test @Tag("slow") void slow() { new Alpha().twice(2); }
                @Test void unwanted() { new Alpha().twice(3); }
            }
        """.trimIndent()
        build(dir, "build.gradle.kts" to graalVmBuild + "\n" + filtered, oneClass, three, secondClass, secondTest, classOrderByName)
        committed(dir)
        runner(dir, "test").build()
        changeBeta(dir)

        val output = selecting(dir, "test", "-Pfast")

        assertEquals(setOf("dev.sample.BetaTest"), ids(dir), output)
        val listed = idText(dir) { "-yoriwake-" in it.name }
        assertContains(listed, "[method:passes()]")
        assertFalse("slow" in listed || "unwanted" in listed, listed)
    }

    @Test
    fun `a later image holds the classes a budgeted recording ran in its own task`(@TempDir dir: File) {
        recorded(dir)
        changeBeta(dir)
        val recording = runner(dir, "test", "-Pyoriwake.isolatedCaptureBudget=100x").build().output
        assertContains(recording, "[yoriwake] :test: recording ")

        val output = runner(dir, "nativeTestCompile", "-x", "test").build().output

        assertEquals(both, inTheImage(dir), output)
    }

    @Test
    fun `a list of the tests left out that cannot be written is said`(@TempDir dir: File) {
        // A prefix naming a directory nothing makes: neither JUnit's list nor the one beside it can be written.
        val unwritable = "\ntasks.test { systemProperty(\"junit.platform.listeners.uid.tracking.output.file.prefix\", \"absent/ids\") }\n"
        build(dir, "build.gradle.kts" to graalVmBuild + unwritable, oneClass, oneTest, secondClass, secondTest, classOrderByName)
        committed(dir)
        runner(dir, "test").build()
        changeBeta(dir)

        val output = selecting(dir, "test")
        // Up to date, the second build would be silent about an image that lacks them.
        val again = selecting(dir, "test")

        for (said in listOf(output, again)) {
            assertContains(said, "[yoriwake] :test: could not list the tests this run left out in ")
            assertContains(said, "so a GraalVM native test image made from there lacks them")
        }
    }

    @Test
    fun `a build that lists its test ids for itself gets only those that ran`(@TempDir dir: File) {
        val listening = minimalBuild + "\n" + """
            tasks.test {
                val ids = layout.buildDirectory.dir("test-results/test/testlist").get().asFile
                systemProperty("junit.platform.listeners.uid.tracking.enabled", "true")
                systemProperty("junit.platform.listeners.uid.tracking.output.dir", ids.path)
                doFirst { ids.deleteRecursively() }
            }
        """.trimIndent()
        build(dir, "build.gradle.kts" to listening, oneClass, oneTest, secondClass, secondTest, classOrderByName)
        committed(dir)
        runner(dir, "test").build()
        changeBeta(dir)

        val output = selecting(dir, "test")

        assertEquals(setOf("dev.sample.BetaTest"), ids(dir), output)
        assertEquals(emptySet(), leftOut(dir), output)
    }

    @Test
    fun `the tests left out are listed for an image made outside GraalVM's plugin`(@TempDir dir: File) {
        val imageTask = "buildSrc/src/main/java/org/graalvm/buildtools/gradle/tasks/BuildNativeImageTask.java" to """
            package org.graalvm.buildtools.gradle.tasks;
            public abstract class BuildNativeImageTask extends org.gradle.api.DefaultTask {
                @org.gradle.api.tasks.Internal public abstract org.gradle.api.file.DirectoryProperty getTestListDirectory();
            }
        """.trimIndent()
        val script = minimalBuild + "\n" + """
            val ids = layout.buildDirectory.dir("test-results/test/testlist")
            tasks.test {
                systemProperty("junit.platform.listeners.uid.tracking.enabled", "true")
                systemProperty("junit.platform.listeners.uid.tracking.output.dir", ids.get().asFile.path)
                outputs.dir(ids)
            }
            tasks.register<org.graalvm.buildtools.gradle.tasks.BuildNativeImageTask>("nativeTestCompile") { testListDirectory.set(ids) }
        """.trimIndent()
        build(dir, "build.gradle.kts" to script, oneClass, oneTest, secondClass, secondTest, classOrderByName, imageTask)
        committed(dir)
        runner(dir, "test").build()
        changeBeta(dir)
        val alone = selecting(dir, "test")
        assertEquals(emptySet(), leftOut(dir), alone)

        val output = selecting(dir, "test", "nativeTestCompile")

        assertEquals(setOf("dev.sample.AlphaTest"), leftOut(dir), output)
    }

    @Test
    fun `an application image takes no test ids, so a budgeted recording isolates`(@TempDir dir: File) {
        recorded(dir)
        changeBeta(dir)

        val output = runner(dir, "test", "nativeCompile", budget).build().output

        assertContains(output, "[yoriwake] :test: recording ")
        assertFalse(line in output, output)
    }

    @Test
    fun `the image holds the tests left out under a reused configuration`(@TempDir dir: File) {
        recorded(dir)
        changeBeta(dir)
        // Optimistic mode leaves the map as it is, so the next run finds the inputs it was stored with.
        selecting(dir, "test", "nativeTestCompile", "-Pyoriwake.mode=optimistic")
        File(dir, "build/test-results").deleteRecursively()
        File(dir, "build/nativeTestCompile.txt").delete()

        val output = selecting(dir, "test", "nativeTestCompile", "-Pyoriwake.mode=optimistic")

        assertContains(output, "Reusing configuration cache")
        assertEquals(both, inTheImage(dir), output)
    }

    @Test
    fun `the image holds the tests left out of the complement run that makes it`(@TempDir dir: File) {
        recorded(dir)
        changeBeta(dir)
        commit(dir, "change beta")
        runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD~1").build()
        assertEquals(setOf("dev.sample.BetaTest"), ids(dir))

        val output = runner(dir, "test", "nativeTestCompile", "-Pyoriwake.complement").build().output

        assertEquals(both, inTheImage(dir), output)
        assertEquals(setOf("dev.sample.AlphaTest"), ids(dir), output)
    }

    @Test
    fun `a budgeted recording that makes the image leaves no class to a later task`(@TempDir dir: File) {
        recorded(dir)
        changeBeta(dir)

        val output = runner(dir, "test", "nativeTestCompile", budget).build().output

        assertEquals(both, inTheImage(dir), output)
        assertContains(output, "isolates no class, as :nativeTestCompile $line")
    }

    @Test
    fun `the image holds the classes a budgeted recording left to a task that never ran`(@TempDir dir: File) {
        listOf(emptyArray(), arrayOf(budget)).forEachIndexed { index, flags ->
            val root = File(dir, "case$index").apply { mkdirs() }
            recorded(root)
            changeBeta(root)
            runner(root, "test", budget, secondTask, "-x", "testYoriwakeIsolated").build()
            assertTrue(ids(root).size < both.size, "the recording picked no class")

            val output = runner(root, "test", "nativeTestCompile", *flags).build().output

            assertEquals(both, inTheImage(root), output)
        }
    }

    @Test
    fun `a second test task the image is not made from still isolates`(@TempDir dir: File) {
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

        val output = runner(dir, "test", "otherTest", "nativeTestCompile", budget).build().output

        assertEquals(both, inTheImage(dir), output)
        assertContains(output, "[yoriwake] :otherTest: recording ")
    }

    @Test
    fun `a budgeted recording isolates no class for an image build whose test ids cannot be read`(@TempDir dir: File) {
        val unreadable = "buildSrc/src/main/java/org/graalvm/buildtools/gradle/tasks/BuildNativeImageTask.java" to """
            package org.graalvm.buildtools.gradle.tasks;
            public abstract class BuildNativeImageTask extends org.gradle.api.DefaultTask {}
        """.trimIndent()
        val script = minimalBuild + "\ntasks.register<org.graalvm.buildtools.gradle.tasks.BuildNativeImageTask>(\"nativeTestCompile\")\n"
        build(dir, "build.gradle.kts" to script, oneClass, oneTest, secondClass, secondTest, classOrderByName, unreadable)
        committed(dir)
        runner(dir, "test").build()
        changeBeta(dir)

        val output = runner(dir, "test", "nativeTestCompile", budget).build().output

        assertEquals(both, ranTests(dir), output)
        assertContains(output, "isolates no class, as :nativeTestCompile $line")
    }

    @Test
    fun `the image holds every test after a run that left them all out`(@TempDir dir: File) {
        recorded(dir)
        File(dir, "build.gradle.kts").appendText("\n// a comment the build ignores\n")
        val narrowed = selecting(dir, "test")
        // An image build runs whenever the directory exists, and fails on one with no id.
        assertTrue(File(dir, "build/test-results/test/testlist").isDirectory, narrowed)
        assertEquals("", idText(dir) { "-yoriwake-" !in it.name }, narrowed)
        assertEquals(both, leftOut(dir), narrowed)

        val output = selecting(dir, "test", "nativeTestCompile")

        assertEquals(both, inTheImage(dir), output)
    }
}
