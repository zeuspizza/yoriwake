package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Each test's result during a replayed build, from the reports its execution wrote. */
class ReplayTrialTest {

    @Test
    fun `each test case of a report written since the execution started is one line, an older report none`(@TempDir dir: File) {
        File(dir, "TEST-dev.demo.lib.CounterTest.xml").writeText(
            """
            <testsuite name="dev.demo.lib.CounterTest" tests="3">
              <testcase name="doubles" classname="dev.demo.lib.CounterTest"><failure message="x"/></testcase>
              <testcase name="adds()" classname="dev.demo.lib.CounterTest"/>
              <testcase name="later" classname="dev.demo.lib.CounterTest"><skipped/></testcase>
            </testsuite>
            """.trimIndent(),
        )
        File(dir, "TEST-dev.demo.lib.OldTest.xml").apply {
            writeText("<testsuite><testcase name=\"gone\" classname=\"dev.demo.lib.OldTest\"/></testsuite>")
            setLastModified(System.currentTimeMillis() - 60_000)
        }

        val lines = ReplayTrial.testLines(dir, System.currentTimeMillis() - 10_000)

        assertEquals(
            listOf(
                "FAILURE\tdev.demo.lib.CounterTest\tdoubles",
                "SUCCESS\tdev.demo.lib.CounterTest\tadds()",
                "SKIPPED\tdev.demo.lib.CounterTest\tlater",
            ),
            lines,
        )
    }

    @Test
    fun `a reports directory given by the project's own expressions is read there, another expression from the default`(@TempDir dir: File) {
        fun read(value: String) = ReplayTrial.reportsDirectory(value, File(dir, "target"), dir) { if (it == "reports") "out" else null }

        assertEquals(File(dir, "target/it-reports"), read("\${project.build.directory}/it-reports"))
        assertEquals(File(dir, "out/it"), read("\${reports}/it"))
        assertEquals(File(dir, "relative"), read("relative"))
        assertEquals(null, read("\${unknown.property}/it"))
    }

    @Test
    fun `only the reactor root's own extensions file is the replay's`() {
        val root = File("/work/tree/build")
        for (path in listOf(".mvn/extensions.xml", "build/.mvn/extensions.xml")) assertTrue(ReplayTrial.isExtensionsFile(root, path), path)
        for (path in listOf("extensions.xml", "lib/.mvn/extensions.xml", ".mvn/maven.config", "")) assertFalse(ReplayTrial.isExtensionsFile(root, path), path)
    }
}
