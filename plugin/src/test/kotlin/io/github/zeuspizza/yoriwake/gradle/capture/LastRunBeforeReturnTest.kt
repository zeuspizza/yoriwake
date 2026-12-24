package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSetFile
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.LastRun
import io.github.zeuspizza.yoriwake.gradle.wiring.declinedLeftAloneMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.develocityRefusalMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.parallelRefusalMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.ranMarker
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** The decode leaves `last-run.json` for every run that executed, wherever it then stops. */
class LastRunBeforeReturnTest {

    @TempDir
    lateinit var dir: File

    private val said = mutableListOf<String>()

    private fun decode(mapDir: File, selecting: Boolean = false, complementing: Boolean = false) {
        said.clear()
        DecodeRun(
            taskPath = ":test", patterns = emptyList(), selecting = selecting, observing = false, asksSelection = selecting,
            complementing = complementing, wholeTask = false, loadedScope = emptyList(), datesTheMap = !selecting, undatedReason = "",
            effectiveScope = null, isolated = false, scheduleSet = false, rootDir = dir, mapDir = mapDir, facts = NoClasspath(dir),
            taskArtifacts = { error("no classes here") }, junitXml = null, unionDiscarded = "",
            logger = object : DecodeRun.Log {
                override fun lifecycle(message: String) { said += message }
                override fun warn(message: String) { said += message }
                override fun info(message: String) { said += message }
            },
            mergesDecisions = true, host = Doctor.Host.GRADLE, firstToAdvise = { false },
        ).run()
    }

    private fun executed(name: String): File = File(dir, "maps/$name").also { mapDir ->
        CoverageDecoder.recordsDir(mapDir).mkdirs()
        ranMarker(CoverageDecoder.recordsDir(mapDir)).writeText(ChangeSetFile.process)
    }

    /** [stopsWith] is what the decode says where it returns, so each case is known to stop there. */
    private fun assertLeft(mapDir: File, stopsWith: String, selecting: Boolean = false, complementing: Boolean = false) {
        decode(mapDir, selecting, complementing)
        assertContains(said.joinToString("\n"), stopsWith)
        assertContains(LastRun.fileIn(mapDir).readText(), "\"task\": \":test\"")
    }

    private fun worker(mapDir: File) = File(CoverageDecoder.recordsDir(mapDir), "worker-1").apply { mkdirs() }

    @Test
    fun `whatever makes the decode stop, the run it decodes has its file`() {
        executed("develocity").let { develocityRefusalMarker(CoverageDecoder.recordsDir(it)).writeText("on"); assertLeft(it, "Develocity declined this run") }
        executed("parallel").let { parallelRefusalMarker(CoverageDecoder.recordsDir(it)).writeText("on"); assertLeft(it, "in-JVM parallelism") }
        executed("unconfirmed").let { File(worker(it), AgentContract.PARALLEL_UNCONFIRMED_FILE).writeText("why\n"); assertLeft(it, "so nothing was captured") }
        executed("complement").let { File(it, AgentContract.COMPLEMENT_RECORD_FILE).writeText("#!commit\tabc\n"); assertLeft(it, "complemented", complementing = true) }
        executed("left-alone").let { declinedLeftAloneMarker(CoverageDecoder.recordsDir(it)).writeText("recorded alone"); assertLeft(it, "recorded alone") }
        executed("narrowed").let { worker(it); assertLeft(it, "selected part of the suite", selecting = true) }
        executed("nothing").let { assertLeft(it, "selected no tests", selecting = true) }
    }

    @Test
    fun `a build in which the task did not execute writes none`() {
        val mapDir = executed("up-to-date").also { ranMarker(CoverageDecoder.recordsDir(it)).delete() }
        decode(mapDir)
        assertContains(said.joinToString("\n"), "did no work")
        assertFalse(LastRun.fileIn(mapDir).exists())
        assertEquals(emptyList(), said.filter { "could not" in it })
    }

    @Test
    fun `what a killed build left makes no file for a later one`() {
        val mapDir = executed("killed").also { ranMarker(CoverageDecoder.recordsDir(it)).writeText("another-1") }
        decode(mapDir, selecting = true)
        assertFalse(LastRun.fileIn(mapDir).exists())
    }

    private class NoClasspath(override val rootDir: File) : ClasspathView {
        override val moduleDirs = emptyMap<String, String>()
        override val buildDirs = emptyMap<String, String>()
        override val dependencyHomes = emptyMap<String, File>()
        override val ownPath = ":"
        override fun classpathFiles() = emptySet<File>()
        override fun testOutputFiles() = emptySet<File>()
        override fun compileTimeFiles() = emptySet<File>()
        override fun declaredModules() = emptySet<String>()
        override fun jacocoVersion(): String? = null
        override fun jacocoSetting() = ""
        override fun testJvm(): Int? = null
        override fun agentCeiling(): String? = null
    }
}
