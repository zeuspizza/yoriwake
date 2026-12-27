package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.facts.SettingsTableService
import io.github.zeuspizza.yoriwake.gradle.Settings
import io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin
import io.github.zeuspizza.yoriwake.gradle.refuseTrialBesideSelection
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import io.github.zeuspizza.yoriwake.gradle.facts.TrialPreconditions
import io.github.zeuspizza.yoriwake.gradle.report.TrialReport
import io.github.zeuspizza.yoriwake.gradle.tasks.DecodeTask
import io.github.zeuspizza.yoriwake.gradle.tasks.DoctorTask
import io.github.zeuspizza.yoriwake.gradle.tasks.TrialReportTask
import org.gradle.api.GradleException
import org.gradle.api.InvalidUserDataException
import org.gradle.api.Project
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestResult
import java.io.File

/**
 * Trial mode (`-Pyoriwake.trial`, through the init script): every test task runs in full and
 * records, is never up to date or taken from the build cache, and ends in its doctor and the
 * root's verdict even when its tests fail.
 */
internal object TrialWiring {

    const val TRIAL_TASK = "yoriwakeTrial"

    /** Set on the build by the init script, so a trial asked for without it fails with why. */
    const val REGISTERED = "yoriwake.trialRegistered"

    /**
     * The first nested build's baseline, set on the root build's Gradle: a nested build is built
     * before the root build's own baseline, so what it writes there is only seen against this one.
     */
    private const val EARLIEST_BASELINE = "yoriwake.trialEarliestBaseline"

    /** Wires one test task of a project the plugin is applied to. */
    fun wire(project: Project, testName: String, settings: Settings) {
        if (!project.gradle.extensions.extraProperties.has(REGISTERED)) {
            throw InvalidUserDataException(
                "[yoriwake] -P${Settings.TRIAL} runs through the init script, which registers the trial's " +
                    "tasks: ./gradlew -I yoriwake.init.gradle.kts --continue " +
                    "--project-cache-dir <outside the tree> -P${Settings.TRIAL} $TRIAL_TASK"
            )
        }
        refuseTrialBesideSelection(settings)
        val report = ":${TrialReportTask.NAME}"
        val doctor = DoctorTask.nameFor(testName)
        val decode = DecodeTask.nameFor(testName)
        project.tasks.named(testName, Test::class.java).configure { test ->
            test.doNotTrackState("a trial's evidence must be this run's, so its test tasks always run")
            test.finalizedBy(doctor, report)
            val runFile = File(MapLocation.forTask(project.mapsHome(), test.path), TrialReport.RUN_FILE)
            // Each test's own result, which a filtered run leaves nowhere else: the map keeps a failure it
            // saw before. A replay reads it to tell whether a re-run passed.
            val testsFile = File(runFile.parentFile, TrialReport.TESTS_FILE)
            test.doFirst(YORIWAKE_ACTION) {
                runFile.delete()
                testsFile.delete()
            }
            test.addTestListener(object : TestListener {
                override fun beforeSuite(suite: TestDescriptor) {}
                override fun afterSuite(suite: TestDescriptor, result: TestResult) {
                    if (suite.parent != null) return
                    runCatching {
                        runFile.parentFile.mkdirs()
                        writeAtomically(runFile, "tests=${result.testCount}\nfailures=${result.failedTestCount}\n")
                    }
                }
                override fun beforeTest(testDescriptor: TestDescriptor) {}
                override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {
                    val className = testDescriptor.className ?: return
                    runCatching {
                        testsFile.parentFile.mkdirs()
                        testsFile.appendText("${result.resultType}\t$className\t${testDescriptor.name.replace('\t', ' ').replace('\n', ' ')}\n")
                    }
                }
            })
        }
        val testPath = if (project.path == ":") ":$testName" else "${project.path}:$testName"
        val classDirs = project.files(project.tasks.named(testName, Test::class.java).map { it.testClassesDirs })
        val cacheDir = project.mapsHome()
        project.tasks.named(doctor).configure { task ->
            // The doctor compiles what the test task compiles but does not run it; it reads the map
            // this run's decode wrote, so it waits for both.
            task.mustRunAfter(testName)
            task.mustRunAfter(project.tasks.matching { it.name == decode })
            task.finalizedBy(report)
            // Tells a task with no test classes, which Gradle skips, from one that never ran.
            val classesFile = File(MapLocation.forTask(cacheDir, testPath), TrialReport.CLASSES_FILE)
            task.doLast(YORIWAKE_ACTION) {
                val count = classDirs.asFileTree.matching { it.include("**/*.class") }.files.size
                classesFile.parentFile.mkdirs()
                writeAtomically(classesFile, "$count\n")
            }
        }
    }

