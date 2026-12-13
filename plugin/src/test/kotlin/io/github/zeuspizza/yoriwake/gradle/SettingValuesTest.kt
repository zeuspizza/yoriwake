package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import kotlin.test.assertEquals

/** A project's or module's settings asked by catalog entry: read once, when first asked. */
class SettingValuesTest {

    @Test
    fun `an entry is read once however often it is asked, and one never asked is never read`() {
        val reads = mutableListOf<String>()
        val values = ReadOnFirstAsk(
            mapOf(
                SettingsCatalog.narrowDependencies to { reads += "narrowDependencies"; true },
                SettingsCatalog.pathIgnore to { reads += "pathIgnore"; listOf("docs/**") },
            ),
        )

        repeat(3) { assertEquals(true, values[SettingsCatalog.narrowDependencies]) }

        assertEquals(listOf("narrowDependencies"), reads)
    }

    @Test
    fun `a reader that fails is asked again, as a setting read twice fails twice`() {
        var reads = 0
        val values = ReadOnFirstAsk(mapOf(SettingsCatalog.narrowDependencies to { reads++; error("malformed") }))

        repeat(2) { assertThrows<IllegalStateException> { values[SettingsCatalog.narrowDependencies] } }

        assertEquals(2, reads)
    }

    @Test
    fun `an entry with no reader answers its declared default`() {
        val values = ReadOnFirstAsk(emptyMap())

        assertEquals(false, values[SettingsCatalog.narrowDependencies])
        assertEquals(true, values[SettingsCatalog.pathIgnoreDefaults])
        assertEquals(null, values[SettingsCatalog.base])
    }

    @Test
    fun `a snapshot is equal by value and survives Java serialization`() {
        val source = ReadOnFirstAsk(
            mapOf(
                SettingsCatalog.narrowLineOnlyChanges to { true },
                SettingsCatalog.stampedFiles to { listOf("build/stamp.txt") },
                SettingsCatalog.fullRunEveryDays to { 7 },
            ),
        )
        val entries = listOf(SettingsCatalog.narrowLineOnlyChanges, SettingsCatalog.stampedFiles, SettingsCatalog.fullRunEveryDays, SettingsCatalog.base)
        val snapshot = SettingSnapshot.of(source, entries)

        val bytes = ByteArrayOutputStream().also { ObjectOutputStream(it).use { out -> out.writeObject(snapshot) } }.toByteArray()
        val copy = ObjectInputStream(ByteArrayInputStream(bytes)).use { it.readObject() }

        assertEquals(SettingSnapshot.of(source, entries), snapshot)
        assertEquals(snapshot, copy)
        assertEquals(listOf("build/stamp.txt"), (copy as SettingSnapshot)[SettingsCatalog.stampedFiles])
        assertEquals(false, copy[SettingsCatalog.narrowDependencies])
    }

    @Test
    fun `a reader answering the wrong type fails when the entry is asked`() {
        val values = ReadOnFirstAsk(mapOf(SettingsCatalog.narrowDependencies to { "true" }, SettingsCatalog.pathIgnore to { null }))

        assertThrows<IllegalStateException> { values[SettingsCatalog.narrowDependencies] }
        assertThrows<IllegalStateException> { values[SettingsCatalog.pathIgnore] }
    }
}
