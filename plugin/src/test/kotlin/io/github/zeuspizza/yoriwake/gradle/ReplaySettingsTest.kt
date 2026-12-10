package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.tasks.ReplayTask
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals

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
                "narrowDependencies", "narrowLineOnlyChanges"),
            named.keys.toList(),
        )
        assertEquals(SettingsCatalog.ENTRIES.count { it.replay != null }, named.size)
        assertEquals(listOf("optimistic", "isolatedCapture", "isolatedCaptureBudget", "narrowDependencies", "narrowLineOnlyChanges"),
            named.values.filter { it.judged }.map { it.name })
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
}
