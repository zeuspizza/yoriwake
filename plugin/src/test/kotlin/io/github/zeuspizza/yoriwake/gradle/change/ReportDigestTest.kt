package io.github.zeuspizza.yoriwake.gradle.change

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class ReportDigestTest {

    private fun line(vararg changed: String): String {
        val lines = mutableListOf<String>()
        val widening = InlineWidening.widened(
            emptyList(), emptySet(),
            digest = DigestWidening(added = changed.toSet(), digested = 300, recorded = 300),
        )
        reportDigest(widening) { lines += it }
        return lines.single()
    }

    private fun remedies(line: String) = Regex("Anvil can merge contributions").findAll(line).count()

    @Test
    fun `an Anvil-merged component that changed names Anvil's file order as the cause, once`() {
        val line = line("anvil.component.a.B_SubComponent_1234abcd")
        assertEquals(1, remedies(line))
        assert(line.endsWith("that runs the selecting builds")) { line }
    }

    @Test
    fun `the cause follows the note that the bytes were not freshly compiled`() {
        val lines = mutableListOf<String>()
        val widening = InlineWidening.widened(
            emptyList(), emptySet(),
            digest = DigestWidening(added = setOf("anvil.component.a.B_1"), digested = 1, recorded = 1, bytesAreFresh = false),
        )
        reportDigest(widening) { lines += it }
        assert(lines.single().contains("which no compile task in this invocation produced. Anvil can merge")) { lines.single() }
    }

    @Test
    fun `an Anvil-merged component beyond the classes shown still names the cause`() {
        val ordinary = (1..199).map { "a.C%03d".format(it) }
        val line = line(*(ordinary + "anvil.component.z.Last_SubComponent_1").toTypedArray())
        assert(!line.contains("anvil.component.z.Last")) { line }
        assertEquals(1, remedies(line))
    }

    @Test
    fun `Dagger components beside an Anvil-merged one name the cause once`() {
        assertEquals(1, remedies(line("app.DaggerAppComponent\$XImpl", "anvil.component.app.AppComponent_1")))
    }

    @Test
    fun `Dagger components alone, ordinary classes, nothing, or a lookalike package read as before`() {
        for (changed in listOf(
            arrayOf("app.DaggerAppComponent", "app.DaggerAppComponent\$XImpl"),
            arrayOf("a.B"),
            emptyArray(),
            arrayOf("anvil.componentx.Y"),
        )) {
            val line = line(*changed)
            assertEquals(0, remedies(line), line)
        }
        assertEquals(
            "compared 300 compiled classes against 300 the map recorded: 1 changed with no source change " +
                "behind them (a.B). A test that recorded one runs, and one no test recorded runs everything",
            line("a.B"),
        )
    }
}
