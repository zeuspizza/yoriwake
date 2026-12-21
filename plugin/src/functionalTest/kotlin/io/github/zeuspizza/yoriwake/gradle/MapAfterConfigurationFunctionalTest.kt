package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A map that is not the one the build was configured from, put in place before the test JVM starts:
 * by a second build in the same checkout, or by a task or action that restores one. The change set was
 * taken without the diff from that map's capture commit, so nothing may be left out on it.
 */
class MapAfterConfigurationFunctionalTest : FunctionalTestSupport() {

    private var edits = 0

    /**
     * A map captured at a first commit and copied to `build/saved-map`; a second commit that edits the
     * file AaFixtureTest reads, off the classpath so only git names it. `restoreMap` puts the saved
     * map back, as the test task's own `doFirst` does with `-PrestoreFirst`.
     */
    private fun capturedThenCommitted(dir: File, commits: Boolean = true) {
        val restores = minimalBuild + """

            val restoreMap by tasks.registering {
                val root = layout.projectDirectory.asFile
                doLast { File(root, "build/saved-map").copyRecursively(File(root, ".gradle/yoriwake"), overwrite = true) }
            }
            tasks.test {
                mustRunAfter(restoreMap)
                if (project.hasProperty("restoreFirst")) {
                    val root = layout.projectDirectory.asFile
                    doFirst { File(root, "build/saved-map").copyRecursively(File(root, ".gradle/yoriwake"), overwrite = true) }
                }
            }
        """.trimIndent()
        build(
            dir, "build.gradle.kts" to restores, oneClass, oneTest, secondClass, secondTest, classOrderByName,
            "fixtures/data.txt" to "one",
            "src/test/java/dev/sample/AaFixtureTest.java" to """
                package dev.sample;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertTrue;
                class AaFixtureTest {
                    @Test void reads() { assertTrue(new java.io.File("fixtures/data.txt").isFile()); }
                }
            """.trimIndent(),
        )
        committed(dir)
        runner(dir, "test").build()
        File(dir, ".gradle/yoriwake").copyRecursively(File(dir, "build/saved-map"))
        if (!commits) return
        File(dir, "fixtures/data.txt").writeText("two")
        commit(dir, "a file only AaFixtureTest reads")
    }

    /** Selects from HEAD, with a new uncommitted change to Beta so that change set is not empty. */
    private fun select(dir: File, vararg args: String): String {
        changeBeta(dir)
        File(dir, "src/main/java/dev/sample/Beta.java").run { writeText(readText().replace("n + n + n", "n + n + n" + " - 0".repeat(edits++))) }
        File(dir, "build/test-results").deleteRecursively()
        return runner(dir, *args, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output
    }

    @Test
    fun `a map restored after configuration is not selected from`(@TempDir dir: File) {
        capturedThenCommitted(dir)
        assertTrue(File(dir, ".gradle/yoriwake").deleteRecursively())

        val output = select(dir, "restoreMap")

        assertContains(ranTests(dir), "dev.sample.AaFixtureTest", output)
        assertEquals("change-set-stale", decisionNotes(dir)["refusal-kind"], output)
    }

    @Test
    fun `a map restored by the test task's own first action is not selected from`(@TempDir dir: File) {
        capturedThenCommitted(dir)
        assertTrue(File(dir, ".gradle/yoriwake").deleteRecursively())

        val output = select(dir, "-PrestoreFirst")

        assertContains(ranTests(dir), "dev.sample.AaFixtureTest", output)
        assertEquals("change-set-stale", decisionNotes(dir)["refusal-kind"], output)
    }

    @Test
    fun `a map replaced after configuration by one captured earlier is not selected from`(@TempDir dir: File) {
        capturedThenCommitted(dir)
        runner(dir, "test", "--rerun-tasks").build()

        val output = select(dir, "restoreMap")

        assertContains(ranTests(dir), "dev.sample.AaFixtureTest", output)
        assertEquals("change-set-stale", decisionNotes(dir)["refusal-kind"], output)
    }

    @Test
    fun `a map without a capture commit restored after configuration is not selected from`(@TempDir dir: File) {
        capturedThenCommitted(dir)
        assertTrue(File(dir, ".gradle/yoriwake").deleteRecursively())
        assertTrue(File(dir, "build/saved-map").listFiles()!!.single(File::isDirectory).resolve("capture-commit").delete())

        val output = select(dir, "restoreMap")

        assertContains(ranTests(dir), "dev.sample.AaFixtureTest", output)
        assertEquals("change-set-stale", decisionNotes(dir)["refusal-kind"], output)
    }

    @Test
    fun `a run refused over another map records its own`(@TempDir dir: File) {
        // No class changed, which would leave a map at a known commit as it is.
        capturedThenCommitted(dir)
        runner(dir, "test", "--rerun-tasks").build()
        val stamp = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory).resolve("capture-commit")
        val head = stamp.readText()
        File(dir, "fixtures/data.txt").writeText("three")

        val output = runner(dir, "restoreMap", "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        assertEquals("change-set-stale", decisionNotes(dir)["refusal-kind"], output)
        assertEquals(head, stamp.readText(), output)
    }

    @Test
    fun `the same map put back after configuration still narrows`(@TempDir dir: File) {
        capturedThenCommitted(dir, commits = false)

        val output = select(dir, "restoreMap")

        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), output)
        assertEquals(null, decisionNotes(dir)["refusal-kind"], output)
    }

    @Test
    fun `a selecting run after the one that recorded the first map narrows`(@TempDir dir: File) {
        // The first run stores its configuration with no map; the second must not hold that against
        // the map the first one recorded.
        capturedThenCommitted(dir)
        assertTrue(File(dir, ".gradle/yoriwake").deleteRecursively())
        val first = select(dir)
        assertContains(ranTests(dir), "dev.sample.AaFixtureTest", first)

        val second = select(dir)

        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), second)
        assertEquals(null, decisionNotes(dir)["refusal-kind"], second)
    }
}
