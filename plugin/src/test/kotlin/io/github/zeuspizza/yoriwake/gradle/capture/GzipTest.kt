package io.github.zeuspizza.yoriwake.gradle.capture

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.GZIPOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A file left open is one Windows does not delete, and no other system tells. */
class GzipTest {

    private class Noted(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var closed = false
        override fun close() {
            closed = true
        }
    }

    private val packed = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write("content".toByteArray()) } }.toByteArray()

    @Test
    fun `what is read is closed, and so is what turns out to be no gzip`() {
        val whole = Noted(packed)
        assertEquals("content", readGzip(whole) { it.readBytes().decodeToString() })
        assertTrue(whole.closed)
        for (damaged in listOf("nothing".toByteArray(), ByteArray(0), packed.copyOf(5), packed.copyOf(packed.size - 9))) {
            val noted = Noted(damaged)
            assertThrows<IOException> { readGzip(noted) { it.readBytes() } }
            assertTrue(noted.closed, "${damaged.size} bytes stay open")
        }
    }

    @Test
    fun `every gzip file is read that way`() {
        val root = generateSequence(File("").absoluteFile, File::getParentFile).first { File(it, "settings.gradle.kts").isFile && File(it, "core").isDirectory }
        val opening = listOf("agent", "core", "plugin", "maven", "mcp").flatMap { File(root, "$it/src/main").walkTopDown().filter(File::isFile).toList() }
            .filter { it.extension in setOf("kt", "java") && "GZIPInputStream(" in it.readText() }.map { it.name }
        assertEquals(listOf("Gzip.kt"), opening)
    }
}
