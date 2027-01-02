package io.github.zeuspizza.yoriwake.gradle.tasks

import io.github.zeuspizza.yoriwake.gradle.SettingSnapshot
import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.capture.JavaAgents
import io.github.zeuspizza.yoriwake.gradle.change.StrictStart
import io.github.zeuspizza.yoriwake.gradle.change.InnerDirectories
import io.github.zeuspizza.yoriwake.gradle.bytecode.AttributeQueries
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.change.LooseSources
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.change.ReadByPath
import io.github.zeuspizza.yoriwake.gradle.facts.TaskLookups
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathFacts
import io.github.zeuspizza.yoriwake.gradle.facts.LateInputs
import io.github.zeuspizza.yoriwake.gradle.facts.classpathFacts
import io.github.zeuspizza.yoriwake.gradle.facts.dependencyHomes
import io.github.zeuspizza.yoriwake.gradle.facts.modulesOnClasspath
import io.github.zeuspizza.yoriwake.gradle.facts.earlyFiles
import io.github.zeuspizza.yoriwake.gradle.facts.storedHandedPaths
import io.github.zeuspizza.yoriwake.gradle.facts.looseSources
import io.github.zeuspizza.yoriwake.gradle.report.DoctorGaps
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.MachineDefaults
import io.github.zeuspizza.yoriwake.gradle.wiring.RuntimeNormalization
import io.github.zeuspizza.yoriwake.gradle.wiring.extraTaskInputs
import io.github.zeuspizza.yoriwake.gradle.wiring.UnstorableValues
import io.github.zeuspizza.yoriwake.gradle.wiring.jvmOptionsOf
import io.github.zeuspizza.yoriwake.gradle.wiring.pathIgnoreProbe
import io.github.zeuspizza.yoriwake.gradle.change.ForcingPaths
import io.github.zeuspizza.yoriwake.gradle.facts.DoctorBuildService
import io.github.zeuspizza.yoriwake.gradle.facts.SettingsTableService
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.CommitStamps
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.DoctorScan
import io.github.zeuspizza.yoriwake.gradle.report.SettingsTable
import io.github.zeuspizza.yoriwake.gradle.report.write
import io.github.zeuspizza.yoriwake.gradle.wiring.DeactivatedListener
import io.github.zeuspizza.yoriwake.gradle.wiring.JacocoSwap
import io.github.zeuspizza.yoriwake.gradle.wiring.HandedPaths
import io.github.zeuspizza.yoriwake.gradle.wiring.LastLook
import io.github.zeuspizza.yoriwake.gradle.wiring.ParallelismDetector
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import io.github.zeuspizza.yoriwake.gradle.wiring.StoredStart
import io.github.zeuspizza.yoriwake.gradle.wiring.TestListeners
import io.github.zeuspizza.yoriwake.gradle.wiring.untrustedActionNamed
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import org.gradle.api.tasks.options.Option
import org.gradle.api.tasks.testing.Test
import java.io.File

