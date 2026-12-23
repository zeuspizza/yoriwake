package io.github.zeuspizza.yoriwake.gradle.wiring

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

class McpJarTest {

    @TempDir
    lateinit var dir: Path

    private val cache: File get() = dir.toFile()

    @Test
    fun `the first extraction writes the jar under its own directory`() {
        val jar = McpJar.extractTo(cache, byteArrayOf(1, 2, 3))
        assertEquals(File(File(cache, "yoriwake-mcp"), "yoriwake-mcp.jar"), jar)
        assertContentEquals(byteArrayOf(1, 2, 3), jar.readBytes())
        assertEquals(listOf("yoriwake-mcp.jar"), jar.parentFile.list()!!.toList())
    }

    @Test
    fun `the same bytes leave the file untouched`() {
        val jar = McpJar.extractTo(cache, byteArrayOf(1, 2, 3))
        jar.setLastModified(1_000_000_000_000)
        McpJar.extractTo(cache, byteArrayOf(1, 2, 3))
        assertEquals(1_000_000_000_000, jar.lastModified())
    }

    @Test
    fun `other bytes replace the file whole`() {
        McpJar.extractTo(cache, byteArrayOf(1, 2, 3))
        val jar = McpJar.extractTo(cache, byteArrayOf(4, 5, 6))
        assertContentEquals(byteArrayOf(4, 5, 6), jar.readBytes())
        assertEquals(listOf("yoriwake-mcp.jar"), jar.parentFile.list()!!.toList())
    }

    @Test
    fun `a jar that cannot be put in place yet is tried again`() {
        val blocked = File(cache, "yoriwake-mcp/yoriwake-mcp.jar/held").apply { mkdirs() }
        val freed = thread {
            Thread.sleep(100)
            // On Windows a try that looks at the directory may refuse the delete.
            while (blocked.exists() && !blocked.delete()) Thread.sleep(1)
            while (blocked.parentFile.isDirectory && !blocked.parentFile.delete()) Thread.sleep(1)
        }

        val jar = McpJar.extractTo(cache, byteArrayOf(1, 2, 3))

        freed.join()
        assertContentEquals(byteArrayOf(1, 2, 3), jar.readBytes())
    }

    @Test
    fun `the command runs the jar on this JVM with the arguments after it`() {
        val jar = File("relative.jar")
        val command = McpJar.command(jar, listOf("version", "x"))
        assertEquals(File(System.getProperty("java.home"), "bin/java").path, command[0])
        assertEquals(listOf("-jar", jar.absolutePath, "version", "x"), command.drop(1))
    }

    @Test
    fun `the plugin bundles a jar that runs and names this build's version`() {
        assertTrue(McpJar.isBundled())
        val jar = assertNotNull(McpJar.extractTo(cache))
        val (listed, listing) = run(McpJar.command(jar, emptyList()))
        assertEquals(0, listed, listing)
        assertTrue("version" in listing, listing)
        val (code, version) = run(McpJar.command(jar, listOf("version")))
        assertEquals(0, code, version)
        assertEquals(System.getProperty("yoriwake.pluginVersion"), version.trim())
    }

    private fun run(command: List<String>): Pair<Int, String> {
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS)) { "$command did not end" }
        return process.exitValue() to output
    }
}
