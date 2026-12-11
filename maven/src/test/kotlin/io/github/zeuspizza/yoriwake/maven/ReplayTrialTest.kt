package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals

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
}
