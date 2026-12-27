package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.Settings
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.YoriwakeExtension
import org.gradle.api.InvalidUserDataException
import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** How a Gradle project's settings are read: the `-P` flag over the extension, one reader per entry. */
class ProjectSettingsTest {

    private fun project(configure: YoriwakeExtension.() -> Unit = {}): Pair<Project, YoriwakeExtension> {
        val project = ProjectBuilder.builder().build()
        return project to project.extensions.create("yoriwake", YoriwakeExtension::class.java).apply(configure)
    }

    private fun settings(vararg flags: Pair<String, String>) = Settings(flags.toMap()::get)

    @Test
    fun `every entry with a -P key or an extension property has a reader or says where it is read`() {
        val gradle = SettingsCatalog.ENTRIES.filter { it.property != null || it.extension != null }
        assertEquals(emptyList(), gradle.filter { it !in ProjectSettings.READERS && it !in ProjectSettings.NOT_READ }.map { it.name })
        assertEquals(emptyList(), ProjectSettings.READERS.keys.filter { it in ProjectSettings.NOT_READ }.map { it.name })
        assertEquals(emptyList(), (ProjectSettings.READERS.keys + ProjectSettings.NOT_READ.keys).filterNot { it in gradle }.map { it.name })
    }

    @Test
    fun `each extension-only setting set to another value than its default reads back`() {
        val (project, extension) = project {
            fullRunBranches.set(listOf("main"))
            fullRunEveryBuilds.set(5)
            fullRunEveryDays.set(3)
            largeChangeThreshold.set(40)
            pathIgnore.set(listOf("docs/**"))
            pathIgnoreDefaults.set(false)
            pathIgnoreNodeStrict.set(true)
            stampedFiles.set(listOf("build/stamp.txt"))
            stampedConstants.set(listOf("com.example.Build#TIME"))
            dependsOn.set(listOf("test=data/**"))
            environmentInclude.set(listOf("CI"))
            systemPropertyIgnore.set(listOf("user.name"))
            alwaysRun.set(listOf("com.example.SmokeTest"))
        }
        val values = ProjectSettings.of(project, extension, settings())

        assertEquals(listOf("main"), values[SettingsCatalog.fullRunBranches])
        assertEquals(5, values[SettingsCatalog.fullRunEveryBuilds])
        assertEquals(3, values[SettingsCatalog.fullRunEveryDays])
        assertEquals(40, values[SettingsCatalog.largeChangeThreshold])
        assertEquals(listOf("docs/**"), values[SettingsCatalog.pathIgnore])
        assertEquals(false, values[SettingsCatalog.pathIgnoreDefaults])
        assertEquals(true, values[SettingsCatalog.pathIgnoreNodeStrict])
        assertEquals(listOf("build/stamp.txt"), values[SettingsCatalog.stampedFiles])
        assertEquals(listOf("com.example.Build#TIME"), values[SettingsCatalog.stampedConstants])
        assertEquals(listOf("test=data/**"), values[SettingsCatalog.dependsOn])
        assertEquals(listOf("CI"), values[SettingsCatalog.environmentInclude])
        assertEquals(listOf("user.name"), values[SettingsCatalog.systemPropertyIgnore])
        assertEquals(listOf("com.example.SmokeTest"), values[SettingsCatalog.alwaysRun])
    }

    @Test
    fun `the -P flag wins over the extension, and the extension stands without it`() {
        val entries = listOf(
            SettingsCatalog.narrowPlainRunners, SettingsCatalog.recordSequentially,
            SettingsCatalog.narrowDependencies, SettingsCatalog.narrowLineOnlyChanges,
            SettingsCatalog.testWrittenPathsUnread, SettingsCatalog.looseSourcesUnread,
        )
        val (project, extension) = project {
            narrowPlainRunners.set(true)
            recordSequentially.set(true)
            narrowDependencies.set(true)
            narrowLineOnlyChanges.set(true)
            testWrittenPathsUnread.set(true)
            looseSourcesUnread.set(true)
        }
        val overridden = ProjectSettings.of(project, extension, settings(*entries.map { it.property!! to "false" }.toTypedArray()))
        val absent = ProjectSettings.of(project, extension, settings())

        entries.forEach { entry ->
            assertEquals(false, overridden[entry], entry.name)
            assertEquals(true, absent[entry], entry.name)
        }
    }

