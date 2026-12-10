package io.github.zeuspizza.yoriwake.gradle.tasks

import io.github.zeuspizza.yoriwake.gradle.change.ForcingPaths
import io.github.zeuspizza.yoriwake.gradle.facts.DoctorBuildService
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.DoctorScan
import io.github.zeuspizza.yoriwake.gradle.report.lines
import io.github.zeuspizza.yoriwake.gradle.report.write
import io.github.zeuspizza.yoriwake.gradle.wiring.ParallelismDetector
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import org.gradle.api.tasks.testing.Test
import java.io.File

/**
 * `yoriwakeDoctor<Task>`: whether yoriwake can help this test task and how to set it up, without
 * running a test. It compiles what the test task compiles, so its classpath is the run's, and
 * writes nothing but `doctor.json` beside the map: it never decodes, dates or prunes the map.
 */
@UntrackedTask(because = "it reads git, the map and the test classpath, which change between runs")
internal abstract class DoctorTask : DefaultTask() {

    @get:Internal
    abstract val taskPath: Property<String>

    @get:Internal
    abstract val captureTask: Property<String>

    @get:Internal("read through the doctor's own readers, never written but for doctor.json")
    lateinit var mapDir: File

    @get:Internal("the decline itself, reported as a blocker")
    var scopeRefusal: ScopeOutcome.NotApplied? = null

    @get:Internal("the test runtime classpath, built by the tasks the test task depends on")
    abstract val testClasspath: ConfigurableFileCollection

    @get:Internal
    abstract val testJava: Property<Int>

    @get:Internal
    abstract val framework: Property<String>

    // What the run's parallelism check reads besides the classpath, resolved when the entry stores;
    // the classpath's `junit-platform.properties` is read in the action, after the resources are processed.
    @get:Internal
    abstract val parallelProperties: MapProperty<String, String>

    @get:Internal
    abstract val parallelJvmArgs: ListProperty<String>

    @get:Internal
    abstract val testngParallel: Property<String>

    @get:Internal
    abstract val testngThreadCount: Property<Int>

    @get:Internal
    abstract val recordSequentially: Property<Boolean>

    @get:Internal
    abstract val narrowPlainRunners: Property<Boolean>

    @get:Internal
    abstract val narrowDependencies: Property<Boolean>

    @get:Internal
    abstract val narrowLineOnlyChanges: Property<Boolean>

    @get:Internal("root-relative source directories, for where an untracked path sits")
    var sourceDirs: List<String> = emptyList()

    @get:Internal
    lateinit var rootDir: File

    @get:Internal
    abstract val service: Property<DoctorBuildService>

    @TaskAction
    fun doctor() {
        val service = service.get()
        service.printOnce(logger)
        val declined = scopeRefusal != null
        val classpath = runCatching { testClasspath.files.toList() }
        val scan = classpath.mapCatching { DoctorScan.scan(it) }
        val parallelism = if (declined) null else ParallelismDetector.detect(
            systemProperties = parallelProperties.getOrElse(emptyMap()),
            jvmArgs = parallelJvmArgs.getOrElse(emptyList()),
            testRuntimeFiles = classpath.getOrDefault(emptyList()),
            testngParallel = testngParallel.orNull,
            testngThreadCount = testngThreadCount.orNull,
        )
        val change = service.changeSet
        val forcing = if (declined || change.base == null || change.changed == null) null else runCatching {
            // Sources compile to classes the map knows; the rest is what can force a run.
            val (sources, rest) = change.changed.partition { it.substringAfterLast('.') in SOURCE_EXTENSIONS }
            val classified = ForcingPaths.classify(rootDir, mapDir, rest, sourceDirs, change.base)
            // classify answers NONE when it fails, and `untold` when git cannot list the tracked
            // tree: either way these paths are unknown, never edits that force nothing.
            check(!classified.untold && (rest.isEmpty() || classified.origins.isNotEmpty() || classified.unnamed > 0)) {
                "git could not tell tracked from untracked for ${rest.size} changed paths"
            }
            classified to classified.unnamed + sources.size
        }
        val report = Doctor.task(
            Doctor.TaskFacts(
                taskPath = taskPath.get(),
                captureTask = captureTask.get(),
                scopeRefusal = scopeRefusal,
                testJava = testJava.orNull,
                framework = framework.orNull,
                parallelism = parallelism,
                recordSequentially = recordSequentially.getOrElse(false),
                narrowPlainRunners = narrowPlainRunners.getOrElse(false),
                narrowDependencies = narrowDependencies.getOrElse(false),
                narrowLineOnlyChanges = narrowLineOnlyChanges.getOrElse(false),
                scan = scan.getOrNull(),
                scanFailure = scan.exceptionOrNull()?.toString(),
                forcing = forcing?.getOrNull()?.first?.let(::withoutTracked),
                trackedEdits = forcing?.getOrNull()?.second,
                forcingFailure = forcing?.exceptionOrNull()?.let { it.message ?: it.toString() }
                    ?: if (!declined && change.base != null && change.changed == null) "git could not list the changed paths" else null,
            ),
            mapDir,
        )
        // Written before anything is logged, as the audit does.
        Doctor.write(mapDir, service.build, report)
        Doctor.lines(report).forEach { logger.lifecycle("[yoriwake] $it") }
    }

