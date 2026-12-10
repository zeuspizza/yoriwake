package io.github.zeuspizza.yoriwake.gradle.tasks

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.TrialReport
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import java.io.File

/**
 * `yoriwakeTrialReport`: the trial's verdict. Reads, per test task, what this run wrote beside its
 * map, checks the working tree is as the trial found it, writes `trial.json` and `trial.md`, and
 * fails unless at least one task recorded and none failed to.
 */
@UntrackedTask(because = "it reads what the test tasks of this run wrote")
internal abstract class TrialReportTask : DefaultTask() {

    /** Every test task path the trial saw, with whether the plugin was applied to its project. */
    @get:Internal
    abstract val tasksSeen: MapProperty<String, Boolean>

    @get:Internal
    abstract val cacheDir: Property<String>

    /** [io.github.zeuspizza.yoriwake.gradle.facts.TrialPreconditions]'s answer at configuration. */
    @get:Internal
    abstract val baseline: Property<String>

    @get:Internal
    abstract val outputDir: Property<String>

    @TaskAction
    fun report() {
        val answer = io.github.zeuspizza.yoriwake.gradle.facts.TrialPreconditions.parse(baseline.get())
        // A refusal fails configuration, so a report never runs on one.
        answer as io.github.zeuspizza.yoriwake.gradle.facts.TrialPreconditions.Answer.Baseline
        val git = ChangeDetection.directRunner(answer.top)
        val head = ChangeDetection.head(git)
        fun fresh(file: File) = file.isFile && file.lastModified() >= answer.started
        val rows = tasksSeen.get().toSortedMap().map { (path, configured) ->
            val mapDir = MapLocation.forTask(File(cacheDir.get()), path)
            val taskFactsFile = File(mapDir, Audit.TaskFacts.FILE)
            val doctorFile = File(mapDir, Doctor.DOCTOR_FILE)
            val doctorFresh = fresh(doctorFile)
            val findings = if (doctorFresh) TrialReport.doctorFindings(doctorFile.readText()) else emptyList()
            val runFile = File(mapDir, TrialReport.RUN_FILE).takeIf(::fresh)
            val counts = runFile?.readLines().orEmpty().mapNotNull { line ->
                line.split("=", limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1].toIntOrNull() }
            }.toMap()
            val taskFactsFresh = fresh(taskFactsFile)
            TrialReport.classify(
                TrialReport.Evidence(
                    task = path,
                    configured = configured,
                    taskFactsFresh = taskFactsFresh,
                    develocity = if (taskFactsFresh) Audit.TaskFacts.read(mapDir).develocity else null,
                    doctorFresh = doctorFresh,
                    doctorDecline = TrialReport.doctorDecline(findings),
                    doctorFindings = findings.map { it.first }.distinct(),
                    mapExists = mapDir.isDirectory,
                    coverageRecords = TrialReport.coverageRecords(mapDir),
                    captureCommit = File(mapDir, AgentContract.CAPTURE_COMMIT_FILE).takeIf { it.isFile }
                        ?.readText()?.trim()?.ifEmpty { null },
                    head = head,
                    tests = counts["tests"],
                    failures = counts["failures"],
                ),
            )
        }
        val after = TrialReport.snapshot(git, answer.top)
        val changed = after?.let { TrialReport.changedPaths(answer.status, it) }
            ?: listOf("(git could not list the working tree's status)")
        val verdict = TrialReport.Verdict(rows, changed)
        TrialReport.write(File(outputDir.get()), verdict)
        TrialReport.lines(verdict).forEach { logger.lifecycle("[yoriwake] $it") }
        verdict.failure?.let { throw GradleException("[yoriwake] ${verdict.lastLine}") }
    }

    internal companion object {
        const val NAME = "yoriwakeTrialReport"
    }
}
