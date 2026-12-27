package io.github.zeuspizza.yoriwake.gradle.change

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
        assertNotEquals(ChangeSetFile.complementRecord(dir, one), ChangeSetFile.complementRecord(dir, other))
        assertNotEquals(ChangeSetFile.isolatedPick(dir, one), ChangeSetFile.isolatedPick(dir, other))
        assertNotEquals(ChangeSetFile.running(dir, one), ChangeSetFile.running(dir, other))
        assertNotEquals(ChangeSetFile.overlapped(dir, one), ChangeSetFile.overlapped(dir, other))
        assertNotEquals(ChangeSetFile.failures(dir, one), ChangeSetFile.failures(dir, other))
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
                listOf(
                    ChangeSetFile.of(dir, process), ChangeSetFile.runFile(dir, process), ChangeSetFile.compared(dir, process),
                    ChangeSetFile.complementRecord(dir, process), ChangeSetFile.isolatedPick(dir, process), ChangeSetFile.running(dir, process), ChangeSetFile.overlapped(dir, process),
                )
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
                listOf("change-set", "run.properties", "classpath-files.compared", "complement.record", "isolated-pick.pending").map { File(dir, it) }
            (kept + swept).forEach { it.writeText("x") }
            val lists = listOf(ChangeSetFile.process, ChangeSetFile.idOf(ended.pid())).map { ChangeSetFile.failures(dir, it) }
            lists.forEach { File(it, "1-2.failures").apply { parentFile.mkdirs() }.writeText("x") }
            // A build that runs for days still reads its own.
            (stale + all(ChangeSetFile.idOf(running.pid()))).forEach { it.setLastModified(old) }

            ChangeSetFile.sweep(dir)

            assertEquals((kept + lists.first()).map(File::getName).sorted(), dir.list().orEmpty().sorted())
        } finally {
            running.destroy()
        }
    }

    @Test
    fun `a Mac is told from another by its name on the network`() {
        val preferences = "<key>HostNames</key>\n<dict>\n\t<key>LocalHostName</key>\n\t<string>one-2</string>\n</dict>"
        assertEquals("one-2", ChangeSetFile.macName(preferences))
        assertEquals(null, ChangeSetFile.macName("<key>ComputerName</key><string>one</string>"))
    }

    @Test
    @EnabledOnOs(OS.MAC)
    fun `a Mac names its files by more than its system`() {
        assertFalse(ChangeSetFile.process.startsWith("Mac_OS_X-"), ChangeSetFile.process)
    }

    /** A process that runs until its standard input closes. */
    object Waiting {
        @JvmStatic
        fun main(arguments: Array<String>) {
            System.`in`.read()
        }
    }
}
