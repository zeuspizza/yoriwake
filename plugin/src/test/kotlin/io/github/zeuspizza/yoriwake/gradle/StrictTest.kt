package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.wiring.ProjectSettings
import org.gradle.api.provider.Property
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `strict` turns on every setting that closes a known gap with a value of its own, unless the build
 * sets that setting itself: each such setting, on each host, as every reader reads it.
 */
class StrictTest {

    private val root = listOf(File(".."), File(".")).first { File(it, "maven/src/main").isDirectory }

    /** [entry]'s value as a project reads it, with [flags] passed and [configure] run on its extension. */
    private fun read(
        entry: SettingsCatalog.Entry<*>,
        vararg flags: Pair<String, String>,
        configure: YoriwakeExtension.() -> Unit = {},
    ): Any? {
        val project = ProjectBuilder.builder().build()
        val settings = Settings(flags.toMap()::get)
        val extension = project.extensions.create("yoriwake", YoriwakeExtension::class.java)
        followStrict(project, extension, settings)
        extension.configure()
        return ProjectSettings.of(project, extension, settings)[entry]
    }

    @Suppress("UNCHECKED_CAST")
    private fun YoriwakeExtension.property(entry: SettingsCatalog.Entry<*>): Property<Any> =
        YoriwakeExtension::class.java.getMethod("get" + entry.extension!!.replaceFirstChar(Char::uppercase)).invoke(this) as Property<Any>

    @Test
    fun `strict covers every setting that closes a gap with a value, and only those`() {
        assertTrue(SettingsCatalog.pathIgnoreNodeStrict in SettingsCatalog.COVERED_BY_STRICT)
        assertTrue(SettingsCatalog.pathIgnoreDefaults in SettingsCatalog.COVERED_BY_STRICT)
        assertTrue(SettingsCatalog.strict !in SettingsCatalog.COVERED_BY_STRICT)
        // A closing setting with no value of its own needs the user's input; a new one is a decision this list records.
        assertEquals(
            listOf(SettingsCatalog.trustedMaps.name),
            SettingsCatalog.ENTRIES.filter { it.closes != null && it !in SettingsCatalog.COVERED_BY_STRICT }.map { it.name },
        )
        assertTrue(!SettingsCatalog.strict.narrowing && !SettingsCatalog.strict.bypass && SettingsCatalog.strict.closes == null)
    }

    @Test
    fun `strict set from a provider with no value is off, and every setting it covers readable`() {
        for (entry in SettingsCatalog.COVERED_BY_STRICT) {
            val value = read(entry) { strict.set(org.gradle.testfixtures.ProjectBuilder.builder().build().provider { null }) }
            assertEquals(SettingsCatalog.unset(entry, false), value, entry.name)
        }
    }

    @Test
    fun `every setting strict covers has an extension property, and a Maven form or why not`() {
        val missing = SettingsCatalog.COVERED_BY_STRICT.flatMap { entry ->
            listOfNotNull(
                "${entry.name}: no extension property".takeIf { entry.extension == null },
                "${entry.name}: no Maven form and no reason".takeIf { !entry.onMaven && entry.notOnMaven == null },
            )
        }
        assertEquals(emptyList(), missing)
    }

    @Test
    fun `on Gradle each covered setting follows strict unless set, and its own value wins`() {
        SettingsCatalog.COVERED_BY_STRICT.forEach { entry ->
            val closing = entry.closes!!.value
            val name = entry.name
            assertEquals(entry.default, read(entry), "$name unset, strict off")
            assertEquals(closing, read(entry) { strict.set(true) }, "$name under the extension's strict")
            assertEquals(closing, read(entry, SettingNames.STRICT to ""), "$name under -Pyoriwake.strict")
            assertEquals(entry.default, read(entry) { strict.set(true); property(entry).set(entry.default!!) }, "$name set to its default")
            assertEquals(entry.default, read(entry, SettingNames.STRICT to "false") { strict.set(true) }, "$name with -Pyoriwake.strict=false")
            entry.property?.let { flag ->
                assertEquals(entry.default, read(entry, SettingNames.STRICT to "", flag to entry.default.toString()), "$name's -P over strict")
            }
        }
    }

    @Test
    fun `strict leaves a narrowing setting as it is, on or off`() {
        listOf(SettingsCatalog.testWrittenPathsUnread, SettingsCatalog.looseSourcesUnread).forEach { entry ->
            assertEquals(false, read(entry) { strict.set(true) }, entry.name)
            assertEquals(true, read(entry) { strict.set(true); testWrittenPathsUnread.set(true); looseSourcesUnread.set(true) }, entry.name)
        }
    }

    @Test
    fun `on Maven each covered setting with a form follows strict where it is read`() {
        val maven = File(root, "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven").let { dir ->
            File(dir, "ModuleSettings.kt").readText() + File(dir, "Settings.kt").readText()
        }
        val skipping = SettingsCatalog.COVERED_BY_STRICT.filter { it.onMaven }.filterNot { entry ->
            "SettingsCatalog.unset(SettingsCatalog.${entry.name}, " in maven
        }
        assertEquals(emptyList(), skipping.map { it.name })
    }
}
