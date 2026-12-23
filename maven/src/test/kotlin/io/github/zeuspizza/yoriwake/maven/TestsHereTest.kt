package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** An execution is said to have no tests only where nothing says it might. */
class TestsHereTest {

    @TempDir
    lateinit var dir: File

    private fun here(
        values: Map<String, String> = emptyMap(),
        lists: Set<String> = emptySet(),
        properties: Map<String, String> = emptyMap(),
    ) = TestsHere(File(dir, "target/test-classes"), File(dir, "target"), dir, values::get, { it in lists }, properties::get)

    private fun write(path: String, text: String = "") = File(dir, path).apply { parentFile.mkdirs() }.writeText(text)

    @Test
    fun `no compiled test class is none, wherever the POM puts them`() {
        assertTrue(here(mapOf("testClassesDirectory" to "\${project.build.testOutputDirectory}")).noneCompiled())
        write("target/it-classes/a/AIT.class")
        assertTrue(here().noneCompiled())
        assertFalse(here(mapOf("testClassesDirectory" to "\${project.build.directory}/it-classes")).noneCompiled())
        assertFalse(here(mapOf("testClassesDirectory" to "\${nobody.knows}")).noneCompiled())
        write("target/test-classes/a/ATest.class")
        assertFalse(here().noneCompiled())
    }

    @Test
    fun `tests taken from elsewhere are not none`() {
        assertFalse(here(lists = setOf("dependenciesToScan")).noneCompiled())
        assertFalse(here(lists = setOf("suiteXmlFiles")).noneCompiled())
        assertFalse(here(properties = mapOf("surefire.suiteXmlFiles" to "testng.xml")).noneCompiled())
        // The goal's own default, which names a property nobody set.
        assertTrue(here(mapOf("dependenciesToScan" to "\${dependenciesToScan}")).noneCompiled())
    }

    @Test
    fun `a test source not compiled yet is a test`() {
        assertTrue(here().noneWritten(emptyList()))
        write("src/it/java/a/AIT.java")
        assertTrue(here().noneWritten(emptyList()))
        assertFalse(here().noneWritten(listOf(File("src/it/java"))))
        // Where another language's plugin finds its own, which no root names.
        write("src/test/kotlin/a/ATest.kt")
        assertFalse(here().noneWritten(emptyList()))
    }

    @Test
    fun `a class compiled after the last build says its fact is out of date`() {
        val facts = File(dir, "task-facts").apply { writeText("noTests=true") }
        write("target/test-classes/a/ATest.class")
        val compiled = File(dir, "target/test-classes/a/ATest.class")
        compiled.setLastModified(facts.lastModified() - 5_000)
        assertFalse(here().compiledAfter(facts))
        compiled.setLastModified(facts.lastModified() + 5_000)
        assertTrue(here().compiledAfter(facts))
    }

    @Test
    fun `the reports say what ran only where they are written`() {
        val reports = File(dir, "reports")
        assertEquals(emptyMap(), here().reportsNow(reports))
        write("reports/TEST-a.ATest.xml", "<testsuite/>")
        write("reports/a.ATest.txt")
        assertEquals(setOf("TEST-a.ATest.xml"), here().reportsNow(reports)?.keys)
        write("reports/2026-01-01T00-00-00_000-jvmRun1.dumpstream")
        assertEquals(2, here().reportsNow(reports)?.size, "a crashed test JVM's dump")
        assertNull(here().reportsNow(null))
        assertNull(here().reportsNow(reports, reporterOff = true))
        assertNull(here(mapOf("disableXmlReport" to "true")).reportsNow(reports))
        assertNull(here(properties = mapOf("disableXmlReport" to "true")).reportsNow(reports))
    }
}
