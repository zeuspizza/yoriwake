package io.github.zeuspizza.yoriwake.gradle.change

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals

/** Where a file lies once the links on the way to it are followed, on every system alike. */
class RealPlaceTest {

    @TempDir
    lateinit var dir: File

    private val real get() = dir.toPath().toRealPath().toFile().canonicalFile

    private fun link(name: String, target: String) =
        assumeTrue(runCatching { Files.createSymbolicLink(File(dir, name).toPath(), Path.of(target)) }.isSuccess, "links can be made here")

    private fun place(path: String) = RealPlace.of(File(dir, path)).relativeTo(real).invariantSeparatorsPath

    @Test
    fun `a file behind a linked directory lies where the link leads, there or not`() {
        File(dir, "real/a").mkdirs()
        File(dir, "real/a/there.txt").writeText("x")
        link("way", "real")

        assertEquals("real/a/there.txt", place("way/a/there.txt"))
        assertEquals("real/a/absent.txt", place("way/a/absent.txt"))
        assertEquals("real/b/absent.txt", place("way/b/absent.txt"))
        assertEquals("absent/c.txt", place("absent/c.txt"))
    }

    @Test
    fun `a link that leads nowhere yet is followed, and one that leads to itself is left`() {
        link("later", "real/later")
        link("chain", "later")
        link("loop", "loop")

        assertEquals("real/later", place("chain"))
        assertEquals("real/later/a.txt", place("chain/a.txt"))
        assertEquals("loop", RealPlace.of(File(dir, "loop")).name)
    }
}