    @Test
    fun `failFastOrder is on by the flag or the extension, unless the extension turns it off`() {
        fun read(flag: String?, extension: Boolean?): Boolean {
            val (project, configured) = project { extension?.let(failFastOrder::set) }
            val flags = flag?.let { arrayOf(Settings.FAIL_FAST_ORDER to it) }.orEmpty()
            return ProjectSettings.of(project, configured, settings(*flags))[SettingsCatalog.failFastOrder]
        }

        assertEquals(listOf(false, true, true), listOf(read(null, null), read("", null), read(null, true)))
        assertEquals(listOf(false, false), listOf(read("false", true), read("", false)))
    }

    @Test
    fun `either the flag or the extension turns the plugin off`() {
        val (project, extension) = project { enabled.set(false) }

        assertEquals(false, ProjectSettings.of(project, extension, settings(Settings.DISABLED to "false"))[SettingsCatalog.enabled])
        assertEquals(false, ProjectSettings.of(project, null, settings(Settings.DISABLED to ""))[SettingsCatalog.enabled])
        assertEquals(true, ProjectSettings.of(project, null, settings())[SettingsCatalog.enabled])
    }

    @Test
    fun `a malformed boolean flag fails when the flags are parsed, before any project reads it`() {
        val failure = assertThrows<InvalidUserDataException> { settings(Settings.NARROW_LINE_ONLY_CHANGES to "maybe") }

        assertTrue("-P${Settings.NARROW_LINE_ONLY_CHANGES}=maybe is not a boolean" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun `a setting the wiring refuses fails with its message, and reads without validation for the replay`() {
        val (project, extension) = project {
            largeChangeThreshold.set(0)
            fullRunBranches.set(listOf(" "))
        }
        val values = ProjectSettings.of(project, extension, settings())

        val threshold = assertThrows<InvalidUserDataException> { values[SettingsCatalog.largeChangeThreshold] }
        assertTrue("largeChangeThreshold is 0; it counts changed paths" in threshold.message.orEmpty(), threshold.message)

        val fullRun = assertThrows<InvalidUserDataException> { values[SettingsCatalog.fullRunBranches] }
        assertTrue("fullRunBranches" in fullRun.message.orEmpty(), fullRun.message)

        val unvalidated = ProjectSettings.of(project, extension, settings(), validate = false)
        assertEquals(0, unvalidated[SettingsCatalog.largeChangeThreshold])
        assertEquals(listOf(" "), unvalidated[SettingsCatalog.fullRunBranches])
    }

    @Test
    fun `every reader that validates refuses a wrong value, and reads it as written without validation`() {
        val (project, extension) = project {
            fullRunEveryBuilds.set(0)
            fullRunEveryDays.set(0)
            pathIgnore.set(listOf(""))
            stampedFiles.set(listOf(""))
            environmentInclude.set(listOf("*"))
            systemPropertyIgnore.set(listOf("*"))
        }
        val refused = listOf(
            SettingsCatalog.fullRunEveryBuilds, SettingsCatalog.fullRunEveryDays, SettingsCatalog.pathIgnore,
            SettingsCatalog.stampedFiles, SettingsCatalog.environmentInclude, SettingsCatalog.systemPropertyIgnore,
        )
        val values = ProjectSettings.of(project, extension, settings())
        val unvalidated = ProjectSettings.of(project, extension, settings(), validate = false)

        refused.forEach { entry ->
            val failure = assertThrows<InvalidUserDataException>(entry.name) { values[entry] }
            assertTrue(entry.name in failure.message.orEmpty(), "${entry.name}: ${failure.message}")
            unvalidated[entry]
        }
    }
}
