package io.github.zeuspizza.yoriwake.gradle.change

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BuildsAtOnceTest {

    @TempDir
    lateinit var dir: File

    /** Runs [block] while another process, given its name, has begun the task in [dir]. */
    private fun besideAnother(block: (String) -> Unit) {
        val process = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path, "-cp", System.getProperty("java.class.path"), Beginning::class.java.name, dir.path,
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            assertEquals("begun", process.inputStream.bufferedReader().readLine())
            block(ChangeSetFile.idOf(process.pid()))
        } finally {
            process.outputStream.close()
            process.waitFor()
        }
    }

    @Test
    fun `whichever began first, both know of the other`() {
        BuildsAtOnce.begin(dir)
        besideAnother { other ->
            assertEquals(other, BuildsAtOnce.other(dir))
            BuildsAtOnce.end(dir)
            ChangeSetFile.overlapped(dir, other).delete()

            BuildsAtOnce.begin(dir)

            assertEquals(other, BuildsAtOnce.other(dir))
            assertEquals(ChangeSetFile.process, ChangeSetFile.overlapped(dir, other).readText())
        }
    }

    @Test
    fun `a build that ended is no other, and nothing of a run outlives it`() {
        var ended = ""
        besideAnother { ended = it }
        // As one that was killed leaves it.
        ChangeSetFile.running(dir, ended).writeText(ended)
        BuildsAtOnce.begin(dir)
        assertNull(BuildsAtOnce.other(dir))
        assertTrue(BuildsAtOnce.began(dir))
        ChangeSetFile.overlapped(dir).writeText("another-1")
        // A daemon's process outlives a build that was killed: the next build has the same name.
        val left = File(ChangeSetFile.failures(dir), "1-2.failures.lost").apply { parentFile.mkdirs(); writeText("") }
        // The daemon's next run of the task.
        BuildsAtOnce.begin(dir)
        assertNull(BuildsAtOnce.other(dir))
        assertFalse(left.exists())

        left.apply { parentFile.mkdirs() }.writeText("")
        BuildsAtOnce.end(dir)
        // What only a sweep takes.
        ChangeSetFile.running(dir, ended).delete()
        ChangeSetFile.failures(dir, ended).deleteRecursively()

        assertFalse(BuildsAtOnce.began(dir))
        assertEquals(emptyList(), dir.list().orEmpty().toList())
    }

    @Test
    fun `a build on another machine counts as running, and a number a later process was given does not`() {
        val elsewhere = ChangeSetFile.running(dir, ChangeSetFile.idOf(1, "elsewhere")).apply { writeText("") }
        BuildsAtOnce.begin(dir)
        assertNotNull(BuildsAtOnce.other(dir))
        elsewhere.delete()

        besideAnother { other ->
            ChangeSetFile.running(dir, other).setLastModified(System.currentTimeMillis() - Duration.ofHours(3).toMillis())
            BuildsAtOnce.begin(dir)
            assertNull(BuildsAtOnce.other(dir))
        }
    }

    @Test
    fun `a build that cannot tell the other still knows of it`() {
        besideAnother { other ->
            // Nothing can be written over a directory, as over another user's file.
            ChangeSetFile.overlapped(dir, other).mkdirs()
            BuildsAtOnce.begin(dir)
            assertEquals(other, BuildsAtOnce.other(dir))
        }
    }

    @Test
    fun `a run passed once each of its test JVMs said so, and none failed`() {
        BuildsAtOnce.begin(dir)
        assertFalse(BuildsAtOnce.passed(dir))
        assertTrue(BuildsAtOnce.noneEnded(dir))
        BuildsAtOnce.ended(dir, passed = true)
        assertTrue(BuildsAtOnce.passed(dir))
        assertFalse(BuildsAtOnce.noneEnded(dir) || BuildsAtOnce.failed(dir))
        BuildsAtOnce.goesOn(dir)
        assertFalse(BuildsAtOnce.passed(dir))
        BuildsAtOnce.ended(dir, passed = false)
        BuildsAtOnce.goesOn(dir)
        BuildsAtOnce.ended(dir, passed = true)
        assertFalse(BuildsAtOnce.passed(dir))
    }

    /** Begins the task in the directory it is given, says so, and runs until its standard input closes. */
    object Beginning {
        @JvmStatic
        fun main(arguments: Array<String>) {
            BuildsAtOnce.begin(File(arguments.single()))
            println("begun")
            System.`in`.read()
        }
    }
}
