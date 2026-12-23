package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.TrialReport
import io.github.zeuspizza.yoriwake.gradle.report.TrialReport.Evidence
import io.github.zeuspizza.yoriwake.gradle.report.TrialReport.State
import io.github.zeuspizza.yoriwake.gradle.report.write
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class TrialReportTest {

    private val head = "a".repeat(40)

    private val recorded = Evidence(
        task = ":test", configured = true, taskFactsFresh = true, doctorFresh = true, mapExists = true,
        coverageRecords = 3, captureCommit = head, head = head, tests = 3, failures = 0,
    )

    private fun classify(e: Evidence) = TrialReport.classify(e).let { it.state to it.reason }

    @Test
    fun `a task with every piece of evidence is recorded`() {
        assertEquals(State.RECORDED to null, classify(recorded))
    }

    @Test
    fun `the first missing piece of evidence names why a task is not recorded`() {
        assertEquals(State.NOT_RECORDED to "not-wired", classify(recorded.copy(configured = false)))
        assertEquals(State.NOT_RECORDED to "no-map", classify(recorded.copy(mapExists = false, coverageRecords = 0)))
        assertEquals(State.NOT_RECORDED to "no-coverage", classify(recorded.copy(coverageRecords = 0)))
        assertEquals(State.NOT_RECORDED to "stale-stamp", classify(recorded.copy(captureCommit = "b".repeat(40))))
        assertEquals(State.NOT_RECORDED to "stale-stamp", classify(recorded.copy(captureCommit = null)))
        assertEquals(State.NOT_RECORDED to "no-doctor", classify(recorded.copy(doctorFresh = false)))
    }

    @Test
    fun `a decline is read before the missing task facts a decline at configuration leaves`() {
        val declined = recorded.copy(taskFactsFresh = false, doctorDecline = "jacoco-disabled", coverageRecords = 0)
        assertEquals(State.DECLINED to "jacoco-disabled", classify(declined))
        assertEquals(State.DECLINED to "develocity-test-selection", classify(recorded.copy(develocity = "develocity-test-selection")))
    }

    @Test
    fun `a task that ran no test is listed, and one that never ran is not recorded`() {
        val skipped = recorded.copy(taskFactsFresh = false, tests = null, testClasses = 0)
        assertEquals(State.NO_TESTS to null, classify(skipped))
        assertEquals(State.NO_TESTS to null, classify(recorded.copy(tests = 0)))
        assertEquals(State.NO_TESTS to null, classify(skipped.copy(taskFactsFresh = true, coverageRecords = 0)), "its decode wrote that it has none")
        assertEquals(State.NOT_RECORDED to "not-run", classify(skipped.copy(doctorFresh = false)))
        assertEquals(State.NOT_RECORDED to "not-run", classify(skipped.copy(testClasses = 2)))
        assertEquals(State.NOT_RECORDED to "not-run", classify(skipped.copy(testClasses = null)))
    }

    @Test
    fun `the trial fails unless a task recorded and none failed to`() {
        fun verdict(vararg e: Evidence) = TrialReport.Verdict(e.map(TrialReport::classify), emptyList())
        assertNull(verdict(recorded, recorded.copy(task = ":b:test", tests = 0)).failure)
        assertEquals("no task recorded", verdict(recorded.copy(tests = 0)).failure)
        assertEquals(
            "no task recorded; declined: :test develocity-test-selection",
            verdict(recorded.copy(develocity = "develocity-test-selection")).failure,
        )
        assertEquals(
            "1 task(s) not recorded: :b:test no-coverage",
            verdict(recorded, recorded.copy(task = ":b:test", coverageRecords = 0)).failure,
        )
        assertEquals(
            "TRIAL: FAIL (the trial changed the working tree: README.md)",
            TrialReport.Verdict(listOf(TrialReport.classify(recorded)), listOf("README.md")).lastLine,
        )
    }

    @Test
    fun `on Maven, a decline the build reported is declined, and a changed checkout is worded as one`() {
        assertEquals(State.DECLINED to "jacoco-skipped", classify(recorded.copy(declined = "jacoco-skipped")))
        assertEquals(State.NOT_RECORDED to "not-wired", classify(recorded.copy(configured = false, declined = "jacoco-skipped")))
        val verdict = TrialReport.Verdict(listOf(TrialReport.classify(recorded)), listOf("README.md"), Doctor.Host.MAVEN)
        assertEquals(
            "TRIAL: FAIL (the checkout changed during the trial (a test writing by absolute path, or an edit made meanwhile): README.md)",
            verdict.lastLine,
        )
        assertContains(TrialReport.json(verdict), "\"host\": \"maven\"")
        assertContains(TrialReport.json(verdict.copy(host = Doctor.Host.GRADLE)), "\"host\": \"gradle\"")
    }

    @Test
    fun `the doctor's own findings, not the build's, say whether it declined`() {
        val json = """
            {
              "version": 1,
              "task": ":test",
              "build": [
                {"token": "supported", "severity": "info", "source": "static"}
              ],
              "buildRecommended": [],
              "findings": [
                {"token": "jacoco-disabled", "severity": "blocks", "source": "static"},
                {"token": "framework", "severity": "info", "source": "recorded"}
              ],
              "recommended": [],
              "optIns": []
            }
        """.trimIndent()
        val findings = TrialReport.doctorFindings(json)
        assertEquals(listOf("jacoco-disabled", "framework"), findings.map { it.first })
        assertEquals("jacoco-disabled", TrialReport.doctorDecline(findings))
        assertNull(TrialReport.doctorDecline(listOf("supported" to "info", "framework" to "info")))
    }

    @Test
    fun `a task the doctor finds no tests in is not declined`() {
        assertNull(TrialReport.doctorDecline(listOf("no-tests" to "info")))
        assertEquals("jacoco-disabled", TrialReport.doctorDecline(listOf("no-tests" to "info", "jacoco-disabled" to "blocks")))
        assertEquals("declined", TrialReport.doctorDecline(listOf("framework" to "info")))
    }

    @Test
    fun `the findings are read from the doctor's own report as it writes it`(@TempDir dir: File) {
        fun finding(token: String, severity: Doctor.Severity) = Doctor.Finding(token, severity, "sentence \"quoted\"")
        Doctor.write(
            dir,
            Doctor.Build(listOf(finding("supported", Doctor.Severity.INFO)), emptyList()),
            Doctor.Report(
                ":test",
                listOf(finding("jacoco-disabled", Doctor.Severity.BLOCKS), finding("framework", Doctor.Severity.INFO)),
                emptyList(),
                emptyList(),
            ),
        )
        val findings = TrialReport.doctorFindings(File(dir, Doctor.DOCTOR_FILE).readText())
        assertEquals(listOf("jacoco-disabled" to "blocks", "framework" to "info"), findings)
        assertEquals("jacoco-disabled", TrialReport.doctorDecline(findings))
    }

    @Test
    fun `a path already dirty that changes again counts as changed`() {
        val before = mapOf(" M README.md" to "h1")
        assertEquals(listOf("README.md"), TrialReport.changedPaths(before, mapOf(" M README.md" to "h2")))
        assertEquals(listOf("out.txt"), TrialReport.changedPaths(before, before + ("?? out.txt" to "h3")))
        assertEquals(emptyList(), TrialReport.changedPaths(before, before))
    }

    @Test
    fun `an untracked file of Kotlin's own state is not compared, a tracked one and any other are`(@TempDir dir: File) {
        val git = io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection.Runner {
            listOf("?? .kotlin/sessions/kotlin-compiler-1.salive", "?? buildSrc/.kotlin/errors/e.log", " M lib/.kotlin/kept.txt", "?? out.kotlin")
        }

        val snapshot = TrialReport.snapshot(git, dir)

        assertEquals(setOf(" M lib/.kotlin/kept.txt", "?? out.kotlin"), snapshot?.keys)
    }

    @Test
    fun `the verdict prints no share and no time`() {
        val verdict = TrialReport.Verdict(listOf(TrialReport.classify(recorded)), emptyList())
        val text = TrialReport.markdown(verdict) + TrialReport.lines(verdict).joinToString("\n") + TrialReport.json(verdict)
        assertFalse('%' in text, text)
        assertFalse(Regex("""\d+(\.\d+)?\s*(s|ms|min)\b""").containsMatchIn(text), text)
    }
}
