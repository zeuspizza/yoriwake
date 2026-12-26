package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** How a Maven module's settings are read and declared: one reader per entry, or where the entry is read instead. */
class ModuleSettingsTest {

    @Test
    fun `every entry with a Maven element or -D key has a reader or says where it is read`() {
        val maven = SettingsCatalog.ENTRIES.filter { it.onMaven }
        assertEquals(emptyList(), maven.filter { it !in ModuleSettings.READERS && it !in ModuleSettings.NOT_READ }.map { it.name })
        assertEquals(emptyList(), ModuleSettings.READERS.keys.filter { it in ModuleSettings.NOT_READ }.map { it.name })
        assertEquals(emptyList(), (ModuleSettings.READERS.keys + ModuleSettings.NOT_READ.keys).filterNot { it in maven }.map { it.name })
    }

    @Test
    fun `every setting with a Maven element is declared to Maven`() {
        // Raw configuration, or Maven would convert a value before yoriwake reads it.
        val declared = SettingsParameters::class.java.declaredFields.filter { it.type.simpleName == "PlexusConfiguration" }.map { it.name }
        assertEquals(SettingsCatalog.ENTRIES.mapNotNull { it.mavenElement }.sorted(), declared.sorted())
    }
}
