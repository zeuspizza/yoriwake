package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.ProbeStoreSource
import io.github.zeuspizza.yoriwake.gradle.capture.SelectionRecord
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathFacts
import io.github.zeuspizza.yoriwake.gradle.report.CarriedCoverage
import io.github.zeuspizza.yoriwake.gradle.report.CarriedCoverage.Outcome
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.gradle.api.Project
import org.gradle.api.logging.Logger
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.testing.Test
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testing.jacoco.tasks.JacocoReport

/** `carryCoverage` on Gradle: see [CarriedCoverage]. */
internal object CarryWiring {

    /** Set on a test task that was asked to select, for [keepsAgent]; the test JVM reads nothing of it. */
    const val PROPERTY = "yoriwake.internal.carryCoverage"

    fun dirOf(project: Project, testName: String): File = project.layout.buildDirectory.dir("yoriwake/$testName").get().asFile

    /** What the tests a narrowed run ran covered. JaCoCo's agent writes it here and not at the build's own place, so that nothing takes it for the suite's. */
    private const val RAN_FILE = "ran.exec"

    /** In the task's temporary directory: this run may leave tests out. */
    private const val NARROWS_FILE = "yoriwake-narrows"

    /**
     * Has every run of [test] without the setting, one Gradle takes from its cache too, remove what a run with it
     * left: a report the build pointed there would count it. A condition, as those are asked before the cache.
     */
    fun clearAlways(test: Test, dir: File) {
        test.onlyIf("yoriwake removed what an earlier run carried") {
            clear(dir)
            true
        }
    }

    private fun clear(dir: File) {
        CarriedCoverage.clear(dir)
        File(dir, RAN_FILE).delete()
    }

    /**
     * Declares what a run of [test] writes, so that Gradle's build cache and its up-to-date check hold it with
     * the run's own coverage. A run [asked] to select reads the store.
     */
    fun declare(test: Test, mapDir: File, dir: File, asked: Boolean) {
        // A recording without it left no store, and must not stand in for one with it.
        test.inputs.property("yoriwake.carryCoverage", true)
        test.outputs.file(File(dir, RAN_FILE)).withPropertyName("yoriwakeRanExec").optional()
        test.outputs.file(File(dir, CarriedCoverage.EXEC_FILE)).withPropertyName("yoriwakeCarriedExec").optional()
        test.outputs.file(File(dir, CarriedCoverage.LIST_FILE)).withPropertyName("yoriwakeCarriedList").optional()
        if (asked) {
            test.systemProperty(PROPERTY, "true")
            // A value of ours and not a file input, which a build file edit would be judged by.
            test.inputs.property("yoriwake.probes", test.project.providers.of(ProbeStoreSource::class.java) { it.parameters.mapDir.set(mapDir.absolutePath) })
        }
        // Before the action that chooses, which may write them; a killed run left them otherwise.
        test.onlyIf("yoriwake removed what a stopped run left") {
            forget((it as Test).temporaryDir)
            true
        }
        test.doFirst(YORIWAKE_ACTION) { clear(dir) }
    }

    private fun forget(temporary: File) = listOf(NARROWS_FILE, RAN_FILE).forEach { File(temporary, it).delete() }

    /** Told as a run of [test] is about to leave tests out; [kept] is its JaCoCo, where that stays on. */
    fun narrows(test: Test, kept: JacocoTaskExtension?) {
        if (test.systemProperties[PROPERTY]?.toString() != "true") return
        File(test.temporaryDir, NARROWS_FILE).writeText("")
        if (kept != null) DeleteLeftExecutionFile(test, kept, File(test.temporaryDir, RAN_FILE)).redirect()
    }

    /**
     * Whether a run that records nothing keeps its JaCoCo agent: one that runs every test, whose file is then
     * whole, or one that leaves tests out over a map that holds what they covered. Any other leaves no
     * file, as without the setting: a report of part of a suite would pass for the whole.
     */
    fun keepsAgent(test: Test, mapDir: File, everyTest: Boolean, selects: Boolean, optimistic: Boolean): Boolean =
        test.systemProperties[PROPERTY]?.toString() == "true" && !optimistic &&
            (everyTest || selects && CarriedCoverage.isRecorded(mapDir))

    /** Once the tests of a run that may have left some out ended, writes what those covered, and puts what ran in its place. */
    class Step(
        private val mapDir: File,
        private val dir: File,
        private val temporary: File,
        private val execution: Provider<File>,
        private val filter: Provider<String>,
        private val forking: Provider<String>,
        private val facts: ClasspathFacts,
    ) : AfterTest.Step {

        override fun run(taskPath: String, logger: Logger) {
            if (!File(temporary, NARROWS_FILE).isFile) return
            val began = afterTestPending(CoverageDecoder.recordsDir(mapDir)).lastModified()
            val ran = File(temporary, RAN_FILE)
            var outcome: Outcome? = null
            try {
                val found = CarriedCoverage.write(
                    CarriedCoverage.Run(
                        mapDir, SelectionRecord.runToken(mapDir), ran, runCatching { facts.capturingJacocoVersion() }.getOrNull(),
                        filter.orNull?.takeIf(String::isNotEmpty), forking.get(), StartScope.read(mapDir)?.effective,
                        facts.testOutputs.files,
                        classes = TaskArtifacts(facts.classpath.files, facts.buildDirs.values, facts.testOutputs.files)::visitMainClasses,
                    ),
                    dir,
                )
                when (found) {
                    is Outcome.Carried -> Files.move(ran.toPath(), File(dir, RAN_FILE).toPath(), StandardCopyOption.REPLACE_EXISTING)
                    // Every test ran after all: the file is whole.
                    Outcome.NothingLeftOut -> execution.orNull?.takeIf { ran.isFile }?.let {
                        it.parentFile.mkdirs()
                        Files.move(ran.toPath(), it.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                    is Outcome.Refused -> Unit
                }
                outcome = found
                CarriedCoverage.line(taskPath, found, dir)?.let(logger::lifecycle)
            } finally {
                if (outcome !is Outcome.Carried) clear(dir)
                // Records of an earlier run that could not be deleted were put into it as if this one had made them.
                if (outcome != Outcome.NothingLeftOut) execution.orNull?.takeIf { it.isFile && it.lastModified() >= began }?.delete()
                forget(temporary)
            }
        }
    }

    /** Has `jacocoTestReport` read what `test` ran and carried. Any other task finds no file, as where a run narrows without the setting. */
    fun wireReport(project: Project) {
        val dir = dirOf(project, "test")
        val both = project.files(File(dir, RAN_FILE), File(dir, CarriedCoverage.EXEC_FILE)).filter(File::isFile)
        project.tasks.withType(JacocoReport::class.java).configureEach { if (it.name == "jacocoTestReport") it.executionData(both) }
    }
}
