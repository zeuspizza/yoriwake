package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.tasks.ReplayTask
import io.github.zeuspizza.yoriwake.gradle.wiring.ProjectSettings
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Which catalog settings the replay measures on a build: every one it names is either judged or
 * listed with why, so none can drop out of the table unseen.
 */
class ReplaySettingsTest {

    private fun settings(plainJUnit4: Boolean = false, isolated: Boolean = false, alreadyOn: Set<String> = emptySet()) =
        SettingsCatalog.replaySettings(SettingsCatalog.BuildFacts(plainJUnit4, isolated, alreadyOn)).associateBy { it.name }

    @Test
    fun `every replayable catalog entry is named, judged or with its reason`() {
        val named = settings()

        assertEquals(
            listOf("optimistic", "isolatedCapture", "isolatedCaptureBudget", "recordSequentially", "narrowPlainRunners",
                "narrowDependencies", "narrowLineOnlyChanges", "testWrittenPathsUnread", "looseSourcesUnread", "pathIgnoreDefaults", "pathIgnoreNodeStrict"),
            named.keys.toList(),
        )
        assertEquals(SettingsCatalog.ENTRIES.count { it.replay != null }, named.size)
        assertEquals(
            listOf("optimistic", "isolatedCapture", "isolatedCaptureBudget", "narrowDependencies", "narrowLineOnlyChanges",
                "testWrittenPathsUnread", "looseSourcesUnread", "pathIgnoreDefaults", "pathIgnoreNodeStrict"),
            named.values.filter { it.judged }.map { it.name },
        )
        assertEquals(SettingsCatalog.Replay.CLOSING, named.getValue("pathIgnoreNodeStrict").replay)
        assertEquals("no test task runs plain JUnit 4, so it cannot change which tests run", named.getValue("narrowPlainRunners").reason)
        assertEquals(SettingsCatalog.Replay.LISTED, named.getValue("recordSequentially").replay)
    }

    @Test
    fun `a setting the build already has, or cannot change, is not judged`() {
        val named = settings(plainJUnit4 = true, isolated = true, alreadyOn = setOf(SettingNames.NARROW_DEPENDENCIES))

        assertEquals(true, named.getValue("narrowPlainRunners").judged)
        assertEquals("the build already records every test class in its own JVM", named.getValue("isolatedCapture").reason)
        assertEquals("the build already records every test class in its own JVM", named.getValue("isolatedCaptureBudget").reason)
        assertEquals("already on: the build turns it on, so the default row is this setting", named.getValue("narrowDependencies").reason)
    }

    @Test
    fun `a flag passed only to the replay is not on in the builds it replays`(@TempDir dir: File) {
        File(dir, "gradle.properties").writeText("yoriwake.narrowLineOnlyChanges=true\n")
        val root = ProjectBuilder.builder().withProjectDir(dir).build()
        root.gradle.startParameter.projectProperties = mapOf(
            "yoriwake.mode" to "optimistic", "yoriwake.isolatedCapture" to "true",
            "yoriwake.narrowDependencies" to "true", "yoriwake.narrowLineOnlyChanges" to "false",
        )

        val lines = ReplayTask.catalogLines(root).associate { line -> line.split("\t").let { it[0] to it } }

        assertEquals("true", lines.getValue("optimistic")[2])
        assertEquals("true", lines.getValue("isolatedCapture")[2])
        assertEquals("true", lines.getValue("narrowDependencies")[2])
        assertEquals("false", lines.getValue("narrowLineOnlyChanges")[2])
    }

    @Test
    fun `every setting the replay judges has an already-on reader or is named as having none`() {
        val judged = SettingsCatalog.ENTRIES.filter { it.judged }
        val unread = judged.filter { it !in ProjectSettings.READERS && it !in ReplayTask.NOT_READ_ALREADY_ON }.map { it.name }
        assertEquals(emptyList(), unread)
        assertEquals(emptyList(), ReplayTask.NOT_READ_ALREADY_ON.filterNot { it in judged }.map { it.name })
    }

    @Test
    fun `a judged setting the build turns on is reported already on`(@TempDir dir: File) {
        fun lines(properties: Map<String, String>, dir: File): Map<String, List<String>> {
            File(dir, "gradle.properties").writeText(properties.entries.joinToString("") { "${it.key}=${it.value}\n" })
            val root = ProjectBuilder.builder().withProjectDir(dir).build()
            // Passed on the command line, so the replayed builds read the file's value.
            root.gradle.startParameter.projectProperties = properties
            return ReplayTask.catalogLines(root).map { it.split("\t") }.associateBy { it[0] }
        }
        val off = lines(emptyMap(), File(dir, "off").apply { mkdirs() })
        // A value that turns each non-boolean setting on.
        val samples = mapOf(SettingNames.ISOLATED_CAPTURE_BUDGET to "2x")
        ProjectSettings.READERS.keys.filter { it.judged && it !in ReplayTask.NOT_READ_ALREADY_ON }.forEach { entry ->
            val property = checkNotNull(entry.property)
            val value = if (entry.type == SettingsCatalog.Type.Flag) "true" else samples[property] ?: error("no sample value for ${entry.name}")

            val on = lines(mapOf(property to value), File(dir, entry.name).apply { mkdirs() }).getValue(entry.replayName)

            assertEquals("false", on[2], entry.name)
            assertEquals("already on: the build turns it on, so the default row is this setting", on[3], entry.name)
            assertTrue(off.getValue(entry.replayName)[3] != on[3], entry.name)
        }
    }

    @Test
    fun `a setting every project with tests turns on in its extension is reported already on`(@TempDir dir: File) {
        val root = ProjectBuilder.builder().withProjectDir(dir).build()
        root.tasks.register("test", org.gradle.api.tasks.testing.Test::class.java)
        root.extensions.create("yoriwake", YoriwakeExtension::class.java).narrowDependencies.set(true)

        val lines = ReplayTask.catalogLines(root).map { it.split("\t") }.associateBy { it[0] }

        assertEquals("already on: the build turns it on, so the default row is this setting", lines.getValue("narrowDependencies")[3])
        assertEquals("true", lines.getValue("narrowLineOnlyChanges")[2])
    }

    @Test
    fun `a project whose settings the wiring would refuse still yields the replay's lines`(@TempDir dir: File) {
        val root = ProjectBuilder.builder().withProjectDir(dir).build()
        root.tasks.register("test", org.gradle.api.tasks.testing.Test::class.java)
        root.extensions.create("yoriwake", YoriwakeExtension::class.java).apply {
            enabled.set(false)
            largeChangeThreshold.set(0)
        }

        val lines = ReplayTask.catalogLines(root).map { it.split("\t") }.associateBy { it[0] }

        assertEquals("true", lines.getValue("narrowDependencies")[2])
    }
}
