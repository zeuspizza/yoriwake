package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.IsolatedCaptureForks
import io.github.zeuspizza.yoriwake.gradle.Settings
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.IsolatedPick
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import io.github.zeuspizza.yoriwake.gradle.tasks.DecodeTask
import java.io.File
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSetFile
import io.github.zeuspizza.yoriwake.gradle.change.BuildsAtOnce
import org.gradle.api.Project
import org.gradle.api.provider.Property
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestResult
import org.gradle.api.tasks.testing.junit.JUnitOptions
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions
import org.gradle.api.tasks.testing.testng.TestNGOptions
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension

/**
 * `<task>YoriwakeIsolated`: on a recording run under `-Pyoriwake.isolatedCaptureBudget` whose test
 * task cannot run the picked classes itself ([runWithin]), runs the test classes the budget picked,
 * which the test task left out, each in a JVM of its own, with the test task's classpath, framework,
 * JVM arguments and environment, into the same records. Runs only when the test task recorded and
 * left something to it; the decode runs after it, so one decode writes
 * one map. When it does not run, the picked classes' tests are missing from the map, and a test not
 * in the map runs.
 */
internal object IsolatedCompanion {

    private const val SUFFIX = "YoriwakeIsolated"

    fun nameFor(testName: String) = testName + SUFFIX

    /** The path of the test task whose map the task at [path] records into: its own but for a companion. */
    fun sourceOf(path: String) = path.removeSuffix(SUFFIX)

    /**
     * There from when [testTask] leaves classes to its companion until the companion has run them.
     * Among the task's own temporary files, so that it goes with the outputs it speaks for and no other
     * machine's map brings one. By its path: asking the task for the directory makes it, for every test
     * task a build configures.
     */
    fun leftToRun(testTask: Test): File =
        testTask.project.layout.buildDirectory.file("tmp/${testTask.name}/yoriwake-left-to-run").get().asFile

    /** For the functional suites: the companion runs the picked classes on every version of Gradle. */
    private const val ALWAYS_PROPERTY = "yoriwake.internal.isolatedTask"

    /**
     * Has [test], which is about to execute, run [pick]'s classes itself, each in a JVM of its own and
     * [atOnce] at a time, and keeps in [pending] how long they took. Returns null, or why it cannot, and
     * then the companion has to.
     */
    fun runWithin(test: Test, pick: IsolatedPick.Stamp, pending: File, atOnce: Int): String? {
        if (System.getProperty(ALWAYS_PROPERTY).toBoolean()) return "$ALWAYS_PROPERTY is set"
        val within = pick.copy(inTestTask = true)
        runCatching { writeAtomically(pending, within.encode()) }.onFailure { return "$pending could not be written ($it)" }
        val classFiles = pick.classes.keys.flatMapTo(HashSet()) { IsolatedPick.scanPatterns(it, pick.nested) }
        return TwoRounds.installPicked(test, classFiles, atOnce) { seconds ->
            // What a JVM start costs here, for the next pick to plan with; or that nothing ran alone, for
            // the next one to start from scratch.
            val ran = if (seconds == null) within.copy(classes = emptyMap(), candidateClasses = null) else IsolatedPick.measured(within, seconds, atOnce)
            runCatching { writeAtomically(pending, ran.encode()) }
        }
    }

