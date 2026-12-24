package io.github.zeuspizza.yoriwake.gradle.change

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class ChangeSetFileNameTest {

    private fun java(vararg arguments: String) = ProcessBuilder(
        File(System.getProperty("java.home"), "bin/java").path, "-cp", System.getProperty("java.class.path"), *arguments,
    ).redirectErrorStream(true)

    @Test
    fun `two processes never share a file`(@TempDir dir: File) {
        val one = ChangeSetFile.idOf(1)
        val other = ChangeSetFile.idOf(2)
        assertNotEquals(ChangeSetFile.of(dir, one), ChangeSetFile.of(dir, other))
        assertNotEquals(ChangeSetFile.runFile(dir, one), ChangeSetFile.runFile(dir, other))
        assertNotEquals(ChangeSetFile.compared(dir, one), ChangeSetFile.compared(dir, other))
        // Containers number their processes alike.
        assertNotEquals(ChangeSetFile.idOf(1, "one"), ChangeSetFile.idOf(1, "other"))
        assertEquals(ChangeSetFile.idOf(ProcessHandle.current().pid()), ChangeSetFile.process)
    }

    @Test
    fun `only files of ended builds are swept`(@TempDir dir: File) {
        val ended = java("-version").redirectOutput(ProcessBuilder.Redirect.DISCARD).start().also { it.waitFor() }
        val running = java(Waiting::class.java.name).start()
        try {
            fun all(process: String) =
                listOf(ChangeSetFile.of(dir, process), ChangeSetFile.runFile(dir, process), ChangeSetFile.compared(dir, process))
            val old = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(3)
            val kept = all(ChangeSetFile.process) + all(ChangeSetFile.idOf(running.pid())) +
                all(ChangeSetFile.idOf(ended.pid(), "elsewhere")) +
                // Named by nothing this sweeps.
                listOf("coverage.tsv", "run-kind", "change-setting").map { File(dir, it) }
            val stale = all(ChangeSetFile.idOf(ended.pid(), "gone"))
            val swept = all(ChangeSetFile.idOf(ended.pid())) + stale +
                File(dir, ChangeSetFile.of(dir, ChangeSetFile.idOf(ended.pid())).name + ".tmp") +
                // No process has such an id.
                ChangeSetFile.of(dir, ChangeSetFile.idOf(Long.MAX_VALUE) + "0") +
                listOf("change-set", "run.properties", "classpath-files.compared").map { File(dir, it) }
            (kept + swept).forEach { it.writeText("x") }
            // A build that runs for days still reads its own.
            (stale + all(ChangeSetFile.idOf(running.pid()))).forEach { it.setLastModified(old) }

            ChangeSetFile.sweep(dir)

            assertEquals(kept.map(File::getName).sorted(), dir.list().orEmpty().sorted())
        } finally {
            running.destroy()
        }
    }

    /** A process that runs until its standard input closes. */
    object Waiting {
        @JvmStatic
        fun main(arguments: Array<String>) {
            System.`in`.read()
        }
    }
}
