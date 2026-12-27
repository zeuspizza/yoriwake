package io.github.zeuspizza.yoriwake.gradle.change

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Which texts of a build's classes name something two worktrees of one clone do not hold alike. */
class NamedPlacesTest {

    private fun differs(text: String, depth: Int = 0, neighbours: Boolean = false) = NamedPlaces.differs(text, depth, neighbours)

    @Test
    fun `the git directory is one as a segment of a path alone`() {
        listOf(".git", ".git/HEAD", "/.git", "a\\.git\\config", "\u0001/.git").forEach { assertEquals(true, differs(it), it) }
        listOf(".github/workflows", ".gitignore", "https://github.com/a/b.git", "digit").forEach { assertEquals(false, differs(it), it) }
        assertEquals(true, differs(".git", neighbours = true))
    }

    @Test
    fun `a path up is one once it leaves the worktree`() {
        assertEquals(true, differs("../shared.txt"))
        assertEquals(true, differs("./../shared.txt"))
        assertEquals(true, differs(".."))
        // From a module's own directory the first step up is still in the worktree.
        assertEquals(false, differs("../other/data", depth = 1))
        assertEquals(true, differs("../../shared.txt", depth = 1))
        assertEquals(false, differs("a/../b"))
    }

    @Test
    fun `two worktrees in one directory find the same file beside them`() {
        assertEquals(false, differs("../shared.txt", neighbours = true))
        assertEquals(false, differs("../../shared.txt", neighbours = true))
    }

    @Test
    fun `texts are read from class files in directories and jars`(@TempDir dir: File) {
        val name = NamedPlacesFixture::class.java.name.replace('.', '/') + ".class"
        val bytes = NamedPlacesFixture::class.java.classLoader.getResourceAsStream(name)!!.use { it.readBytes() }
        assertContains(assertNotNull(NamedPlaces.constantsOf(bytes)), "../beside-the-root.txt")
        val classes = File(dir, "classes").apply { File(this, "a").mkdirs() }
        File(classes, "a/Fixture.class").writeBytes(bytes)
        val jar = File(dir, "own.jar")
        java.util.zip.ZipOutputStream(jar.outputStream()).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("a/Fixture.class")); zip.write(bytes); zip.closeEntry()
        }

        assertEquals("../beside-the-root.txt", NamedPlaces.find(listOf(classes), emptyList(), 0, false)?.text)
        assertEquals("../beside-the-root.txt", NamedPlaces.find(emptyList(), listOf(jar), 0, false)?.text)
        assertNull(NamedPlaces.find(listOf(classes), listOf(jar), 0, neighbours = true))
    }

    @Test
    fun `a class that cannot be read is no answer`(@TempDir dir: File) {
        File(dir, "Broken.class").writeText("no class")
        assertThrows<NamedPlaces.Unread> { NamedPlaces.find(listOf(dir), emptyList(), 0, false) }
        assertThrows<NamedPlaces.Unread> { NamedPlaces.find(listOf(File(dir, "absent")), emptyList(), 0, false) }
    }
}

private class NamedPlacesFixture {
    @Suppress("unused")
    fun file() = File("../beside-the-root.txt")

    // Two places of the pool each.
    @Suppress("unused")
    fun wide() = 123_456_789_012L + 1.25e300.toLong()
}