/**
 * `yoriwakeDoctor<Task>`: whether yoriwake can help this test task and how to set it up, without
 * running a test. It compiles what the test task compiles, so its classpath is the run's, and
 * writes nothing but `doctor.json` beside the map, its closing settings in the map root's
 * `doctor.json` and, in a trial, the count of test class files: it never decodes, dates or prunes the map.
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

    /** The project's settings as the run reads them, taken when this task is configured. */
    @get:Internal
    abstract val settingValues: Property<SettingSnapshot>

    @get:Internal("root-relative source directories, for where an untracked path sits")
    var sourceDirs: List<String> = emptyList()

    @get:Internal
    lateinit var rootDir: File

    // What the gap detectors read, built by the selecting run's own code at configuration: a task
    // action may not touch Project under the configuration cache.
    @get:Internal("the selecting run's pathIgnore declaration, plain values")
    var pathIgnore: PathIgnore.Declaration? = null

    @get:Internal
    var pathIgnoreUnread: String? = null

    @get:Internal("where source trees and scripts lie, plain values")
    var looseSources: LooseSources? = null

    /** What the test task hands its test JVM by path; absent when it could not be read. */
    @get:Internal
    abstract val handed: Property<HandedPaths>

    @get:Internal
    abstract val taskInputs: ListProperty<String>

    @get:Internal("the test task's compiled test classes, searched for the names a path is kept by")
    abstract val testClassesDirs: ConfigurableFileCollection

    @get:Internal("the command that records this task, where the project's `test` task does not")
    var ownCommand: String? = null

    @get:Internal
    var buildDirs: List<String> = emptyList()

    /** Where the classpath takes dependencies from; see `ClasspathView.dependencyHomes`. */
    @get:Internal
    var homes: Map<String, File> = emptyMap()

    /** The tasks the test task depends on that start a process of their own; absent when they could not be read. */
    @get:Internal
    abstract val outsideProcesses: ListProperty<String>

    /** The options the build gives the test JVM besides its system properties, by name, those of a variable apart. */
    @get:Internal
    abstract val jvmOptions: ListProperty<String>

    /** The directories of the build's other projects but the root, relative to the root. */
    @get:Internal
    var otherModules: List<String> = emptyList()

    /** What a task before the tests gets to read late; absent where no other module can be left out. */
    @get:Internal("read from the tasks the test task depends on, which this task does not run")
    abstract val lateInputs: Property<DoctorGaps.LateInputs>

    /** What the build's runtime classpath normalization ignores, one line each. */
    @get:Internal
    var normalizationIgnores: List<String> = emptyList()

    @get:Internal("the same normalization as its own strings, for asking it about a file")
    var normalization: RuntimeNormalization? = null

    /** How the test task starts its JVM, as configured; absent when it could not be read. */
    @get:Internal
    abstract val start: Property<StoredStart>

    /** Why this task could not read how the tests start, in the words it prints ([UnstorableValues]); absent where it could. */
    @get:Internal("a fact of the test task; the task is untracked")
    abstract val unread: Property<String>

    /** Whether the build wrapped the test task's actions by the time the task graph was ready. */
    @get:Internal
    abstract val wrappedActions: Property<Boolean>

    /** Each module's root-relative directory to its project path, and each project's build directory. */
    @get:Internal
    var moduleDirs: Map<String, String> = emptyMap()

    @get:Internal
    var moduleBuildDirs: Map<String, String> = emptyMap()

    /** What a selecting run knows the modules this task runs with from; null for a declined task. */
    @get:Internal("read from the test task and the project's classpaths; the task is untracked")
    var facts: ClasspathFacts? = null

    /** The root-relative source directories of the project's source sets but `main`: where its test classes are edited. */
    @get:Internal
    var testSourceDirs: List<String> = emptyList()

    /** Each project's root-relative resource directories by source set, for those whose source sets Gradle reports. */
    @get:Internal
    var resourceSets: Map<String, Map<String, List<String>>> = emptyMap()

    /** The directories whose untracked files are no change. */
    @get:Internal
    var buildOutput: List<String> = emptyList()

    /** The directory each of this project's source sets processes its resources into, to the source set's name. */
    @get:Internal
    var resourceOutputs: Map<String, String> = emptyMap()

    /** [TestListeners.of] the test task, whatever its settings. */
    @get:Internal("the test task's listeners, by name")
    abstract val testListeners: Property<String>

    /** The test task's first action no rule trusts, read once the task graph is ready, as a selecting run reads it. */
    @get:Internal
    abstract val untrustedAction: Property<String>

    @get:Internal
    abstract val service: Property<DoctorBuildService>

    /** The settings the project already has on, which the table of settings leaves out. */
    @get:Internal
    var settingsOn: SettingsTable.On = SettingsTable.On()

    /** Prints what each setting would change as the build ends. */
    @get:Internal
    abstract val settingsTable: Property<SettingsTableService>

    @TaskAction
    fun doctor() {
        val service = service.get()
        service.printOnce(logger, pathIgnore, settingValues.getOrElse(SettingSnapshot.DEFAULTS))
        // A declined task says why it was declined, for which it reads nothing of the test task's.
        if (scopeRefusal == null) unread.orNull?.let {
            // An earlier report is not this one's.
            File(mapDir, Doctor.DOCTOR_FILE).delete()
            logger.lifecycle("[yoriwake] ${taskPath.get()}: no report: $it")
            return
        }
        val declined = scopeRefusal != null
        val classpath = runCatching { testClasspath.files.toList() }
        // Compiled by now only where they are on the classpath this task depends on.
        val testClasses = runCatching { testClassesDirs.files }.getOrDefault(emptySet())
        val noTests = classpath.getOrDefault(emptyList()).containsAll(testClasses) && Audit.TaskFacts.noTestClasses(testClasses)
        val scan = classpath.mapCatching { DoctorScan.scan(it) }
        val parallelism = if (declined) null else ParallelismDetector.detect(
            systemProperties = parallelProperties.getOrElse(emptyMap()),
            jvmArgs = parallelJvmArgs.getOrElse(emptyList()),
            testRuntimeFiles = classpath.getOrDefault(emptyList()),
            testngParallel = testngParallel.orNull,
            testngThreadCount = testngThreadCount.orNull,
        )
        val change = service.changeSet(buildOutput)
        val forcing = if (declined || change.base == null || change.changed == null) null else runCatching {
            Doctor.forcing(rootDir, mapDir, change.changed, sourceDirs, change.base)
        }
        val started = start.orNull
        val startOptions = runCatching { started?.options() }.getOrNull().orEmpty()
        val report = Doctor.task(
            Doctor.TaskFacts(
                taskPath = taskPath.get(),
                captureTask = captureTask.get(),
                scopeRefusal = scopeRefusal,
                testJava = testJava.orNull,
                framework = framework.orNull,
                parallelism = parallelism,
                settings = settingValues.getOrElse(SettingSnapshot.DEFAULTS),
                scan = scan.getOrNull(),
                scanFailure = scan.exceptionOrNull()?.toString(),
                forcing = forcing?.getOrNull()?.first,
                trackedEdits = forcing?.getOrNull()?.second,
                forcingFailure = forcing?.exceptionOrNull()?.let { it.message ?: it.toString() }
                    ?: if (!declined && change.base != null && change.changed == null) "git could not list the changed paths" else null,
                pathIgnore = pathIgnore,
                pathIgnoreUnread = pathIgnoreUnread ?: when {
                    declined -> null
                    service.checkout && service.tracked == null -> "git could not list the tracked files"
                    !taskInputs.isPresent -> "the test task's inputs could not be read"
                    else -> null
                },
                handed = handed.orNull?.now(),
                namedInClasses = DoctorGaps.namedInClasses(classpath.getOrDefault(emptyList()), buildDirs, testClassesDirs.files, rootDir),
                looseSources = looseSources,
                trackedSources = if (declined) emptyList() else service.tracked?.sources.orEmpty(),
                unobservedJvms = DoctorGaps.unobservedJvms(classpath.getOrDefault(emptyList()), buildDirs, testClassesDirs.files),
                attributeQueries = { AttributeQueries.inClasses(testClassesDirs.files) },
                taskInputs = taskInputs.getOrElse(emptyList()),
                trackedDirs = if (declined) null else service.tracked?.dirs,
                hostEvidence = mapOf(
                    SettingsCatalog.loadedClassesStrict.closes!!.token to outsideProcesses.getOrElse(emptyList()),
                    SettingsCatalog.normalizationStrict.closes!!.token to normalizationIgnores,
                    SettingsCatalog.otherModulesStrict.closes!!.token to otherModules,
                    SettingsCatalog.javaAgentStrict.closes!!.token to JavaAgents
                        .read(startOptions) { classpath.getOrDefault(emptyList()) }.agents.map { it.toString() },
                    SettingsCatalog.wrappedActionsStrict.closes!!.token to
                        listOfNotNull("the test task's actions are wrapped".takeIf { wrappedActions.getOrElse(false) }),
                    SettingsCatalog.nestedLauncherStrict.closes!!.token to listOfNotNull(
                        DeactivatedListener.source(
                            parallelProperties.getOrElse(emptyMap()), startOptions, classpath.getOrDefault(emptyList()),
                        ),
                    ),
                    SettingsCatalog.doFirstEnvironmentStrict.closes!!.token to listOfNotNull(testListeners.orNull),
                    SettingsCatalog.jvmArgumentsStrict.closes!!.token to
                        DoctorGaps.jvmOptionsOf(jvmOptions.getOrElse(emptyList()), started?.environment()?.keys.orEmpty()),
                    SettingsCatalog.zoneAndLocaleStrict.closes!!.token to started?.let { MachineDefaults().taken(it.view(StrictStart()) { classpath.getOrDefault(emptyList()) }) }.orEmpty(),
                    SettingsCatalog.ideStateStrict.closes!!.token to if (declined) emptyList() else service.tracked?.ideFiles.orEmpty(),
                ).filterValues { it.isNotEmpty() },
                window = service.window.first,
                moduleDirs = moduleDirs,
                presentModules = facts?.let(::modulesOnClasspath).orEmpty(),
                convertedText = { service.convertedText(resourceDirs(classpath.getOrDefault(emptyList()), rootDir, moduleDirs, moduleBuildDirs, resourceSets, resourceOutputs)) },
                untrustedAction = untrustedAction.orNull,
                testSourceDirs = testSourceDirs,
                lateInputs = lateInputs.orNull,
                tasksBeforeUnread = !declined && !outsideProcesses.isPresent,
                change = change.base?.let { base -> change.changed?.let { base to it } },
                mapReads = { PathIgnore.recordedReads(mapDir) },
                runsWhateverChanged = {
                    DoctorGaps.runsWhateverChanged(mapDir, settingValues.getOrElse(SettingSnapshot.DEFAULTS)[SettingsCatalog.alwaysRun], testClassesDirs.files)
                },
                innerAliases = {
                    InnerDirectories.aliases(
                        InnerDirectories.ofClasspath(classpath.getOrDefault(emptyList()), buildDirs, rootDir, homes), rootDir,
                    )
                },
                buildOutputReads = { ReadByPath.readsNow(mapDir, buildDirs, classpath.getOrDefault(emptyList()), rootDir) },
                variableReads = { EnvironmentFingerprint.variableReads(mapDir) },
                jdkInternals = { CoverageDecoder.jdkInternalsReached(mapDir) },
                systemProperties = parallelProperties.getOrElse(emptyMap()).keys +
                    parallelJvmArgs.getOrElse(emptyList()).filter { it.startsWith("-D") }.map { it.removePrefix("-D").substringBefore('=') },
                commitStamps = service.head?.let { head ->
                    CommitStamps.Facts(
                        head,
                        parallelProperties.getOrElse(emptyMap()).toList() +
                            parallelJvmArgs.getOrElse(emptyList()).mapNotNull(CommitStamps::property),
                        classpath.getOrDefault(emptyList()), buildDirs, rootDir, homes.values,
                        normalization.takeUnless { settingValues.getOrElse(SettingSnapshot.DEFAULTS)[SettingsCatalog.normalizationStrict] }?.filters(),
                    )
                },
                noTests = noTests,
                ownCommand = ownCommand,
            ),
            mapDir,
        )
        // Written before anything is logged, as the audit does.
        Doctor.write(mapDir, service.build, report)
        service.console.lines(report).forEach { logger.lifecycle("[yoriwake] $it") }
        service.addCloses(logger, report.task, report.closes)
        service.offer(report, mapDir)
        if (!noTests) settingsTable.get().board.looked(SettingsTable.Task(taskPath.get(), mapDir, settingsOn))
    }

    /**
     * The projects whose build directory holds an entry of [classpath], and this task's own: the
     * modules the task runs with by its files, as a selecting run matches them. Empty when the
     * classpath is.
     */
    internal companion object {
        const val AGGREGATE = "yoriwakeDoctor"

        /**
         * The root-relative resource directories whose files [classpath] holds, as processed or in a
         * jar. A project in [sets] gives those of its source sets there: told by [outputs], by
         * Gradle's `resources/<source set>` layout, or by a jar, `main`'s unless it is named as test
         * fixtures. Any other project (Android, Kotlin Multiplatform) gives every `src/<name>/resources`.
         */
        internal fun resourceDirs(
            classpath: List<File>,
            rootDir: File,
            moduleDirs: Map<String, String>,
            buildDirs: Map<String, String>,
            sets: Map<String, Map<String, List<String>>>,
            outputs: Map<String, String>,
        ): List<String> = moduleDirs.flatMap { (dir, path) ->
            val buildDir = buildDirs[path] ?: return@flatMap emptyList()
            val built = classpath.filter { it.absolutePath.startsWith(buildDir + File.separator) }
            if (built.isEmpty()) return@flatMap emptyList()
            val known = sets[path] ?: return@flatMap File(rootDir, "$dir/src").listFiles().orEmpty()
                .filter { File(it, "resources").isDirectory }.map { "$dir/src/${it.name}/resources".removePrefix("/") }.sorted()
            built.mapNotNull { entry ->
                when {
                    entry.absolutePath in outputs -> outputs.getValue(entry.absolutePath)
                    entry.name.endsWith(".jar") -> if ("test-fixtures" in entry.name) "testFixtures" else "main"
                    entry.parentFile.name == "resources" -> entry.name
                    else -> null
                }
            }.distinct().flatMap { known[it].orEmpty() }
        }.filterNot { it == ".." || it.startsWith("../") }.distinct()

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
            settings: SettingValues = SettingSnapshot.DEFAULTS,
            crossProject: Boolean = true,
        ) {
            val service = DoctorBuildService.register(project, mapRoot, crossProject)
            val buildMemo = io.github.zeuspizza.yoriwake.gradle.facts.BuildMemo.of(project)
            val ofBuild = {
                // Another project's extensions may not be read under Isolated Projects.
                LateInputs(project.gradle.taskGraph, project.rootDir, if (crossProject) TaskLookups.of(project).dependencies else mutableMapOf()) {
                    io.github.zeuspizza.yoriwake.gradle.facts.projectFacts(project, buildMemo).moduleDirs
                }
            }
            val lateInputs = buildMemo?.value("${project.rootDir}:late-inputs", ofBuild) ?: ofBuild()
            val task = project.tasks.register(nameFor(testName), DoctorTask::class.java) { task ->
                task.group = "verification"
                task.description = "Reports whether yoriwake can help this test task and how to set it up, without running tests"
                task.usesService(service)
                task.service.set(service)
                val table = SettingsTableService.of(project)
                task.usesService(table)
                task.settingsTable.set(table)
                task.settingsOn = SettingsTable.On.of(settings, optimistic = settings[SettingsCatalog.mode] == SettingsCatalog.OPTIMISTIC)
                DoctorBuildService.startWithBuild(project, service)
                val test = project.tasks.named(testName, Test::class.java).get()
                val (mapDir, refusal) = outcome(test)
                task.taskPath.set(test.path)
                task.captureTask.set(test.name)
                task.mapDir = mapDir
                task.scopeRefusal = refusal
                // Where `test` only gathers other tasks (Android, Kotlin Multiplatform), it runs this one.
                if (testName != "test" && "test" in project.tasks.withType(Test::class.java).names) task.ownCommand = "./gradlew ${test.path}"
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
                val values = UnstorableValues.of(project, test, task)
                task.unread.set(values.refusal)
                task.parallelJvmArgs.set(values.reading { io.github.zeuspizza.yoriwake.gradle.wiring.JacocoSwap.jvmArgsWithoutAgent(test) })
                task.testngParallel.set(project.provider { (test.options as? org.gradle.api.tasks.testing.testng.TestNGOptions)?.parallel })
                task.testngThreadCount.set(project.provider { (test.options as? org.gradle.api.tasks.testing.testng.TestNGOptions)?.threadCount })
                // Only what the doctor reads, so it reads no setting a build without it would not.
                task.settingValues.set(SettingSnapshot.of(settings, Doctor.SETTINGS))
                if (refusal == null) {
                    val memo = io.github.zeuspizza.yoriwake.gradle.facts.BuildMemo.of(project)
                    val projectFacts = io.github.zeuspizza.yoriwake.gradle.facts.projectFacts(project, memo)
                    task.sourceDirs = ForcingPaths.sourceDirs(project.rootDir, projectFacts.allSourceDirs)
                    task.buildOutput = projectFacts.buildOutput
                    runCatching {
                        pathIgnoreProbe(
                            project, settings[SettingsCatalog.pathIgnore], settings[SettingsCatalog.pathIgnoreDefaults],
                            task.sourceDirs, memo,
                        )
                    }.onSuccess { task.pathIgnore = it }.onFailure { task.pathIgnoreUnread = it.message ?: it.toString() }
                    task.looseSources = runCatching { looseSources(project, settings[SettingsCatalog.notReadByTests], memo) }.getOrNull()
                    task.handed.set(values.reading { runCatching { storedHandedPaths(project, test, projectFacts.moduleDirs) }.getOrNull() })
                    val root = project.rootDir
                    task.taskInputs.set(values.reading {
                        earlyFiles(test.inputs.files, now = true)?.let { inputs ->
                            earlyFiles(test.classpath + test.testClassesDirs, now = true)?.let { owned -> extraTaskInputs(root, inputs.files, owned.files) }
                        }
                    })
                    task.testClassesDirs.from(test.testClassesDirs)
                    task.jvmOptions.set(values.reading { runCatching { jvmOptionsOf(test) }.getOrNull() })
                    task.normalizationIgnores = normalizationIgnores(project)
                    task.normalization = declaredNormalization(project)
                    task.start.set(values.reading {
                        runCatching {
                            StoredStart.of(
                                project, test,
                                JacocoSwap.allJvmArgsWithoutAgent(test) {
                                    (project as org.gradle.api.internal.project.ProjectInternal).services
                                        .get(org.gradle.process.internal.JavaForkOptionsFactory::class.java)
                                },
                            )
                        }.getOrNull()
                    })
                    task.otherModules = projectFacts.moduleDirs.filter { (dir, path) -> dir.isNotEmpty() && path != project.path }.keys.sorted()
                    val looks = task.otherModules.isNotEmpty() && !settings[SettingsCatalog.otherModulesStrict]
                    val late = lateInputs.Of(test, looks)
                    // Asked while Gradle fills the graph, and answered with no task: this one waits for none of them.
                    task.shouldRunAfter(java.util.concurrent.Callable { late.configure(); emptyList<Any>() })
                    if (looks) task.lateInputs.set(project.provider { late.found ?: DoctorGaps.LateInputs(unread = "the task graph was not ready") })
                    task.outsideProcesses.set(project.provider { late.tasks?.let { outsideProcessTasks(test, it) } })
                    task.buildDirs = projectFacts.buildDirs.values.toList()
                    task.homes = dependencyHomes(project)
                    task.moduleDirs = projectFacts.moduleDirs
                    task.moduleBuildDirs = projectFacts.buildDirs
                    task.facts = classpathFacts(project, test, changedPaths = null, reading = values)
                    task.testSourceDirs = project.extensions.findByType(org.gradle.api.tasks.SourceSetContainer::class.java)
                        ?.filter { it.name != org.gradle.api.tasks.SourceSet.MAIN_SOURCE_SET_NAME }
                        ?.flatMap { it.allSource.srcDirs }
                        ?.let { ForcingPaths.sourceDirs(project.rootDir, it) }
                        .orEmpty()
                    task.resourceSets = projectFacts.sourceSets.mapNotNull { (dir, sets) ->
                        projectFacts.moduleDirs[dir]?.let { path -> path to sets.associate { it.name to it.resourceDirs } }
                    }.toMap()
                    task.resourceOutputs = project.extensions.findByType(org.gradle.api.tasks.SourceSetContainer::class.java)
                        ?.mapNotNull { set -> set.output.resourcesDir?.let { it.absolutePath to set.name } }
                        ?.toMap().orEmpty()
                    task.wrappedActions.set(project.provider { runCatching { LastLook.isWrapped(LastLook.actionNames(test)) }.getOrNull() })
                    // Read where the run reads it: once every plugin and afterEvaluate added its actions.
                    task.untrustedAction.set(project.provider {
                        val jacoco = test.extensions.findByName("jacoco") as? org.gradle.testing.jacoco.plugins.JacocoTaskExtension
                        runCatching {
                            untrustedActionNamed(test, jacoco?.isEnabled == true, project.rootDir, settings[SettingsCatalog.doFirstEnvironmentStrict])
                        }.getOrNull()
                    })
                    task.testListeners.set(project.provider { TestListeners.of(test).takeUnless { it == TestListeners.UNREAD } })
                }
            }
            val aggregate = if (AGGREGATE in project.tasks.names) project.tasks.named(AGGREGATE)
            else project.tasks.register(AGGREGATE, DoctorAggregateTask::class.java) {
                it.group = "verification"
                it.description = "Reports whether yoriwake can help each test task of this project and how to set it up, " +
                    "and what a replay of its history recommends; runs no tests without --replay"
                it.usesService(service)
                it.service.set(service)
                val table = SettingsTableService.of(project)
                it.usesService(table)
                it.settingsTable.set(table)
            }
            aggregate.configure { it.dependsOn(task) }
        }
    }
}

