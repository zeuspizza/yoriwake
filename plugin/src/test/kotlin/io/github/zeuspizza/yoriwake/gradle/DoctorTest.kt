package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.capture.ReviewedLibraries
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.NamedText
import io.github.zeuspizza.yoriwake.gradle.capture.TestInputs
import io.github.zeuspizza.yoriwake.gradle.capture.ValueDigests
import io.github.zeuspizza.yoriwake.gradle.change.ForcingPaths
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.CLOSES_HEADING
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.DoctorConsole
import io.github.zeuspizza.yoriwake.gradle.report.DoctorScan
import io.github.zeuspizza.yoriwake.gradle.report.GuessableDigests
import io.github.zeuspizza.yoriwake.gradle.report.OPT_INS_HEADING
import io.github.zeuspizza.yoriwake.gradle.report.RECOMMENDED_HEADING
import io.github.zeuspizza.yoriwake.gradle.report.audit
import io.github.zeuspizza.yoriwake.gradle.report.blockers
import io.github.zeuspizza.yoriwake.gradle.report.lines
import io.github.zeuspizza.yoriwake.gradle.report.percent
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import kotlin.test.assertContains
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DoctorTest {

    private fun facts(
        framework: String? = Audit.TaskFacts.PLATFORM,
        parallelism: String? = null,
        refusal: ScopeOutcome.NotApplied? = null,
        scan: DoctorScan.Result? = DoctorScan.Result(emptyList(), emptyList(), emptyList()),
        recordSequentially: Boolean = false,
        narrowPlainRunners: Boolean = false,
        narrowLineOnlyChanges: Boolean = false,
        forcing: ForcingPaths.Classified? = null,
        trackedEdits: Int? = null,
        forcingFailure: String? = null,
        host: Doctor.Host = Doctor.Host.GRADLE,
        runDecline: Pair<String, String>? = null,
        parallelismUnread: String? = null,
        judgesPlainRunners: Boolean = true,
    ) = Doctor.TaskFacts(
        judgesPlainRunners = judgesPlainRunners,
        taskPath = ":app:test", captureTask = "test", scopeRefusal = refusal, testJava = 21,
        framework = framework, parallelism = parallelism,
        settings = SettingSnapshot(
            mapOf(
                SettingsCatalog.recordSequentially.name to recordSequentially,
                SettingsCatalog.narrowPlainRunners.name to narrowPlainRunners,
                SettingsCatalog.narrowLineOnlyChanges.name to narrowLineOnlyChanges,
            ),
        ),
        scan = scan, scanFailure = null, forcing = forcing, trackedEdits = trackedEdits, forcingFailure = forcingFailure,
        host = host, runDecline = runDecline, parallelismUnread = parallelismUnread,
    )

    private fun report(facts: Doctor.TaskFacts, mapDir: File) = Doctor.task(facts, mapDir)

    private fun Doctor.Report.text() = Doctor.lines(this).joinToString("\n")

    @Test
    fun `in-JVM parallelism is a blocker whose narrowing remedy appears only among the opt-ins`(@TempDir dir: File) {
        val report = report(facts(parallelism = "junit.jupiter.execution.parallel.enabled in junit-platform.properties"), dir)
        val blocker = report.findings.single { it.token == Audit.BlockerKind.IN_JVM_PARALLELISM.token }
        assertEquals(Doctor.Severity.BLOCKS, blocker.severity)
        assertTrue("junit-platform.properties" in blocker.sentence)
        assertTrue(report.findings.none { SettingNames.RECORD_SEQUENTIALLY in it.sentence + it.remedy + it.line })
        assertTrue("remain safe" in "${blocker.remedy}", "${blocker.remedy}")
        assertTrue(report.recommended.none { SettingNames.RECORD_SEQUENTIALLY in "${it.line}" || "recordSequentially" in "${it.line}" })
        val optIn = report.optIns.single { "recordSequentially" in it.line!! }
        assertEquals(Doctor.Severity.NARROWS, optIn.severity)
        val text = report.text()
        // Its cost is printed before its line, under the opt-ins heading.
        assertTrue(text.indexOf(OPT_INS_HEADING) < text.indexOf("recordSequentially narrows"))
        assertTrue(text.indexOf("recordSequentially narrows") < text.indexOf("if you accept that: yoriwake { recordSequentially"))
    }

    @Test
    fun `a task with no tests gets one line, and no blocker`(@TempDir dir: File) {
        val static = report(facts(framework = "JUnit 3 or plain test classes", host = Doctor.Host.MAVEN).copy(noTests = true), dir)
        assertEquals(listOf(":app:test", "  ok      no test classes, so there is nothing to record or select"), Doctor.lines(static))

        // What the last build found takes the place of the missing map, and hides nothing else.
        Audit.TaskFacts.recordNoTests(dir, true)
        val recorded = report(facts(parallelism = "a system property", host = Doctor.Host.MAVEN), dir).findings.map { it.token }
        assertTrue("no-tests" in recorded && "no-map" !in recorded && Audit.BlockerKind.IN_JVM_PARALLELISM.token in recorded, "$recorded")
        assertTrue(report(facts(), dir).findings.any { it.token == "no-map" }, "on Gradle the classes there now decide")
    }

    @Test
    fun `a test task that is not test says which command records it`(@TempDir dir: File) {
        fun supported(facts: Doctor.TaskFacts) = report(facts, dir).findings.single { it.token == Doctor.Token.SUPPORTED.token }.sentence

        assertTrue("whenever it runs (`./gradlew :app:slowTest`" in supported(facts().copy(ownCommand = "./gradlew :app:slowTest")))
        assertFalse("whenever" in supported(facts()))
    }

    @Test
    fun `what reads the same for a second task is named, its blockers and its own findings are printed`(@TempDir dir: File) {
        val console = DoctorConsole()
        val parallel = "a system property"
        val first = report(facts(parallelism = parallel), File(dir, "a"))
        val second = report(facts(parallelism = parallel, trackedEdits = 3).copy(taskPath = ":lib:test"), File(dir, "b"))

        assertEquals(Doctor.lines(first), console.lines(first))
        val printed = console.lines(second)

        assertTrue(printed.first() == ":lib:test" && printed.any { it.startsWith("  BLOCKS ") }, "$printed")
        assertTrue(printed.any { "yoriwake configures :lib:test" in it }, "$printed")
        assertTrue(printed.none { "framework: junit-platform" in it || it.trim() in setOf(OPT_INS_HEADING, CLOSES_HEADING) }, "$printed")
        assertTrue(printed.any { it.startsWith("  ok      ") && it.endsWith("more checks, the same as for another task") }, "$printed")
        assertTrue(printed.any { it.startsWith("  Settings offered here too, as for another task: ") && "`recordSequentially`" in it }, "$printed")
        assertTrue(printed.last().startsWith("  All of it: doctor.json"), "$printed")
    }

    @Test
    fun `narrowLineOnlyChanges is offered as an opt-in only while it is off`(@TempDir dir: File) {
        fun offered(on: Boolean) = report(facts(narrowLineOnlyChanges = on), dir).optIns.any { "narrowLineOnlyChanges" in "${it.line}" }
        assertTrue(offered(on = false))
        assertFalse(offered(on = true))
    }

    @Test
    fun `with recordSequentially on, parallelism blocks nothing and is no longer offered`(@TempDir dir: File) {
        val report = report(facts(parallelism = "a system property", recordSequentially = true), dir)
        assertTrue(report.findings.none { it.severity == Doctor.Severity.BLOCKS })
        assertTrue(report.optIns.none { "recordSequentially" in it.line!! })
    }

    @Test
    fun `a declined task carries the audit's own wording of the decline`(@TempDir dir: File) {
        val refusal = ScopeOutcome.NotApplied("no java plugin", ScopeOutcome.NotApplied.Kind.NO_HOST_PLUGIN)
        val report = report(facts(refusal = refusal), dir)
        val audit = Audit.blockers(Audit.TaskFacts(Audit.TaskFacts.PLATFORM, null), refusal).single()
        val finding = report.findings.single { it.token == "no-host-plugin" }
        assertEquals(audit.detail, finding.sentence)
        assertEquals(audit.remedy, finding.remedy)
        // Nothing else claims this task narrows.
        assertTrue(report.findings.none { it.token == Doctor.Token.SUPPORTED.token })
        assertTrue(report.optIns.isEmpty())
        assertTrue(report.recommended.isEmpty())
    }

    @Test
    fun `plain JUnit 4 is a blocker with narrowPlainRunners only as an opt-in`(@TempDir dir: File) {
        val report = report(facts(framework = Audit.TaskFacts.JUNIT4), dir)
        assertNotNull(report.findings.singleOrNull { it.token == Audit.BlockerKind.NOT_ON_JUNIT_PLATFORM.token })
        val blocker = report.findings.single { it.token == Audit.BlockerKind.NOT_ON_JUNIT_PLATFORM.token }
        assertTrue("narrowPlainRunners" !in "${blocker.remedy}")
        // The safe route the audit names beside the opt-in stays the blocker's fix.
        assertTrue("junit-vintage.init.gradle.kts" in "${blocker.remedy}", "${blocker.remedy}")
        assertTrue("Opt-ins that run fewer tests" in "${blocker.remedy}")
        assertNotNull(report.optIns.singleOrNull { "narrowPlainRunners" in it.line!! })
    }

    @Test
    fun `on Maven plain JUnit 4 is offered narrowPlainRunners, as a command-line property like every opt-in`(@TempDir dir: File) {
        val report = report(facts(framework = Audit.TaskFacts.JUNIT4, host = Doctor.Host.MAVEN), dir)
        assertNotNull(report.findings.singleOrNull { it.token == Audit.BlockerKind.NOT_ON_JUNIT_PLATFORM.token })
        assertTrue(report.optIns.any { it.line == "-Dyoriwake.narrowPlainRunners" }, report.text())
        assertTrue(report.optIns.isNotEmpty())
        assertTrue(report.optIns.all { it.line!!.startsWith("-Dyoriwake.") }, report.optIns.joinToString { "${it.line}" })
    }

    @Test
    fun `plain JUnit 4 on a provider that judges no runner stays blocked under narrowPlainRunners, and is not offered it`(@TempDir dir: File) {
        for (on in listOf(false, true)) {
            val report = report(
                facts(
                    framework = Audit.TaskFacts.JUNIT4, host = Doctor.Host.MAVEN, narrowPlainRunners = on, judgesPlainRunners = false,
                ),
                dir,
            )
            assertNotNull(report.findings.singleOrNull { it.token == Audit.BlockerKind.NOT_ON_JUNIT_PLATFORM.token })
            assertTrue("leaves out whole plain JUnit 4 classes" !in report.text(), report.text())
            assertTrue(report.optIns.none { "narrowPlainRunners" in it.line!! }, report.text())
        }
    }

    @Test
    fun `a run's own decline blocks the task, which is then neither supported nor offered opt-ins`(@TempDir dir: File) {
        val sentence = "lib come(s) from a repository, not this build (add -am); every test runs"
        val report = report(facts(runDecline = "reactor-module-from-repository" to "reactor-module-from-repository: $sentence"), dir)
        val decline = report.findings.single { it.token == "reactor-module-from-repository" }
        assertEquals(Doctor.Severity.BLOCKS, decline.severity)
        assertEquals(sentence, decline.sentence)
        assertTrue(report.findings.none { it.token == Doctor.Token.SUPPORTED.token || it.token == Doctor.Token.NO_MAP.token })
        assertTrue(report.optIns.isEmpty())
    }

    @Test
    fun `parallelism that could not be read is not checked, never absent`(@TempDir dir: File) {
        val report = report(facts(parallelismUnread = "the test resources are not compiled yet"), dir)
        assertTrue(report.findings.none { it.token == Doctor.Token.PARALLELISM.token })
        assertTrue(report.findings.any { it.token == Doctor.Token.NOT_CHECKED.token && "not compiled yet" in it.sentence })
    }

    @Test
    fun `paths that would force a run widen, tracked edits are counted, and an unknown change set is not checked`(@TempDir dir: File) {
        val untracked = ForcingPaths.Classified(
            origins = mapOf("data/fixture.json" to ForcingPaths.Origin.UNTRACKED),
            moves = emptyMap(), sourceDirOf = emptyMap(), unnamed = 0,
        )
        val forcing = report(facts(forcing = untracked, trackedEdits = 2), dir).findings
        assertTrue(forcing.single { it.token == Doctor.Token.FORCING_PATH.token }.let {
            it.severity == Doctor.Severity.WIDENS && "data/fixture.json" in it.sentence
        })
        assertEquals("2 tracked paths differ from the base", forcing.single { it.token == Doctor.Token.TRACKED_EDITS.token }.sentence)

        val unknown = report(facts(forcingFailure = "git could not tell tracked from untracked for 3 changed paths"), dir).findings
        assertTrue(unknown.none { it.token == Doctor.Token.TRACKED_EDITS.token || it.token == Doctor.Token.FORCING_PATH.token })
        assertTrue(unknown.single { it.token == Doctor.Token.NOT_CHECKED.token && "change set" in it.sentence }
            .sentence.contains("3 changed paths"))
    }

    @Test
    fun `a map that cannot say what widens selection is not checked, never widens`(@TempDir dir: File) {
        val mapDir = map(dir, record("[engine:junit-jupiter]/[class:a.ATest]/[method:one()]", "a.A"))
        assertEquals(
            Audit.Widening.Unavailable.NO_POSITIONS,
            Audit.audit(mapDir, ":app:test", "test", Audit.DEFAULT_UNATTRIBUTABLE_CEILING).widening?.unavailable,
        )
        val findings = report(facts(), mapDir).findings
        assertTrue(findings.none { it.token == Doctor.Token.WIDENING.token })
        assertNotNull(findings.singleOrNull { it.token == Doctor.Token.NOT_CHECKED.token && "What widens selection" in it.sentence })
    }

    @Test
    fun `Kotest is known and runs every spec, and an unknown engine widens`(@TempDir dir: File) {
        val scan = DoctorScan.Result(
            listOf(
                "org.junit.jupiter.engine.JupiterTestEngine",
                "io.kotest.runner.junit.platform.KotestJunitPlatformTestEngine",
                "com.example.HomeGrownEngine",
            ),
            emptyList(), emptyList(),
        )
        val findings = report(facts(scan = scan), dir).findings
        assertEquals(Doctor.Severity.INFO, findings.single { "JupiterTestEngine" in it.sentence }.severity)
        assertEquals(Doctor.Token.ENGINE_RUNS_EVERY_SPEC.token, findings.single { "Kotest" in it.sentence }.token)
        assertEquals(Doctor.Token.ENGINE_UNKNOWN.token, findings.single { "HomeGrownEngine" in it.sentence }.token)
    }

    private fun jar(file: File, vararg entries: Pair<String, String>): File {
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { (name, text) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
        return file
    }

    @Test
    fun `the classpath scan names engines and natives, reviewed or not`(@TempDir dir: File) {
        val classpath = listOf(
            jar(File(dir, "junit-jupiter-engine.jar"), "META-INF/services/org.junit.platform.engine.TestEngine" to "# engines\norg.junit.jupiter.engine.JupiterTestEngine\n"),
            jar(File(dir, "zstd-jni.jar"), "com/github/luben/zstd/util/Native.class" to "", "linux/amd64/libzstd-jni-1.5.6-4.so" to ""),
            jar(File(dir, "jna.jar"), "com/sun/jna/linux-x86-64/libjnidispatch.so" to ""),
        )
        val scan = DoctorScan.scan(classpath)
        assertEquals(listOf("org.junit.jupiter.engine.JupiterTestEngine"), scan.engines)
        val findings = report(facts(scan = scan), File(dir, "map")).findings
        assertEquals(Doctor.Token.NATIVE_REVIEWED.token, findings.single { "libzstd-jni" in it.sentence }.token)
        val jna = findings.single { "libjnidispatch" in it.sentence }
        assertEquals(Doctor.Token.NATIVE_LEFT_OFF.token, jna.token)
        assertTrue("calls any native function" in jna.sentence)
        assertTrue(findings.any { it.token == Doctor.Token.NATIVE_SCAN_LIMITS.token && "system libraries" in it.sentence })
    }

    @Test
    fun `a copy of a reviewed native away from its own loader is not called reviewed, a loader in another jar is`(@TempDir dir: File) {
        val classes = File(dir, "classes").apply { mkdirs() }
        File(classes, "META-INF/services").mkdirs()
        File(classes, "META-INF/services/org.junit.platform.engine.TestEngine").writeText("org.junit.jupiter.engine.JupiterTestEngine\n")
        File(classes, "libnetty_transport_native_epoll_x86_64.so").writeText("")
        val classpath = listOf(
            classes,
            jar(File(dir, "zstd-jni.jar"), "com/github/luben/zstd/util/Native.class" to "", "linux/amd64/libzstd-jni-1.5.6-4.so" to ""),
            jar(File(dir, "fat.jar"), "linux/amd64/libzstd-jni-1.5.6-4.so" to ""),
            jar(File(dir, "netty-common.jar"), "io/netty/util/internal/NativeLibraryUtil.class" to ""),
        )
        val scan = DoctorScan.scan(classpath)
        assertEquals(listOf("org.junit.jupiter.engine.JupiterTestEngine"), scan.engines)
        fun standing(file: String, holder: String) = scan.natives.single { it.fileName == file && it.holder == holder }.verdict.standing
        assertEquals(ReviewedLibraries.Standing.REVIEWED, standing("libzstd-jni-1.5.6-4.so", "zstd-jni.jar"))
        assertEquals(ReviewedLibraries.Standing.UNCHECKED, standing("libzstd-jni-1.5.6-4.so", "fat.jar"))
        assertEquals(ReviewedLibraries.Standing.REVIEWED, standing("libnetty_transport_native_epoll_x86_64.so", "classes"))
    }

    @Test
    fun `a scan out of budget says what it could not check, never that there is nothing`(@TempDir dir: File) {
        val classpath = listOf(jar(File(dir, "a.jar"), "x/libfoo.so" to ""))
        val scan = DoctorScan.scan(classpath, entryBudget = 0)
        assertEquals(listOf("a.jar"), scan.unread)
        val findings = report(facts(scan = scan), File(dir, "map")).findings
        assertTrue(findings.any { it.token == Doctor.Token.NOT_CHECKED.token && "a.jar" in it.sentence })
    }

    @Test
    fun `an unreadable classpath is not checked, not free of native libraries`(@TempDir dir: File) {
        val findings = report(facts(scan = null), dir).findings
        assertTrue(findings.any { it.token == Doctor.Token.NOT_CHECKED.token && "classpath" in it.sentence })
        assertTrue(findings.none { it.token == Doctor.Token.NATIVE_SCAN_LIMITS.token })
    }

    private fun map(dir: File, vararg records: String): File {
        dir.mkdirs()
        File(dir, AgentContract.COVERAGE_FILE).writeText(records.joinToString("\n", postfix = "\n"))
        File(dir, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("${AgentContract.MAP_SCHEMA_VERSION}\n")
        File(dir, CoverageDecoder.CAPTURE_COMMIT_FILE).writeText("abcdef1\n")
        return dir
    }

    private fun record(id: String, vararg classes: String) = "SUCCESSFUL\t1000\t${classes.joinToString(",")}\t$id"

    @Test
    fun `the one-class width is the audit's distribution, with its three widest classes`(@TempDir dir: File) {
        val mapDir = map(
            dir,
            record("[engine:junit-jupiter]/[class:a.ATest]/[method:one()]", "a.Hub", "a.A"),
            record("[engine:junit-jupiter]/[class:a.BTest]/[method:one()]", "a.Hub", "a.B"),
            record("[engine:junit-jupiter]/[class:a.CTest]/[method:one()]", "a.Hub", "a.B", "a.C"),
            record("[engine:junit-jupiter]/[class:a.DTest]/[method:one()]", "a.D"),
        )
        val expected = assertNotNull(Audit.audit(mapDir, ":app:test", "test", Audit.DEFAULT_UNATTRIBUTABLE_CEILING).distribution)
        val width = report(facts(), mapDir).findings.single { it.token == Doctor.Token.ONE_CLASS_WIDTH.token }
        assertTrue("median ${percent(expected.medianShare)}" in width.sentence)
        assertTrue("p90 ${percent(expected.p90Share)}" in width.sentence)
        assertTrue("max ${percent(expected.maxShare)}" in width.sentence)
        assertEquals(expected.hubs.take(3).map { it.className }, width.details.map { it.trim().substringAfter("  ") })
        assertEquals("a.Hub", width.details.first().trim().substringAfter("  "))
    }

    @Test
    fun `a map the audit refuses leaves the widths not checked, with the audit's headline`(@TempDir dir: File) {
        // Every test unattributable: over the audit's ceiling, so it gives no distribution.
        val mapDir = map(dir, record("t1"), record("t2"))
        val findings = report(facts(), mapDir).findings
        assertTrue(findings.any { it.token == Doctor.Token.NOT_CHECKED.token && it.sentence.startsWith("How wide a one-class change is") })
        assertTrue(findings.none { it.token == Doctor.Token.ONE_CLASS_WIDTH.token })
    }

    @Test
    fun `a map without jvm modes is not checked for shared JVMs, and one with shared JVMs gets a count and no verdict`(@TempDir dir: File) {
        val mapDir = map(dir, record("[engine:junit-jupiter]/[class:a.ATest]/[method:one()]", "a.A"))
        assertTrue(report(facts(), mapDir).findings.any { it.token == Doctor.Token.NOT_CHECKED.token && "shared" in it.sentence })
        File(mapDir, AgentContract.JVM_MODE_FILE).writeText("1\tshared\n2\tisolated\n")
        val shared = report(facts(), mapDir).findings.single { it.token == Doctor.Token.SHARED_JVMS.token }
        assertTrue(shared.sentence.startsWith("1 of 2 test JVMs"))
        assertTrue(report(facts(), mapDir).optIns.none { "isolatedCapture" in "${it.line}" })
        File(mapDir, AgentContract.JVM_MODE_FILE).writeText("1\tisolated\n")
        assertTrue(report(facts(), mapDir).findings.none { it.token == Doctor.Token.SHARED_JVMS.token })
    }

    @Test
    fun `without a map the doctor says what a recording run would add`(@TempDir dir: File) {
        assertNotNull(report(facts(), dir).findings.singleOrNull { it.token == Doctor.Token.NO_MAP.token })
    }

    @Test
    fun `a recorded framework that differs from the configuration is printed beside it, the run's trusted`(@TempDir dir: File) {
        Audit.TaskFacts.write(dir, "TestNG", null)
        val differs = report(facts(), dir).findings.single { it.token == Doctor.Token.RECORDED_DIFFERS.token }
        assertEquals(Doctor.Source.RECORDED, differs.source)
        assertTrue("TestNG" in differs.sentence && "the run's is what happened" in differs.sentence)
    }

    @Test
    fun `a GitHub workflow running Gradle without caching the map widens, and the cache step is recommended`(@TempDir dir: File) {
        File(dir, ".github/workflows").mkdirs()
        File(dir, ".github/workflows/ci.yml").writeText("steps:\n  - run: ./gradlew test\n")
        val build = Doctor.build(Doctor.Host.GRADLE, "9.1.0", "8.14", Doctor.Git.Checkout(false, "abc", "merge base with origin/main"),
            Doctor.ciFiles(dir, Doctor.Host.GRADLE), File(dir, "none"))
        assertTrue(build.findings.any { it.token == Doctor.Token.CI_NO_CACHE.token && "will not survive" in it.sentence })
        assertNotNull(build.recommended.singleOrNull { it.token == Doctor.Token.CACHE_STEP.token })
        File(dir, ".github/workflows/ci.yml").writeText("steps:\n  - uses: zeuspizza/yoriwake-action@v1\n")
        val cached = Doctor.build(Doctor.Host.GRADLE, "9.1.0", "8.14", Doctor.Git.Checkout(false, "abc", "x"),
            Doctor.ciFiles(dir, Doctor.Host.GRADLE), File(dir, "none"))
        assertTrue(cached.recommended.isEmpty())
    }

    private fun nightly(dir: File, vararg files: Pair<String, String>, host: Doctor.Host = Doctor.Host.GRADLE): String {
        File(dir, ".github").deleteRecursively()
        files.forEach { (name, text) -> File(dir, name).apply { parentFile.mkdirs() }.writeText(text) }
        return Doctor.nightlyIsolation(Doctor.ciFiles(dir, host)).joinToString(" ")
    }

    @Test
    fun `a workflow that runs the action without its isolated-capture input is told of nightly recording`(@TempDir dir: File) {
        val uses = "steps:\n  - uses: zeuspizza/yoriwake-action@v1\n"
        for (host in Doctor.Host.entries) {
            val said = nightly(dir, ".github/workflows/ci.yml" to uses, host = host)
            for (part in listOf(".github/workflows/ci.yml", "isolated-capture: nightly", "on: schedule", "0.15.0")) assertTrue(part in said, said)
        }
        assertTrue("a.yml, .github/workflows/b.yml run yoriwake-action" in nightly(dir, ".github/workflows/a.yml" to uses, ".github/workflows/b.yml" to uses))
        // The forks alone turn nothing on.
        assertTrue(nightly(dir, ".github/workflows/ci.yml" to "$uses    with:\n      isolated-capture-forks: 2\n").isNotEmpty())
    }

    @Test
    fun `nightly recording is not offered where the input is set or the action does not run`(@TempDir dir: File) {
        val uses = "steps:\n  - uses: zeuspizza/yoriwake-action@v1\n"
        for (value in listOf("true", "nightly")) {
            assertEquals("", nightly(dir, ".github/workflows/ci.yml" to "$uses    with:\n      isolated-capture: $value\n"))
        }
        assertEquals("", nightly(dir, ".github/workflows/a.yml" to uses, ".github/workflows/b.yml" to "$uses    with: {isolated-capture: true}\n"))
        assertEquals("", nightly(dir, ".github/workflows/ci.yml" to "steps:\n  - run: ./gradlew test\n"))
        assertEquals("", nightly(dir))
        assertEquals("", nightly(dir, ".gitlab-ci.yml" to "test:\n  script: ./gradlew test # not yoriwake-action\n"))
        assertTrue(Doctor.nightlyIsolation(null).isEmpty())
    }

    @Test
    fun `a Maven workflow that runs the action caches the map, and one that does not is pointed to it`(@TempDir dir: File) {
        fun build(steps: String): Doctor.Build {
            File(dir, ".github/workflows").mkdirs()
            File(dir, ".github/workflows/ci.yml").writeText("on: [push, pull_request]\njobs:\n  t:\n    steps:\n$steps")
            return Doctor.build(Doctor.Host.MAVEN, "3.9.9", "3.9", Doctor.Git.Checkout(false, "abc", "x"), Doctor.ciFiles(dir, Doctor.Host.MAVEN), File(dir, "none"))
        }
        val action = build("      - run: ./mvnw -version\n      - uses: zeuspizza/yoriwake-action@v1\n")
        assertTrue(action.findings.none { it.token == Doctor.Token.CI_NO_CACHE.token }, "${action.findings}")
        assertTrue(action.recommended.isEmpty() && action.closes.isEmpty(), "$action")

        val uncached = build("      - run: ./mvnw verify\n")
        assertTrue(uncached.findings.any { it.token == Doctor.Token.CI_NO_CACHE.token })
        assertTrue("zeuspizza/yoriwake-action" in uncached.recommended.single().line!!)

        val cached = build("      - uses: actions/cache@v4\n        with:\n          path: .yoriwake\n      - run: ./mvnw verify\n")
        assertEquals("trustedMaps", cached.closes.single().setting)
    }

    @Test
    fun `git and the base are named, or why there is none`() {
        fun tokens(git: Doctor.Git) = Doctor.build(Doctor.Host.GRADLE, "9.1.0", "8.14", git, emptyList(), File("none")).findings.map { it.token }
        assertTrue(Doctor.Token.SHALLOW_CLONE.token in tokens(Doctor.Git.Checkout(true, "abc", "x")))
        val none = Doctor.build(Doctor.Host.GRADLE, "9.1.0", "8.14", Doctor.Git.Checkout(false, null, null), emptyList(), File("none"))
        assertEquals("name one with -Pyoriwake.base=<ref>", none.findings.single { it.token == Doctor.Token.NO_BASE.token }.remedy)
        assertTrue(Doctor.Token.GIT.token in tokens(Doctor.Git.NotACheckout))
    }

    @Test
    fun `a pre-release the build declines blocks, and so does a build yoriwake does not join`() {
        val notAttached = Doctor.Finding(Doctor.Token.NOT_ATTACHED.token, Doctor.Severity.BLOCKS, "not loaded")
        val build = Doctor.build(
            Doctor.Host.MAVEN, "4.0.0-rc-4", "3.9.0", Doctor.Git.NotACheckout, emptyList(), File("none"),
            released = false, notAttached = notAttached,
        )
        val version = build.findings.single { it.token == Doctor.Token.MAVEN_VERSION.token }
        assertEquals(Doctor.Severity.BLOCKS, version.severity)
        assertTrue("not a release" in version.sentence, version.sentence)
        assertTrue(notAttached in build.findings)
        val released = Doctor.build(Doctor.Host.MAVEN, "3.9.9", "3.9.0", Doctor.Git.NotACheckout, emptyList(), File("none"))
        assertEquals(Doctor.Severity.INFO, released.findings.single { it.token == Doctor.Token.MAVEN_VERSION.token }.severity)
    }

    @Test
    fun `the cache size excludes raw records and calls the compressed size an estimate`(@TempDir dir: File) {
        File(dir, "a/raw").mkdirs()
        File(dir, "a/raw/big").writeBytes(ByteArray(3_000_000))
        File(dir, "a/coverage.tsv").writeBytes(ByteArray(1_000_000) { 'x'.code.toByte() })
        val size = Doctor.build(Doctor.Host.GRADLE, "9.1.0", "8.14", Doctor.Git.NotACheckout, emptyList(), dir)
            .findings.single { it.token == Doctor.Token.CACHE_SIZE.token }
        assertTrue(size.sentence.contains("1.0 MB without raw records"), size.sentence)
        assertTrue("an estimate" in size.sentence)
    }

    @Test
    fun `versions compare by their numbers`() {
        assertTrue(Doctor.versionAtLeast("8.14", "8.14"))
        assertTrue(Doctor.versionAtLeast("9.0-rc-1", "8.14"))
        assertTrue(!Doctor.versionAtLeast("8.9", "8.14"))
    }

    @Test
    fun `every published setting has a catalog entry, narrowing or not`() {
        fun names(type: Class<*>) = type.declaredFields
            .filter { java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == String::class.java }
            .map { it.isAccessible = true; it.get(null) as String }
            .filter { it.startsWith("yoriwake.") && !it.startsWith("yoriwake.internal.") }
        val published = names(SettingNames::class.java) + names(Settings::class.java)
        val missing = published.filter { SettingsCatalog.of(it) == null }.distinct()
        assertEquals(emptyList(), missing)
    }

    companion object {
        @JvmStatic
        fun narrowingEntries(): List<String> = SettingsCatalog.ENTRIES.filter { it.narrowing }.map { checkNotNull(it.property) { "${it.name} narrows with no -P key" } }
    }

    @ParameterizedTest
    @MethodSource("narrowingEntries")
    fun `a narrowing setting carries its cost and is never recommended`(property: String) {
        val entry = SettingsCatalog.of(property)!!
        assertTrue(!entry.cost.isNullOrBlank(), "${entry.property} has no cost sentence")
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            val all = listOf(
                facts(parallelism = "a system property"), facts(framework = Audit.TaskFacts.JUNIT4), facts(),
            ).map { report(it, dir) }
            all.flatMap { it.recommended }.forEach { r ->
                assertTrue(property !in "${r.line}" && (entry.extension == null || entry.extension !in "${r.line}"), "${r.line}")
            }
            all.flatMap { it.optIns }.forEach { o ->
                assertEquals(Doctor.Severity.NARROWS, o.severity)
                assertTrue(" narrows: " in o.sentence && o.sentence.substringAfter(" narrows: ").isNotBlank())
            }
            // Bypass modes and the opt-ins of other tools are never offered anywhere.
            val lines = all.flatMap { Doctor.lines(it) }.joinToString("\n")
            listOf("yoriwake.mode", "onlyFailures", "nextFailure").forEach { assertTrue(it !in lines, it) }
            if (entry.bypass) assertTrue(all.flatMap { it.optIns }.none { property in "${it.line}" })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the recommended block and the opt-ins block are printed apart`(@TempDir dir: File) {
        val text = report(facts(), dir).text()
        assertTrue(text.indexOf(RECOMMENDED_HEADING) < text.indexOf(OPT_INS_HEADING))
        assertNull(Regex("$RECOMMENDED_HEADING[\\s\\S]*narrows:[\\s\\S]*$OPT_INS_HEADING").find(text))
    }

    @Test
    fun `a digest a guess can be tested against is named with the line that ends it`(@TempDir dir: File) {
        val rules = EnvironmentFingerprint.Rules(emptyList(), emptyList(), "/w", "/g", "/h")
        fun map(name: String, protection: ValueDigests.Protection) = File(dir, name).apply {
            mkdirs()
            val arguments = NamedText.ofArguments(listOf("-Ddb.password=x"))
            TestInputs.writePending(
                this, TestInputs.View(mapOf("env:API_TOKEN" to "x", "system-properties" to arguments.text), named = mapOf("system-properties" to arguments.spans)),
                rules, protection,
            )
            TestInputs.write(this, emptyList(), listOf("w"), TestInputs.readPending(this))
        }
        val exposed = map("exposed", ValueDigests.Protection(emptyList(), null))
        val finding = assertNotNull(GuessableDigests.finding(facts().copy(systemProperties = listOf("db.password", "mode")), exposed))
        assertEquals("secret-digested", finding.token)
        assertContains(finding.sentence, "2 values whose names are a secret's (API_TOKEN, db.password)")
        assertTrue(finding.remedy.orEmpty().startsWith("yoriwake { secretNames.add(\"API_TOKEN\") }, and so for each: the next recording"), finding.remedy)

        val listed = facts().copy(settings = SettingSnapshot(mapOf(SettingsCatalog.secretNames.name to listOf("API_TOKEN"))))
        assertContains(assertNotNull(GuessableDigests.finding(listed, exposed)).remedy.orEmpty(), "lists it already")

        val hidden = map("hidden", ValueDigests.Protection(emptyList(), "0123456789abcdef0123456789abcdef"))
        assertEquals(null, GuessableDigests.finding(facts().copy(systemProperties = listOf("db.password")), hidden))
    }
}
