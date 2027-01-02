package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.SelectionRecord
import io.github.zeuspizza.yoriwake.gradle.report.DeselectedXml
import java.io.File
import org.gradle.api.logging.Logger
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.testing.Test

/** `reportDeselected` on Gradle: see [DeselectedXml]. */
internal object ReportDeselectedWiring {

    /**
     * In the task's temporary directory: the reports a failed run added after Gradle had recorded the task's outputs.
     * By its path, as asking the task for that directory makes it, in a build without the setting too.
     */
    private fun created(test: Test): Provider<File> =
        test.project.layout.buildDirectory.file("tmp/${test.name}/yoriwake-reports.txt").map { it.asFile }

    /**
     * Removes what a failed run added, before any run of [test]: Gradle does not know those files as the task's,
     * so it would leave them in a directory outside the build directory, and not store the next run's result in
     * its cache. A condition, as those are asked before Gradle looks at the outputs.
     */
    fun clearAlways(test: Test) {
        val list = created(test)
        test.onlyIf("yoriwake removed the reports it added to a failed run") {
            DeselectedXml.clear(list.get())
            true
        }
    }

    /** Has the test JVMs of [test] name what they leave out, which also makes the setting an input of the task. */
    fun declare(test: Test) {
        test.systemProperty(AgentContract.REPORT_DESELECTED_PROPERTY, "true")
    }

    /** After the steps of a passing run: Gradle records what they wrote as the task's own output, and removes it itself. */
    fun keepWithTheTask(test: Test) {
        val list = created(test)
        test.doLast(YORIWAKE_ACTION) { list.get().delete() }
    }

    fun step(test: Test, mapDir: File): AfterTest.Step {
        val xml = test.reports.junitXml
        // As the build leaves it once configured: it may move the report, or switch it off.
        val reports: Provider<File> = test.project.provider { xml.outputLocation.asFile.orNull?.takeIf { xml.required.getOrElse(true) } }
        return Step(mapDir, created(test).get(), reports)
    }

    private class Step(private val mapDir: File, private val created: File, private val reports: Provider<File>) : AfterTest.Step {

        override fun run(taskPath: String, logger: Logger) {
            val dir = reports.orNull
                ?: return logger.info("[yoriwake] $taskPath: its JUnit XML report is switched off, so the tests this run left out are in none")
            val began = afterTestPending(CoverageDecoder.recordsDir(mapDir)).lastModified()
            DeselectedXml.write(DeselectedXml.Run(mapDir, SelectionRecord.runToken(mapDir), dir, began, ::caseOf, created))
                ?.lines(taskPath)?.forEach(logger::lifecycle)
        }
    }

    /** The engines whose tests Gradle 8.14 and 9 are known to report under their display names. */
    private val KNOWN = setOf("junit-jupiter", "junit-vintage", "junit4", "spock", "testng", "archunit")

    /**
     * As Gradle names a test: its display name, in a suite named after the class, or after the class's
     * display name where that is not just the class's simple name.
     */
    fun caseOf(test: DeselectedXml.Names): DeselectedXml.Case? {
        if (test.engine !in KNOWN) return null
        val simple = listOf(".", "\$").any { test.className.endsWith(it + test.classDisplayName) }
        return DeselectedXml.Case(
            if (simple) test.className else test.classDisplayName, test.className, test.className, test.displayName,
            // Each report of Gradle's holds the tests of one class.
            suiteIsClass = false,
        )
    }
}