/**
 * `yoriwakeDoctor`: every `yoriwakeDoctor<Task>` of the project, then the build's replay section,
 * once per build. With `--replay` it first runs the replay of the last commits through the replay's
 * own engine, as `yoriwakeReplay --per-setting` does.
 */
@UntrackedTask(because = "it reads the replay's table, which changes between runs")
internal abstract class DoctorAggregateTask : DefaultTask() {

    @get:Internal
    @get:Option(option = "replay", description = "Also replays the last commits and recommends the settings measured there")
    abstract val replay: Property<Boolean>

    @get:Internal
    @get:Option(option = "commits", description = "With --replay, how many of the last commits to replay (default 10, at most 200)")
    abstract val commits: Property<String>

    @get:Internal
    @get:Option(option = "yes", description = "With --replay, goes on past the replay's first full run even when its estimate is over two hours")
    abstract val yes: Property<Boolean>

    @get:Internal
    @get:Option(option = "resume", description = "With --replay, continues a replay that stopped, under the same conditions")
    abstract val resume: Property<Boolean>

    @get:Internal
    @get:Option(
        option = "gap-history",
        description = "Also says, for each setting that closes a gap, how often its case came up in recent commits and what closing it costs",
    )
    abstract val gapHistory: Property<Boolean>

    @get:Internal
    abstract val service: Property<DoctorBuildService>

