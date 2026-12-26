package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals

@DisabledOnOs(OS.WINDOWS, disabledReason = "a link needs a right there")
class LinkedPathsTest {

    private fun link(root: File, path: String, target: String) =
        File(root, path).apply { parentFile.mkdirs(); delete() }.let { Files.createSymbolicLink(it.toPath(), Path.of(target)) }

    /** `git ls-files --stage` for [links], a file and a submodule beside them. */
    private fun staged(vararg links: String) = (links.map { "120000 abc 0\t$it" } + "100644 abc 0\ta.txt" + "160000 abc 0\tsub").joinToString("\u0000", postfix = "\u0000")

    private fun of(root: File, vararg links: String, changed: List<String>, letterCase: LetterCase = LetterCase.TOLD_APART) =
        LinkedPaths.of(root, changed, letterCase) { staged(*links) }

    @Test
    fun `a file below a linked directory, or linked itself, has the link's name too`(@TempDir root: File) {
        link(root, "app/src/test/data", "../../../beta/src/fixtures")
        link(root, "app/one.txt", root.resolve("beta/src/fixtures/a.txt").path)

        assertEquals(
            mapOf("app/src/test/data/a.txt" to "beta/src/fixtures/a.txt", "app/one.txt" to "beta/src/fixtures/a.txt", "app/src/test/data/new/b.txt" to "beta/src/fixtures/new/b.txt"),
            of(root, "app/src/test/data", "app/one.txt", changed = listOf("beta/src/fixtures/a.txt", "beta/src/fixtures/new/b.txt", "beta/src/fixtures2/c.txt")),
        )
        assertEquals(emptyMap(), LinkedPaths.of(root, listOf("beta/src/fixtures/a.txt"), LetterCase.TOLD_APART) { null }, "git cannot say")
    }

    @Test
    fun `a chain of links is followed, and a loop ends`(@TempDir root: File) {
        File(root, "beta/data/deep").mkdirs()
        link(root, "gamma/one", "../beta/data")
        link(root, "app/two", "../gamma/one/deep")
        link(root, "beta/data/up", "..")
        link(root, "x", "y")
        link(root, "y", "x")

        val names = of(root, "gamma/one", "app/two", "beta/data/up", "x", "y", changed = listOf("beta/data/deep/f"))

        assertEquals(setOf("gamma/one/deep/f", "app/two/f", "beta/data/up/data/deep/f"), names.keys)
        // Only by the first link's name does the second lead there.
        link(root, "app/data", "../beta/data")
        link(root, "beta/data/more", "../../delta")
        assertEquals(setOf("beta/data/more/f", "app/data/more/f"), of(root, "app/data", "beta/data/more", changed = listOf("delta/f")).keys)
    }

    @Test
    fun `a change on a link's way is one of the link`(@TempDir root: File) {
        File(root, "beta/v1/deep").mkdirs()
        link(root, "beta/current", "v1")
        link(root, "app/data", "../beta/current/deep")
        link(root, "app/again", "data")
        link(root, "app/other", "../beta/v1x")

        assertEquals(setOf("app/data", "app/again"), of(root, "beta/current", "app/data", "app/again", "app/other", changed = listOf("beta/current")).keys)
        assertEquals(setOf("app/other"), of(root, "app/other", changed = listOf("beta/v1x/")).keys, "a submodule or a clone")
    }

    @Test
    fun `a link to the root or out of it adds nothing, nor does one that is no link here`(@TempDir top: File) {
        val root = File(top, "repo").apply { mkdirs() }
        link(root, "app/all", "..")
        link(root, "app/above", "../..")
        link(root, "app/out", "../../elsewhere")
        File(root, "app/text").writeText("../beta")

        assertEquals(emptyMap(), of(root, "app/all", "app/above", "app/out", "app/text", "app/gone", changed = listOf("beta/f", "app/f")))
    }

    @Test
    fun `a link that spells its target in another letter case counts where the file system takes the two for one`(@TempDir root: File) {
        link(root, "app/data", "../Beta/data")

        assertEquals(setOf("app/data/f"), of(root, "app/data", changed = listOf("beta/data/f"), letterCase = LetterCase.IGNORED).keys)
        assertEquals(emptySet(), of(root, "app/data", changed = listOf("beta/data/f")).keys)
    }

    @Test
    fun `git is asked once for a state of the index`(@TempDir root: File) {
        link(root, "app/data", "../beta/data")
        link(root, "app/more", "../beta/data")
        val index = File(root, ".git/index").apply { parentFile.mkdirs(); writeText("1") }
        var asked = 0
        fun names(vararg links: String) = LinkedPaths.of(root, listOf("beta/data/f"), LetterCase.TOLD_APART) { asked++; staged(*links) }.keys

        assertEquals(setOf("app/data/f"), names("app/data"))
        assertEquals(setOf("app/data/f"), names("app/more"))
        assertEquals(1, asked)
        // As git does: a new file in the old one's place.
        File(root, ".git/index.lock").apply { writeText("22") }.renameTo(index)
        assertEquals(setOf("app/more/f"), names("app/more"))
        assertEquals(2, asked)
    }
}
