package io.github.zeuspizza.yoriwake.gradle.wiring

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class AgentJarTest {

    @TempDir
    lateinit var dir: Path

    private val cache: File get() = File(dir.toFile(), AgentJar.DIRECTORY)

    @Test
    fun `the same bytes leave the agent untouched`() {
        val jar = AgentJar.extractTo(cache, byteArrayOf(1, 2, 3))
        jar.setLastModified(1_000_000_000_000)

        AgentJar.extractTo(cache, byteArrayOf(1, 2, 3))

        assertEquals(1_000_000_000_000, jar.lastModified())
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Windows may refuse to replace an open file")
    fun `another version's agent is replaced whole, so a test JVM that opened it keeps what it opened`() {
        val jar = AgentJar.extractTo(cache, byteArrayOf(1, 2, 3))
        Files.newInputStream(jar.toPath()).use { opened ->
            AgentJar.extractTo(cache, byteArrayOf(4, 5, 6))

            assertContentEquals(byteArrayOf(1, 2, 3), opened.readBytes())
        }
        assertContentEquals(byteArrayOf(4, 5, 6), jar.readBytes())
        assertEquals(listOf(AgentJar.RESOURCE), jar.parentFile.list()!!.toList())
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Windows has no POSIX permissions")
    fun `the agent is as readable as any file the build writes`() {
        val jar = AgentJar.extractTo(cache, byteArrayOf(1, 2, 3))
        val other = File(cache, "other").apply { writeText("x") }

        assertEquals(Files.getPosixFilePermissions(other.toPath()), Files.getPosixFilePermissions(jar.toPath()))
    }

    @Test
    fun `a file that cannot be replaced is taken when it holds the bytes by then, and named when it does not`() {
        val target = File(cache, "held.jar").apply { parentFile.mkdirs(); writeBytes(byteArrayOf(1)) }
        // Another build puts [content] there first, and holds it open.
        fun replace(content: ByteArray) = replaceWhole(target, byteArrayOf(4, 5, 6)) { _, to ->
            Files.write(to, content)
            throw IOException("in use")
        }

        replace(byteArrayOf(4, 5, 6))
        assertContains(assertFailsWith<IOException> { replace(byteArrayOf(7)) }.message.orEmpty(), target.path)

        assertEquals(listOf("held.jar"), cache.list()!!.toList())
    }
}