    /** Prints what each setting would change as the build ends, unless a replay measured it. */
    @get:Internal
    abstract val settingsTable: Property<SettingsTableService>

    @TaskAction
    fun doctor() {
        service.get().replayOnce(
            logger, replay.getOrElse(false), commits.orNull, yes.getOrElse(false), resume.getOrElse(false),
            gapHistory.getOrElse(false),
        )
        settingsTable.get().board.aggregated(service.get().measured)
    }
}

/**
 * Those of [before], the tasks [test] depends on, that start a process of their own, which may load the build's classes
 * where no test JVM does: an `Exec` or `JavaExec` task, Spring Boot's `bootRun`, a Jib, Docker or
 * Compose task.
 */
internal fun outsideProcessTasks(test: Test, before: Set<org.gradle.api.Task>): List<String> =
    // Every one, however far behind: a server is often started by a task a dependency of the test task needs.
    before.filter { task ->
        task is org.gradle.api.tasks.AbstractExecTask<*> || task is org.gradle.api.tasks.JavaExec ||
            task.name == "bootRun" || task.name.startsWith("jib") || task.name == "composeUp" ||
            generateSequence<Class<*>>(task.javaClass) { it.superclass }.any { "Docker" in it.simpleName || "Compose" in it.simpleName }
    }.map { "${test.path} depends on ${it.path}, which starts a process of its own" }.sorted()

private fun declaredNormalization(project: Project): RuntimeNormalization? =
    (RuntimeNormalization.read(project) as? RuntimeNormalization.Read.Declared)?.normalization

/** What [project]'s runtime classpath normalization ignores, as far as it is declared by now, one line each. */
internal fun normalizationIgnores(project: Project): List<String> =
    declaredNormalization(project)?.let { declared ->
        declared.resources.map { "the build's runtime classpath normalization ignores $it" } +
            declared.attributes.map { "the build's runtime classpath normalization ignores the manifest attribute $it" }
    }.orEmpty()