    /** The classification without its tracked paths, which the doctor counts as edits, not as forcing. */
    private fun withoutTracked(c: ForcingPaths.Classified) = ForcingPaths.Classified(
        c.origins, c.moves, c.sourceDirOf, 0, c.names, untold = false,
        holdingSources = c.holdingSources, underSources = c.underSources,
    )

    internal companion object {
        const val AGGREGATE = "yoriwakeDoctor"

        private val SOURCE_EXTENSIONS = setOf("java", "kt", "groovy", "scala")

        fun nameFor(testName: String) = "$AGGREGATE${testName.replaceFirstChar(Char::uppercase)}"

        /**
         * Registers the doctor beside [testName], wherever its audit is registered, declined tasks
         * included, and the project's `yoriwakeDoctor` that runs every one. Configured only when
         * asked for; [outcome] then realises the `Test` task and answers its map directory and the
         * plugin's decline or null.
         */
        fun register(
            project: Project,
            testName: String,
            mapRoot: File,
            outcome: (Test) -> Pair<File, ScopeOutcome.NotApplied?>,
            recordSequentially: Boolean = false,
            narrowPlainRunners: Boolean = false,
            narrowDependencies: Boolean = false,
            narrowLineOnlyChanges: Boolean = false,
        ) {
            val service = DoctorBuildService.register(project, mapRoot)
            val task = project.tasks.register(nameFor(testName), DoctorTask::class.java) { task ->
                task.group = "verification"
                task.description = "Reports whether yoriwake can help this test task and how to set it up, without running tests"
                task.usesService(service)
                task.service.set(service)
                val test = project.tasks.named(testName, Test::class.java).get()
                val (mapDir, refusal) = outcome(test)
                task.taskPath.set(test.path)
                task.captureTask.set(test.name)
                task.mapDir = mapDir
                task.scopeRefusal = refusal
                task.rootDir = project.rootDir
                // What the test task compiles, so the classpath scan reads what the run will run on.
                task.testClasspath.from(test.classpath)
                task.dependsOn(test.classpath)
                task.testJava.set(project.provider { runCatching { test.javaLauncher.get().metadata.languageVersion.asInt() }.getOrNull() })
                task.framework.set(project.provider {
                    when (test.options) {
                        is org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions -> Audit.TaskFacts.PLATFORM
                        is org.gradle.api.tasks.testing.junit.JUnitOptions -> Audit.TaskFacts.JUNIT4
                        is org.gradle.api.tasks.testing.testng.TestNGOptions -> "TestNG"
                        else -> test.options.javaClass.simpleName
                    }
                })
                task.parallelProperties.set(project.provider {
                    test.systemProperties.mapNotNull { (key, value) -> value?.let { key to it.toString() } }.toMap()
                })
                task.parallelJvmArgs.set(project.provider { test.allJvmArgs })
                task.testngParallel.set(project.provider { (test.options as? org.gradle.api.tasks.testing.testng.TestNGOptions)?.parallel })
                task.testngThreadCount.set(project.provider { (test.options as? org.gradle.api.tasks.testing.testng.TestNGOptions)?.threadCount })
                task.recordSequentially.set(recordSequentially)
                task.narrowPlainRunners.set(narrowPlainRunners)
                task.narrowDependencies.set(narrowDependencies)
                task.narrowLineOnlyChanges.set(narrowLineOnlyChanges)
                if (refusal == null) {
                    task.sourceDirs = ForcingPaths.sourceDirs(
                        project.rootDir, io.github.zeuspizza.yoriwake.gradle.facts.projectFacts(
                            project, io.github.zeuspizza.yoriwake.gradle.facts.BuildMemo.of(project),
                        ).allSourceDirs,
                    )
                }
            }
            val aggregate = if (AGGREGATE in project.tasks.names) project.tasks.named(AGGREGATE)
            else project.tasks.register(AGGREGATE) {
                it.group = "verification"
                it.description = "Reports whether yoriwake can help each test task of this project and how to set it up, without running tests"
            }
            aggregate.configure { it.dependsOn(task) }
        }
    }
}
