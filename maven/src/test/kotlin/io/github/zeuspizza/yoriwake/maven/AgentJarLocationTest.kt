package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.lang.module.ModuleFinder
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.concurrent.thread
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Where the Maven extension extracts its agent, which a modular test suite loads as a module, and how it gets there. */
class AgentJarLocationTest {

    @Test
    fun `the agent derives an automatic module even when its digest starts with a digit`(@TempDir home: File) {
        val jar = AgentJarLocation.of(home, "0793f9927bbe357d")
        jar.parentFile.mkdirs()
        JarOutputStream(jar.outputStream(), Manifest().apply { mainAttributes.putValue("Manifest-Version", "1.0") }).close()

        assertEquals(listOf("yoriwake.agent"), ModuleFinder.of(jar.toPath()).findAll().map { it.descriptor().name() })
    }

    @Test
    fun `two plugin versions never share an agent jar`(@TempDir home: File) {
        assertNotEquals(AgentJarLocation.of(home, "0793f9927bbe357d"), AgentJarLocation.of(home, "a793f9927bbe357d"))
    }

    @Test
    fun `the agent of this or an earlier version is no Surefire classpath entry of the user's`(@TempDir home: File) {
        assertTrue(AgentJarLocation.isOwnAgent(home, AgentJarLocation.of(home, "0793f9927bbe357d").path))
        assertTrue(AgentJarLocation.isOwnAgent(home, File(home, "agent/yoriwake-agent-0793f9927bbe357d.jar").path))
        assertFalse(AgentJarLocation.isOwnAgent(home, File(home.parentFile, "lib/extra.jar").path))
        assertFalse(AgentJarLocation.isOwnAgent(home, File(home, "agents/extra.jar").path))
    }

    @Test
    fun `every module of a parallel build finds the agent and the ignore file in place`(@TempDir dir: File) {
        val bytes = ByteArray(1_000_000) { it.toByte() }
        repeat(10) { round ->
            val home = File(dir, "$round/.yoriwake")
            val start = CyclicBarrier(8)
            val pool = Executors.newFixedThreadPool(8)
            try {
                pool.invokeAll(List(8) {
                    Callable {
                        start.await()
                        Recording.ensureHome(home)
                        assertEquals("*\n", File(home, ".gitignore").readText())
                        assertContentEquals(bytes, AgentJarLocation.extractTo(home, bytes).readBytes())
                    }
                }).forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
            // No partly written file of any thread is left.
            assertEquals(listOf(".gitignore", "yoriwake-agent.jar"), home.walk().filter(File::isFile).map(File::getName).sorted().toList())
        }
    }

    /** Runs [step] while a directory stands where [target] goes, until a moment later, as a file held open on Windows would. */
    private fun <T> whileHeld(target: File, step: () -> T): T {
        val held = File(target, "held").apply { mkdirs() }
        val freed = thread {
            Thread.sleep(100)
            // On Windows a try that looks at the directory may refuse the delete.
            while (held.exists() && !held.delete()) Thread.sleep(1)
            while (target.isDirectory && !target.delete()) Thread.sleep(1)
        }
        return try {
            step()
        } finally {
            freed.join()
        }
    }

    @Test
    fun `a module that cannot put the agent in place yet tries again`(@TempDir home: File) {
        val bytes = byteArrayOf(1, 2, 3)
        val target = AgentJarLocation.extractTo(home, bytes)
        target.delete()

        assertEquals(target, whileHeld(target) { AgentJarLocation.extractTo(home, bytes) })

        assertContentEquals(bytes, target.readBytes())
    }

    @Test
    fun `a module that cannot write the ignore file yet tries again`(@TempDir home: File) {
        // Once before, so the classes are loaded and the first try is made while the file is held.
        Recording.ensureHome(File(home, "other"))
        val ignore = File(home, ".gitignore")

        whileHeld(ignore) { Recording.ensureHome(home) }

        assertEquals("*\n", ignore.readText())
    }

    @Test
    fun `a state directory that cannot be created fails at once with its path`(@TempDir dir: File) {
        val home = File(dir, "file/.yoriwake")
        home.parentFile.writeText("no directory")

        val started = System.nanoTime()
        val failure = assertFailsWith<IOException> { Recording.ensureHome(home) }

        assertTrue(System.nanoTime() - started < 1_500_000_000, "it was tried again")
        assertContains(failure.message.orEmpty(), home.path)
    }

    @Test
    fun `an agent no module can put in place fails with its path`(@TempDir home: File) {
        val target = AgentJarLocation.extractTo(home, byteArrayOf(1))
        target.delete()
        File(target, "held").mkdirs()

        val failure = assertFailsWith<IOException> { AgentJarLocation.extractTo(home, byteArrayOf(1)) }

        assertContains(failure.message.orEmpty(), target.path)
    }
}
