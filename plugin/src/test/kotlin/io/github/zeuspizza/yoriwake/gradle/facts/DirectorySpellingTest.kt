package io.github.zeuspizza.yoriwake.gradle.facts

import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class DirectorySpellingTest {

    private val changed = listOf("libs/beta/src/A.java", "libs/Gamma/x.txt", "libs/gamma/y.txt", "sub/")
    private val spelling = DirectorySpelling(changed, LetterCase.IGNORED)

    @Test
    fun `a directory takes the spelling of the changed paths, as far as they reach`() {
        assertEquals(listOf("libs/beta", "libs/Beta", "Libs/Beta"), spelling.of("Libs/Beta"))
        assertEquals(listOf("libs/Other/Deep", "Libs/Other/Deep"), spelling.of("Libs/Other/Deep"))
        assertEquals(listOf("sub", "SUB"), spelling.of("SUB"))
        for (untouched in listOf("App", "", "../Libs", "libs/beta")) assertEquals(listOf(untouched), spelling.of(untouched))
    }

    @Test
    fun `a directory the changed paths spell in two ways has both names`() {
        val named = spelling.of(mapOf("Libs/GAMMA" to ":gamma", "" to ":"))
        assertEquals(setOf("libs/Gamma", "libs/gamma", "libs/GAMMA", "Libs/GAMMA", ""), named.keys)
        assertEquals("libs/Gamma", named.keys.first())
        assertEquals("libs/gamma", spelling.of("libs/gamma").first(), "the build's own, where a changed path has it")
        // One of the spellings lies above the directory alone.
        val above = DirectorySpelling(listOf("libs/config/x.json", "Libs/app/T.java"), LetterCase.IGNORED)
        assertEquals(setOf("Libs/app", "libs/app"), above.of("libs/app").toSet())
    }

    @Test
    fun `where case tells two directories apart every name stays`() {
        assertEquals(listOf("Libs/Beta"), DirectorySpelling(changed, LetterCase.TOLD_APART).of("Libs/Beta"))
    }
}