    /** Registers the companion of [testName]; [mapDir] answers null for a task the plugin declined. */
    fun register(project: Project, testName: String, forks: IsolatedCaptureForks?, mapDir: (Test) -> File?) {
        val name = nameFor(testName)
        project.tasks.register(name, Test::class.java) { task ->
            task.description = "Runs the test classes -P${Settings.ISOLATED_CAPTURE_BUDGET} picked from $testName, each in its own JVM."
            val source = project.tasks.named(testName, Test::class.java).get()
            val map = mapDir(source)
            if (map == null) {
                task.enabled = false
                return@register
            }
            task.testClassesDirs = source.testClassesDirs
            task.classpath = source.classpath
            when (val options = source.options) {
                is JUnitPlatformOptions -> task.useJUnitPlatform { it.copyFrom(options) }
                is JUnitOptions -> task.useJUnit { it.copyFrom(options) }
                is TestNGOptions -> task.useTestNG { it.copyFrom(options) }
            }
            task.filter.setIncludePatterns(*source.filter.includePatterns.toTypedArray())
            task.filter.setExcludePatterns(*source.filter.excludePatterns.toTypedArray())
            task.filter.isFailOnNoMatchingTests = false
            task.setExcludes(source.excludes)
            task.ignoreFailures = source.ignoreFailures
            task.failFast = source.failFast
            copyUnlessFixed(task, "timeout", task.timeout, source.timeout) { it }
            task.workingDir = source.workingDir
            copyUnlessFixed(task, "javaLauncher", task.javaLauncher, source.javaLauncher) { it.metadata.installationPath.asFile }
            // The test task's own arguments carry its assertion switch.
            task.enableAssertions = false
            task.forkEvery = 1
            allowAnEmptyRun(task)
            // Its inputs do not name what it runs, which the test task decides as it executes.
            task.outputs.upToDateWhen { false }
            task.outputs.doNotCacheIf("it runs what the test task picked as it executed") { true }

            val arguments = IsolatedArguments.of(project)
            task.usesService(arguments)
            val environment = IsolatedEnvironment.of(project)
            task.usesService(environment)
            // Closed before, the test task's run would be over, and the picked classes would run nowhere.
            task.usesService(RunningTasks.of(project))
            val left = leftToRun(source)
            // Set, not added to, and enabled again: a build that switches off every test task but its own
            // would leave the picked classes to a task that never runs, and pass without them.
            task.enabled = true
            task.setOnlyIf("the test task recorded and the budget picked test classes") {
                ChangeSetFile.isolatedPick(map).isFile && arguments.get().has(map) && BuildsAtOnce.began(map)
            }
            val running = isolatedRunMarker(CoverageDecoder.recordsDir(map))
            val ofNoTest = failureOfNoTestMarker(CoverageDecoder.recordsDir(map))
            task.doFirst(YORIWAKE_ACTION) {
                runCatching { running.parentFile.mkdirs(); running.writeText("pending") }
                BuildsAtOnce.goesOn(map)
                val pending = ChangeSetFile.isolatedPick(map)
                val pick = IsolatedPick.Stamp.read(pending) ?: throw IllegalStateException("$pending cannot be read")
                // Set, not added to: a build that configures every test task gave it its includes too.
                task.setIncludes(pick.classes.keys.flatMap { IsolatedPick.scanPatterns(it, pick.nested) })
                // The test task's arguments as its JVMs started: its system properties, the agent and
                // JaCoCo's; a debugger agent was left out of them.
                task.jvmArgs(arguments.get().take(map) ?: throw IllegalStateException("${task.path} was handed no JVM arguments"))
                task.environment = environment.get().take(map) ?: throw IllegalStateException("${task.path} was handed no environment")
                task.maxParallelForks = minOf(forks?.resolve() ?: IsolatedPick.DEFAULT_FORKS, Runtime.getRuntime().availableProcessors())
                val parallel = task.maxParallelForks
                task.addTestListener(object : TestListener {
                    override fun beforeSuite(suite: TestDescriptor) {}
                    override fun afterSuite(suite: TestDescriptor, result: TestResult) {
                        markFailureOfNoTest(suite, result, ofNoTest)
                        if (suite.parent != null) return
                        BuildsAtOnce.ended(map, passed = result.resultType != TestResult.ResultType.FAILURE)
                        // What a JVM start costs here, for the next pick to plan with.
                        val wall = (result.endTime - result.startTime) / 1000.0
                        runCatching { writeAtomically(pending, IsolatedPick.measured(pick, wall, parallel).encode()) }
                    }
                    override fun beforeTest(testDescriptor: TestDescriptor) {}
                    override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {}
                })
                task.logger.lifecycle(
                    "[yoriwake] ${task.path}: recording ${pick.classes.size} test classes, each in its own JVM, " +
                        "up to $parallel at a time"
                )
            }
            // Skipped when the task failed, as the test task's own is.
            task.doLast(YORIWAKE_ACTION) { running.delete() }
            // Reached only when the tests passed, or the build ignores their failures.
            task.doLast(YORIWAKE_ACTION) { left.delete() }
        }
        // After Gradle's JaCoCo plugin has given it an agent of its own: the test task's arguments
        // already carry one.
        project.tasks.withType(Test::class.java).configureEach { task ->
            if (task.name == name) (task.extensions.findByName("jacoco") as? JacocoTaskExtension)?.isEnabled = false
        }
        project.tasks.named(testName).configure { it.finalizedBy(name) }
        project.tasks.named(DecodeTask.nameFor(testName)).configure { it.mustRunAfter(name) }
    }

    /**
     * Gives [task] the test task's value of [property], unless the build already fixed the
     * companion's, as one that reads every test task's launcher while configuring it does: then the
     * value it fixed must be the test task's, compared by [identity].
     */
    private fun <T : Any> copyUnlessFixed(
        task: Test,
        property: String,
        target: Property<T>,
        source: Property<T>,
        identity: (T) -> Any,
    ) {
        try {
            target.set(source)
        } catch (alreadyFixed: IllegalStateException) {
            val fixed = target.orNull?.let(identity)
            val wanted = source.orNull?.let(identity)
            if (fixed != wanted) {
                throw IllegalStateException(
                    "${task.path}: the build fixed its $property to ${fixed ?: "none"} before yoriwake could give it the test task's, " +
                        "${wanted ?: "none"}; configure the two alike, or record without -P${Settings.ISOLATED_CAPTURE_BUDGET}",
                    alreadyFixed,
                )
            }
        }
    }
}