    /**
     * Registers `yoriwakeTrial` and its report on the root project. [seen] answers every test task
     * path the init script saw, with whether the plugin was applied to its project, once every
     * project is configured; [buildDirs] each project's build directory.
     *
     * In a nested build (an included build, buildSrc) it only checks that the directories Gradle
     * writes there are outside the tree or ignored: the trial is the root build's, and Gradle gives
     * a nested build its own project cache whatever `--project-cache-dir` says.
     */
    fun registerRoot(root: Project, seen: () -> Map<String, Boolean>, buildDirs: () -> List<String>) {
        root.gradle.extensions.extraProperties.set(REGISTERED, true)
        val start = root.gradle.startParameter
        if (YoriwakePlugin.isConfiguredOnDemand(root)) {
            if (root.gradle.parent == null) registerDeclined(root, "[yoriwake] The trial cannot run here: ${YoriwakePlugin.ON_DEMAND}.")
            return
        }
        if (root.gradle.parent != null) {
            val nested = root.providers.of(TrialPreconditions::class.java) { spec ->
                spec.parameters.rootDir.set(root.rootDir.absolutePath)
                spec.parameters.projectCacheDir.set((start.projectCacheDir ?: File(root.rootDir, ".gradle")).absolutePath)
                spec.parameters.buildDirs.set(root.provider { buildDirs() })
                spec.parameters.nested.set(true)
            }
            root.gradle.projectsEvaluated {
                val answer = nested.get()
                (TrialPreconditions.parse(answer) as? TrialPreconditions.Answer.Refused)?.let {
                    throw GradleException("[yoriwake] The trial cannot run here: ${it.reason}")
                }
                val extras = generateSequence(root.gradle) { it.parent }.last().extensions.extraProperties
                if (!extras.has(EARLIEST_BASELINE)) extras.set(EARLIEST_BASELINE, answer)
            }
            return
        }
        val preconditions = root.providers.of(TrialPreconditions::class.java) { spec ->
            spec.parameters.rootDir.set(root.rootDir.absolutePath)
            start.projectCacheDir?.let { spec.parameters.projectCacheDir.set(it.absolutePath) }
            spec.parameters.buildDirs.set(root.provider { buildDirs() })
            spec.parameters.command.set(
                (listOf("./gradlew") + start.initScripts.flatMap { listOf("-I", it.path) } +
                    listOf("--continue", "-P${Settings.TRIAL}", TRIAL_TASK)).joinToString(" ")
            )
        }
        var baseline: String? = null
        root.gradle.projectsEvaluated {
            val answer = preconditions.get()
            (TrialPreconditions.parse(answer) as? TrialPreconditions.Answer.Refused)?.let {
                throw GradleException("[yoriwake] The trial cannot run here: ${it.reason}")
            }
            val own = TrialPreconditions.parse(answer) as TrialPreconditions.Answer.Baseline
            val extras = root.gradle.extensions.extraProperties
            val earliest = (if (extras.has(EARLIEST_BASELINE)) extras.get(EARLIEST_BASELINE) as String else null)
                ?.takeIf { (TrialPreconditions.parse(it) as TrialPreconditions.Answer.Baseline).top == own.top }
            baseline = earliest ?: answer
        }
        val report = root.tasks.register(TrialReportTask.NAME, TrialReportTask::class.java) { task ->
            task.group = "verification"
            task.description = "Reports, per test task, whether this trial recorded coverage, and fails when none did"
            val table = SettingsTableService.of(root)
            task.usesService(table)
            task.settingsTable.set(table)
            task.tasksSeen.set(root.provider { seen() })
            task.cacheDir.set(root.mapsHome().absolutePath)
            task.baseline.set(root.provider { baseline })
            task.outputDir.set(root.layout.buildDirectory.dir("yoriwake-trial").map { it.asFile.absolutePath })
        }
        root.tasks.register(TRIAL_TASK) { task ->
            task.group = "verification"
            task.description = "Runs every test task in full with yoriwake recording, then reports whether it recorded"
            task.dependsOn(root.provider {
                seen().filterValues { it }.keys.flatMap { path ->
                    val project = path.substringBeforeLast(':')
                    listOf(path, "$project:${DoctorTask.nameFor(path.substringAfterLast(':'))}")
                }
            })
            task.dependsOn(report)
        }
    }

    /** Where the plugin declines the whole build, the trial fails saying why. */
    fun registerDeclined(root: Project, reason: String) {
        root.tasks.register(TRIAL_TASK) { task ->
            task.group = "verification"
            task.description = "Fails: the trial cannot run in this build"
            task.doFirst { throw GradleException(reason) }
        }
    }
}
