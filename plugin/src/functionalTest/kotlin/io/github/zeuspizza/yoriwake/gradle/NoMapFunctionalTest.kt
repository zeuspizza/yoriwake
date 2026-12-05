package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * A selecting run with no map runs every test and builds one. Its record names the missing map,
 * not the first table of it a rule could not read.
 */
class NoMapFunctionalTest : FunctionalTestSupport() {

    private val bothTests = setOf("dev.sample.AlphaTest", "dev.sample.BetaTest")

    @Test
    fun `a selecting run with no map names the missing map and the next one narrows`(@TempDir dir: File) {
        committedWithAlphaChanged(dir)

        val first = select(dir, "HEAD~1")

        assertEquals(bothTests, ranTests(dir), first)
        val notes = decisionNotes(dir)
        assertFalse("refusal-kind" in notes, "a rule that reads the map refused: $notes\n$first")
        assertEquals("map-unusable", notes["full-run-kind"], first)
        assertEquals("no-map", notes["rules"], first)
        assertContains(first, "no map was found")

        changeBeta(dir)
        val second = select(dir)

        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), second)
    }

    @Test
    fun `a selecting run with no map names it when narrowDependencies judges a build file`(@TempDir dir: File) {
        committedWithAlphaChanged(dir)
        File(dir, "build.gradle.kts").appendText(System.lineSeparator() + "// edited")
        commit(dir, "build file")

        val output = select(dir, "HEAD~2", "-Pyoriwake.narrowDependencies")

        assertEquals(bothTests, ranTests(dir), output)
        assertFalse("refusal-kind" in decisionNotes(dir), output)
        assertEquals("no-map", decisionNotes(dir)["rules"], output)
    }

    @Test
    fun `a selecting run with no map names the missing map when a declared path changed`(@TempDir dir: File) {
        val declaring = minimalBuild + System.lineSeparator() + """yoriwake { dependsOn("test", "/docker/**") }"""
        build(dir, "build.gradle.kts" to declaring, "docker/fixture.json" to "{\"rows\": 1}\n", oneClass, oneTest, secondClass, secondTest)
        ignoreBuildOutputs(dir)
        git(dir, "init", "-q")
        commit(dir, "base")
        File(dir, "docker/fixture.json").writeText("{\"rows\": 2}\n")
        commit(dir, "fixture")

        val output = select(dir, "HEAD~1")

        assertEquals(bothTests, ranTests(dir), output)
        val notes = decisionNotes(dir)
        assertFalse("refusal-kind" in notes, "the declared path refused: $notes\n$output")
        assertEquals("map-unusable", notes["full-run-kind"], output)
        assertEquals("no-map", notes["rules"], output)
        assertContains(output, "no map was found")
        assertFalse("which dependsOn declares" in output, output)
    }

    @Test
    fun `a map with no digest table still names the table`(@TempDir dir: File) {
        committedWithAlphaChanged(dir)
        runner(dir, "test").build()
        changeBeta(dir)
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        check(File(mapDir, CoverageDecoder.CLASS_DIGESTS_FILE).delete()) { "the capture recorded no digest table" }

        val output = select(dir)

        assertEquals(bothTests, ranTests(dir), output)
        assertEquals("bytes-unrecorded", decisionNotes(dir)["refusal-kind"], output)
    }

    /** A two-class sample with no map, whose last commit changed Alpha. */
    private fun committedWithAlphaChanged(dir: File) {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest, classOrderByName)
        ignoreBuildOutputs(dir)
        git(dir, "init", "-q")
        commit(dir, "base")
        File(dir, oneClass.first).writeText(oneClass.second.replace("n * 2", "n + n"))
        commit(dir, "alpha")
    }

    private fun select(dir: File, base: String = "HEAD", vararg flags: String): String {
        File(dir, "build/test-results").deleteRecursively()
        return runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=$base", *flags).build().output
    }
}
