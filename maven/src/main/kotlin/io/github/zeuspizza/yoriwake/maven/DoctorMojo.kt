package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.SettingSnapshot
import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.MachineDefaults
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.bytecode.AttributeQueries
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.ForcingPaths
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.change.InnerDirectories
import io.github.zeuspizza.yoriwake.gradle.change.ReadByPath
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.facts.modulesOnClasspath
import io.github.zeuspizza.yoriwake.gradle.report.CommitStamps
import io.github.zeuspizza.yoriwake.gradle.report.CommitWindow
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.DoctorConsole
import io.github.zeuspizza.yoriwake.gradle.report.DoctorFeatures
import io.github.zeuspizza.yoriwake.gradle.report.DoctorGaps
import io.github.zeuspizza.yoriwake.gradle.report.DoctorHistory
import io.github.zeuspizza.yoriwake.gradle.report.DoctorReplay
import io.github.zeuspizza.yoriwake.gradle.report.DoctorScan
import io.github.zeuspizza.yoriwake.gradle.report.NO_SETTINGS_TABLE
import io.github.zeuspizza.yoriwake.gradle.report.SettingsTable
import io.github.zeuspizza.yoriwake.gradle.report.TrialReport
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import io.github.zeuspizza.yoriwake.gradle.report.addTo
import io.github.zeuspizza.yoriwake.gradle.report.lines
import io.github.zeuspizza.yoriwake.gradle.wiring.McpJar
import io.github.zeuspizza.yoriwake.gradle.report.buildLines
import io.github.zeuspizza.yoriwake.gradle.report.historyLines
import io.github.zeuspizza.yoriwake.gradle.report.write
import java.util.concurrent.ConcurrentLinkedQueue
import org.apache.maven.execution.MavenExecutionRequest
import org.apache.maven.execution.MavenSession
import org.apache.maven.plugins.annotations.LifecyclePhase
import org.apache.maven.plugins.annotations.Mojo
import org.apache.maven.plugins.annotations.Parameter
import org.apache.maven.plugins.annotations.ResolutionScope
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3Dom
import org.slf4j.LoggerFactory
import java.io.File
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap

/**
 * `mvn package -DskipTests yoriwake:doctor`: what yoriwake
 * will make of each Surefire and Failsafe execution of a module and what to change, as Gradle's
 * `yoriwakeDoctor` says it, without running a test unless `-Dyoriwake.replay` first runs the
 * replay. Writes `doctor.json` beside each execution's map and the replay section's `doctor.json`
 * under `.yoriwake`. `-Dyoriwake.execution=<id>` checks one execution id. It declares the plugin's
 * settings to Maven for every goal.
 */
@Mojo(name = "doctor", defaultPhase = LifecyclePhase.NONE, requiresDependencyResolution = ResolutionScope.TEST, threadSafe = true)
class DoctorMojo : SettingsParameters() {

    @Parameter(defaultValue = "\${session}", readonly = true, required = true)
    private lateinit var session: MavenSession

    @Parameter(defaultValue = "\${project}", readonly = true, required = true)
    private lateinit var project: MavenProject

    /** Only the executions with this id; every one when unset. */
    @Parameter(property = "yoriwake.execution")
    private var execution: String? = null

    override fun execute() {
        val root = (session.request.multiModuleProjectDirectory ?: session.topLevelProject.basedir).absoluteFile
        val home = File(root, Recording.MAPS_HOME)
        // The doctor writes there too, and a file of its own is no change.
        Recording.ensureHome(home)
        val git = ChangeDetection.directRunner(root)
        val gitFacts = Doctor.git(git, session.userProperties.getProperty(SettingNames.BASE)?.let { ChangeDetection.Base(it, "-D${SettingNames.BASE}") })
        val head = if (gitFacts is Doctor.Git.Checkout) ChangeDetection.head(git) else null
        val fork = Recording.ForkEnvironment(session, root)
        val runDeclines = RunDeclines(session, fork)
        val selection = Selection(session, root, LoggerFactory.getLogger(DoctorMojo::class.java))
        val sourceDirs = selection.sourceDirs()
        fun declaration(tracked: List<String>) =
            runCatching { selection.declaration(Settings.pathIgnoreOf(project, session, Settings.strictOf(project, session) ?: false), emptySet(), tracked) }
        val module = ModuleSettings.of(project, session)
        // Worked out and printed once per invocation, however many modules the goal runs in.
        // Keyed by the request, which every module's session shares however the build is threaded.
        val memo = memos.computeIfAbsent(session.request) {
            val tracked = DoctorGaps.tracked(git)
            val window = commitWindow(root, git, gitFacts)
            val version = session.systemProperties.getProperty("maven.version") ?: "unknown"
            // Every copy of the plugin in this build names it alike, by an id kept on the repository
            // session every copy shares, and a later build in this JVM otherwise.
            val rootFile = DoctorReplay.RootFile(File(home, Doctor.DOCTOR_FILE), buildId(), Doctor.Host.MAVEN)
            val ci = Doctor.ciFiles(root, Doctor.Host.MAVEN)
            val build = Doctor.build(
                host = Doctor.Host.MAVEN,
                version = version,
                floor = YoriwakeLifecycle.MAVEN_FLOOR,
                git = gitFacts,
                ci = ci,
                mapRoot = home,
                released = !YoriwakeLifecycle.PRE_RELEASE.matches(version) || YoriwakeLifecycle.allowsPreRelease(session),
                notAttached = notAttached(),
                // The first module's declaration, as on Gradle the first task's: entries a module adds are its own.
                features = DoctorFeatures.build(window?.first, window?.second, tracked?.let { declaration(it.dirs).getOrNull() }, Doctor.Host.MAVEN),
                settings = module,
            )
            Doctor.buildLines(build).forEach { line -> log.info("[yoriwake] $line") }
            rootFile.add(null, build.closes)
            val looked = ConcurrentLinkedQueue<SettingsTable.Task>()
            val replayDir = replaySection(root, home, git, rootFile, ci) { measured -> if (!measured) tableAtTheEnd(looked, File(home, Doctor.DOCTOR_FILE), ci) }
            // Read after the replay of this invocation ran, which the history reads.
            val history = if (session.userProperties.getProperty(DoctorHistory.MAVEN_PROPERTY) == null) null else historyInputs(root, git, gitFacts, replayDir)
            val withHistory = if (history == null) build else build.copy(closes = DoctorHistory.closes(build.closes, emptyMap(), emptySet(), history))
            if (history != null) {
                withHistory.closes.forEach { close -> close.history?.let { runCatching { rootFile.history(close, it) } } }
                historyLines("Build", withHistory.closes, strict = false).forEach { line -> log.info("[yoriwake] $line") }
            }
            Memo(withHistory, rootFile, tracked, window?.first, history, looked)
        }
        val build = memo.build
        val base = (gitFacts as? Doctor.Git.Checkout)?.base
        val changed = base?.let { runCatching { changedPaths(root, git, it) }.getOrNull() }
        val classpath = runCatching { project.testClasspathElements.map(::File) }
        // The class sources too: a resource directory that is a whole module's judges each file by itself.
        val pathIgnore = memo.tracked?.let { declaration(it.dirs + it.sources) }
        // The JaCoCo agent's argLine exists only once a lifecycle phase ran its prepare-agent goal,
        // and the test resources a parallelism setting may sit in only once they are compiled.
        val uncompiled = !hasPhase(goalsOf(session)) && !File(project.build.testOutputDirectory).isDirectory
        for (each in TestExecutions.of(session, listOf(project)).filter { execution == null || it.id == execution }) {
            val mapDir = MapLocation.forTask(home, each.key)
            // Declined as a run would decline it, in the same order.
            val agentGoal = each.ownAgentGoal.takeIf { JacocoAdoption.executions(project, it).isNotEmpty() }
                ?: JacocoAdoption.PREPARE_AGENT
            val declined = DevelocityDetection.decline(project, each.execution, session)
                ?: Declines.of(project, each.plugin, each.execution, session)
                ?: BuildCache.decline(session)
                ?: JacocoAdoption.decline(project, agentGoal, session)
            val configuration = each.execution.configuration as? Xpp3Dom ?: Xpp3Dom("configuration")
            val read = if (declined != null) null else runCatching {
                runDeclines.facts(
                    project, each.plugin.artifactId == Recording.FAILSAFE, each.plugin.version, configuration,
                    classpath.getOrDefault(emptyList()), each.plugin.dependencies.map { "${it.groupId}:${it.artifactId}" },
                )
                    .let { if (agentPrepared(goalsOf(session), agentGoal)) it else it.copy(agentMissing = false) }
            }
            val facts = read?.getOrNull()
            // The run's own declines; in-JVM parallelism is left to the blocker, whose opt-in the doctor offers.
            val runDecline = facts?.let { runDeclines.decline(project, it, module[SettingsCatalog.recordSequentially]) }
                ?.takeIf { (token, _) -> token != RefusalKind.IN_JVM_PARALLELISM.token }
            val scan = classpath.mapCatching { DoctorScan.scan(it) }
            val view = classpathView(
                session, root, project, classpath.getOrDefault(emptyList()), configuration, each.plugin.artifactId == Recording.FAILSAFE,
            )
            val present = runCatching { modulesOnClasspath(view) }.getOrDefault(emptySet())
            val forcing = if (declined != null || runDecline != null || base == null || changed == null) null else runCatching {
                Doctor.forcing(root, mapDir, changed, sourceDirs, base)
            }
            val forked = if (declined == null) forkView(root, each, configuration, module) else null
            val found = Doctor.task(
                Doctor.TaskFacts(
                    taskPath = each.name,
                    captureTask = "mvn verify",
                    scopeRefusal = declined,
                    testJava = testJava(configuration),
                    framework = facts?.reported,
                    judgesPlainRunners = facts?.judgesPlainRunners == true,
                    parallelism = facts?.parallelism,
                    settings = SettingSnapshot.of(module, Doctor.SETTINGS),
                    scan = scan.getOrNull(),
                    scanFailure = scan.exceptionOrNull()?.toString(),
                    forcing = forcing?.getOrNull()?.first,
                    trackedEdits = forcing?.getOrNull()?.second,
                    forcingFailure = forcing?.exceptionOrNull()?.let { it.message ?: it.toString() }
                        ?: if (declined == null && runDecline == null && base != null && changed == null) "git could not list the changed paths" else null,
                    host = Doctor.Host.MAVEN,
                    runDecline = runDecline,
                    parallelismUnread = read?.exceptionOrNull()?.let { it.message ?: it.toString() }
                        ?: if (uncompiled) "the test resources are not compiled yet: run ${packaged("doctor")}" else null,
                    pathIgnore = pathIgnore?.getOrNull(),
                    pathIgnoreUnread = pathIgnore?.exceptionOrNull()?.let { it.message ?: it.toString() }
                        ?: if (memo.tracked == null && gitFacts is Doctor.Git.Checkout) "git could not list the tracked files" else null,
                    handed = runCatching { view.handedPaths() }.getOrNull(),
                    namedInClasses = DoctorGaps.namedInClasses(view.classpathFiles(), view.buildDirs.values, view.testOutputFiles(), view.rootDir),
                    looseSources = runCatching { selection.looseSources(module[SettingsCatalog.notReadByTests]) }.getOrNull(),
                    trackedSources = memo.tracked?.sources.orEmpty(),
                    unobservedJvms = DoctorGaps.unobservedJvms(view.classpathFiles(), view.buildDirs.values, view.testOutputFiles()),
                    attributeQueries = { AttributeQueries.inClasses(view.testOutputFiles()) },
                    trackedDirs = memo.tracked?.dirs,
                    hostEvidence = mapOf(
                        SettingsCatalog.otherModulesStrict.closes!!.token to session.allProjects
                            .filter { it.id != project.id && it.packaging != "pom" }
                            .map { it.basedir.relativeTo(root).invariantSeparatorsPath }.filter(String::isNotEmpty).sorted(),
                        SettingsCatalog.ideStateStrict.closes!!.token to memo.tracked?.ideFiles.orEmpty(),
                        SettingsCatalog.javaAgentStrict.closes!!.token to runCatching {
                            fork.agents(
                                project, configuration, Recording.arguments(fork.resolved(project, fork.argLine(project, configuration)).orEmpty()),
                                classpath.getOrDefault(emptyList()),
                            ).agents
                        }.getOrDefault(emptyList()).map { it.toString() },
                        SettingsCatalog.nestedLauncherStrict.closes!!.token to listOfNotNull(
                            runCatching {
                                runDeclines.deactivatedListener(
                                    project, each.plugin.artifactId == Recording.FAILSAFE, each.plugin.version, configuration,
                                    classpath.getOrDefault(emptyList()),
                                )
                            }.getOrNull(),
                        ),
                        SettingsCatalog.jvmArgumentsStrict.closes!!.token to
                            forked?.let { DoctorGaps.jvmOptionsOf(it.arguments, it.environment.keys) }.orEmpty(),
                        SettingsCatalog.zoneAndLocaleStrict.closes!!.token to forked?.let(MachineDefaults()::taken).orEmpty(),
                    ).filterValues { it.isNotEmpty() },
                    window = memo.window,
                    moduleDirs = view.moduleDirs,
                    presentModules = present,
                    testSourceDirs = ForcingPaths.sourceDirs(root, project.testCompileSourceRoots.map(::File)),
                    change = base?.let { ref -> changed?.let { ref to it } },
                    mapReads = { PathIgnore.recordedReads(mapDir) },
                    variableReads = { EnvironmentFingerprint.variableReads(mapDir) },
                    testsCompiled = view.testOutputFiles().any(File::isDirectory),
                    jdkInternals = { CoverageDecoder.jdkInternalsReached(mapDir) },
                    noTests = noTestsWritten(project, session, configuration),
                    systemProperties = runCatching {
                        val fork = Recording.ForkEnvironment(session, root)
                        forkSystemProperties(project, session, configuration, each.plugin.artifactId == Recording.FAILSAFE).map { it.name } +
                            splitArguments(fork.argLine(project, configuration)).filter { it.startsWith("-D") }.map { it.removePrefix("-D").substringBefore('=') }
                    }.getOrDefault(emptyList()),
                    // The properties a recording compares, the user properties a plugin set by now among them.
                    commitStamps = head?.let {
                        CommitStamps.Facts(
                            it, forked?.jvmArgs.orEmpty().mapNotNull(CommitStamps::property), view.classpathFiles(), view.buildDirs.values, root,
                            view.dependencyHomes.values,
                        )
                    },
                    innerAliases = {
                        InnerDirectories.aliases(
                            InnerDirectories.ofClasspath(view.classpathFiles(), view.buildDirs.values, root, view.dependencyHomes), root,
                        )
                    },
                    buildOutputReads = { ReadByPath.readsNow(mapDir, view.buildDirs.values, view.classpathFiles(), root) },
                    convertedText = {
                        if (gitFacts is Doctor.Git.Checkout) DoctorGaps.convertedText(git, resourceDirs(root, present, view.classpathFiles())) else emptyList()
                    },
                ),
                mapDir,
            )
            if (!noTestsWritten(project, session, configuration)) {
                memo.looked += SettingsTable.Task(
                    each.name, mapDir, SettingsTable.On.of(module, selection.optimistic), facts?.judgesPlainRunners == true,
                    Declines.forksOf(project, session, configuration),
                )
            }
            val history = memo.history
            val report = if (history == null) found else found.copy(
                closes = DoctorHistory.closes(found.closes, found.evidence, setOf(each.key), history),
            )
            // Written before anything is logged, as the audit does.
            Doctor.write(mapDir, build, report)
            // In the trial's build, tells an execution with no test classes from one that never ran;
            // a dependency it scans for tests counts as holding some.
            if (ReplayWiring.trialDir(session) != null) {
                val dir = configuration.getChild("testClassesDirectory")?.value
                    ?.let { ReplayTrial.reportsDirectory(it, File(project.build.directory), project.basedir) { name -> project.properties.getProperty(name) } }
                    ?: File(project.build.testOutputDirectory)
                val classes = dir.walkTopDown().count { it.isFile && it.name.endsWith(".class") } +
                    (configuration.getChild("dependenciesToScan")?.childCount ?: 0)
                writeAtomically(File(mapDir, TrialReport.CLASSES_FILE), "$classes\n")
            }
            val nameWizard = runCatching { memo.rootFile.add(report.task, report.closes) }.getOrElse {
                log.info("[yoriwake] could not write the root doctor.json: $it")
                false
            }
            if (history != null) rootHistories(memo, report, each.key, history)
            memo.console.lines(report).forEach { log.info("[yoriwake] $it") }
            if (nameWizard) wizardCommand(home)?.let { log.info("[yoriwake] ${DoctorReplay.CLOSES_WIZARD}$it") }
        }
    }

    /**
     * The replay section, once per invocation: with `-Dyoriwake.replay`, the replay of the last
     * commits runs first with every setting decided (`mvn yoriwake:replay -Dyoriwake.replay.perSetting`);
     * then the recommendation is read from its table and written to the root `doctor.json`.
     * Answers the directory the replay was read from, and tells [measured] whether its table says
     * what each setting did.
     */
    private fun replaySection(
        root: File, home: File, git: ChangeDetection.Runner, rootFile: DoctorReplay.RootFile, ci: List<Doctor.CiFile>?, measured: (Boolean) -> Unit,
    ): File {
        val asked = ReplayMojo.Asked.of(session)
        val replay = session.userProperties.getProperty(SettingNames.REPLAY) != null
        val dir = ReplayMojo.output(root, asked)
        val catalog = runCatching { ReplayMojo.catalogLines(session) }.getOrNull()
        var stopped: String? = null
        var refused = false
        val started = System.currentTimeMillis()
        if (!replay && asked.commits != null) log.info("[yoriwake] -D${ReplayMojo.COMMITS} is for -D${SettingNames.REPLAY}; no replay was started")
        if (replay) {
            val refusal = (if (asked.all) null else DoctorReplay.refuseCommits(asked.commits, Doctor.Host.MAVEN)) ?: asked.refusal()
            if (refusal != null) {
                log.info("[yoriwake] $refusal")
                stopped = refusal
                refused = true
            } else {
                val launch = ReplayMojo.Asked(
                    commits = asked.commits ?: if (asked.all) null else DoctorReplay.DEFAULT_COMMITS.toString(), all = asked.all,
                    resume = asked.resume, keep = asked.keep, yes = asked.yes, output = dir.path, perSetting = true,
                    settings = asked.settings, buildTimeout = asked.buildTimeout,
                )
                val exit = runCatching { ReplayMojo.launch(session, launch) { log.info(it) } }
                stopped = exit.exceptionOrNull()?.let { "it did not start: ${it.message}" }
                    ?: exit.getOrNull()?.takeIf { it != 0 }?.let { "it stopped with exit $it, for the reason printed above" }
            }
        }
        val section = stopped?.let { DoctorReplay.unfinished(dir, started, it, Doctor.Host.MAVEN, refused) } ?: DoctorReplay.read(
            dir, McpJar.bundledVersion(),
            inHistory = { git.run(listOf("merge-base", "--is-ancestor", it, "HEAD")) != null },
            catalog = catalog?.let(DoctorReplay::catalog),
            defaultOutput = dir.absoluteFile == ReplayMojo.defaultOutput(root).absoluteFile,
            host = Doctor.Host.MAVEN,
        )
        measured(section.state.measured)
        val file = File(home, Doctor.DOCTOR_FILE)
        val named = runCatching { rootFile.write(section) }.getOrElse {
            log.info("[yoriwake] could not write $file: $it")
            section.questions.isNotEmpty()
        }
        val wizard = if (named) wizardCommand(home) else null
        DoctorReplay.lines(section, wizard, rootFile.closes.isNotEmpty(), ci).forEach { log.info("[yoriwake] $it") }
        return dir
    }

    /**
     * What each setting would change, over every execution [looked] at by the end of the invocation:
     * written to the root [file], and printed unless the invocation's own first recording printed it.
     * [ci] is the build's CI configuration.
     */
    private fun tableAtTheEnd(looked: Collection<SettingsTable.Task>, file: File, ci: List<Doctor.CiFile>?) {
        // A replayed build's doctor speaks to the trial, which prints the table itself.
        if (ReplayWiring.active(session)) return
        val atOnce = session.request.degreeOfConcurrency
        AfterSession.add(session) { printed ->
            val lines = try {
                val table = SettingsTable.of(looked.toList(), Doctor.Host.MAVEN, atOnce)
                if (table != null) runCatching { SettingsTable.addTo(file, table) }
                table?.let { SettingsTable.lines(it, recording = false, ci = ci) }.orEmpty()
            } catch (_: Throwable) {
                listOf(NO_SETTINGS_TABLE)
            }
            if (!printed) lines.forEach { log.info("[yoriwake] $it") }
        }
    }

    /**
     * `-Dyoriwake.doctor.gapHistory`'s inputs, read after the replay of this invocation: null, said
     * once, when the recent commits cannot be read from a checkout with full history.
     */
    private fun historyInputs(root: File, git: ChangeDetection.Runner, gitFacts: Doctor.Git, replayDir: File): DoctorHistory.Inputs? {
        val inputs = if ((gitFacts as? Doctor.Git.Checkout)?.shallow != false) null else runCatching {
            val replay = DoctorReplay.window(replayDir, McpJar.bundledVersion()) { git.run(listOf("merge-base", "--is-ancestor", it, "HEAD")) != null }
            DoctorHistory.Inputs.read(git, replayDir, replay, root, Doctor.Host.MAVEN)
        }.getOrNull()
        if (inputs == null) log.info("[yoriwake] -D${DoctorHistory.MAVEN_PROPERTY}: the recent commits could not be read from a checkout with full history, so no history is given")
        return inputs
    }

    /** The command that runs the wizard over [home]'s `doctor.json`, or null when its jar could not be extracted. */
    private fun wizardCommand(home: File): String? = runCatching {
        McpJar.extractTo(home)?.let {
            McpJar.command(it, listOf("doctor", "--interactive", File(home, Doctor.DOCTOR_FILE).absolutePath))
                .joinToString(" ") { arg -> if (arg.any(Char::isWhitespace)) "\"$arg\"" else arg }
        }
    }.getOrNull()

    /** The paths a selecting run of this checkout sees changed since [base]: what the build's tools write is none. */
    private fun changedPaths(root: File, git: ChangeDetection.Runner, base: String): List<String>? =
        ChangeDetection.changedPaths(git, root, base, Recording.buildOutput(session, root)) { path -> Recording.isBuildState(path) || ReplayWiring.wroteExtensions(session, root, path) }

    /** Why yoriwake does nothing in this build, when the extension is missing or switched off. */
    private fun notAttached(): Doctor.Finding? = when {
        session.repositorySession.data.get(YoriwakeLifecycle.ATTACHED) != true -> Doctor.Finding(
            Doctor.Token.NOT_ATTACHED.token, Doctor.Severity.BLOCKS,
            "the yoriwake extension is not loaded, so nothing is recorded or selected in this build",
            "declare ${Settings.PLUGIN_KEY} with <extensions>true</extensions> in the POM's build plugins",
        )
        !Settings.of(session).enabled -> Doctor.Finding(
            Doctor.Token.NOT_ATTACHED.token, Doctor.Severity.BLOCKS,
            "yoriwake is switched off (${Settings.ENABLED} or <enabled>), so nothing is recorded or selected in this build",
        )
        else -> null
    }

    /** The test JVM's arguments and environment as a run compares them, null when they cannot be read. */
    private fun forkView(root: File, each: TestExecutions.Found, configuration: Xpp3Dom, module: SettingValues): EnvironmentFingerprint.View? = runCatching {
        val fork = Recording.ForkEnvironment(session, root)
        fork.of(
            project, Recording.ForkEnvironment.Execution(each.plugin.artifactId == Recording.FAILSAFE, each.plugin.version), configuration,
            Recording.arguments(fork.resolved(project, fork.argLine(project, configuration)).orEmpty()), Settings.Environment.of(module, session),
            classpath = emptyList(),
        ).first
    }.getOrNull()

    /** Maven's own JVM forks the tests unless the POM or the command line names another, whose version nobody read here. */
    private fun testJava(configuration: Xpp3Dom): Int? {
        val otherJdk = configuration.getChild("jvm") != null || Declines.property(project, session, "jvm") != null ||
            configuration.getChild("jdkToolchain")?.childCount?.let { it > 0 } == true ||
            project.getPlugin("org.apache.maven.plugins:maven-toolchains-plugin") != null
        return if (otherJdk) null else Runtime.version().feature()
    }

    /**
     * The root file's histories of [report]'s closes, over every execution that offered each so far:
     * the union of their evidence, the cost summed over them.
     */
    private fun rootHistories(memo: Memo, report: Doctor.Report, replayTask: String, inputs: DoctorHistory.Inputs) = synchronized(memo) {
        report.closes.forEach { close ->
            val gap = close.gap ?: return@forEach
            memo.offeredBy.getOrPut(gap) { sortedSetOf() } += replayTask
            report.evidence[gap]?.let { memo.roots.getOrPut(gap) { sortedSetOf() } += it.roots }
            val history = DoctorHistory.of(
                close, memo.roots[gap]?.toList(), inputs.window, inputs.steps, inputs.replayUnread, memo.offeredBy.getValue(gap),
                inputs.safetyNet, inputs.host,
            )
            runCatching { memo.rootFile.history(close, history) }
        }
    }

    /**
     * The root-relative resource directories of this module and of each other one in [present], with
     * the test resources of one whose tests [classpath] holds, as a `test-jar` dependency puts them.
     */
    private fun resourceDirs(root: File, present: Set<String>, classpath: Set<File>): List<String> {
        val others = session.allProjects.filter { it.id != project.id && it.id in present }.flatMap { module ->
            val build = File(module.build.directory)
            val tests = classpath.any {
                it == File(module.build.testOutputDirectory) || (it.parentFile == build && it.name.endsWith("-tests.jar"))
            }
            module.build.resources + if (tests) module.build.testResources else emptyList()
        }
        return (others + project.build.resources + project.build.testResources)
            .mapNotNull { File(it.directory).relativeToOrNull(root)?.invariantSeparatorsPath }
            .filterNot { it == ".." || it.startsWith("../") }.distinct()
    }

    /**
     * This build's id, the same for every copy of the plugin in it: the first to ask sets it on the
     * repository session.
     */
    private fun buildId(): String {
        val data = session.repositorySession.data
        data.set(BUILD_ID, null, UUID.randomUUID().toString())
        return data.get(BUILD_ID) as String
    }

    /**
     * What one invocation works out once: the build's answers, the root file, the tracked paths, the
     * recent commits and the history's inputs.
     */
    private class Memo(
        val build: Doctor.Build,
        val rootFile: DoctorReplay.RootFile,
        val tracked: DoctorGaps.Tracked?,
        val window: CommitWindow.Window?,
        val history: DoctorHistory.Inputs?,
        /** The executions the goal looked at, for the table of settings. */
        val looked: ConcurrentLinkedQueue<SettingsTable.Task>,
    ) {
        val console = DoctorConsole()

        /** Each gap token's evidence roots and the replay's names of the executions that offered it, for the root file's union. */
        val roots = HashMap<String, MutableSet<String>>()
        val offeredBy = HashMap<String, MutableSet<String>>()
    }

    /**
     * The recent commits ([CommitWindow]) from a checkout with full history, and why git could not
     * list them; null when the clone is not one.
     */
    private fun commitWindow(root: File, git: ChangeDetection.Runner, gitFacts: Doctor.Git): Pair<CommitWindow.Window?, String?>? {
        if ((gitFacts as? Doctor.Git.Checkout)?.shallow != false) return null
        val replay = DoctorReplay.window(ReplayMojo.output(root, ReplayMojo.Asked.of(session)), McpJar.bundledVersion()) {
            git.run(listOf("merge-base", "--is-ancestor", it, "HEAD")) != null
        }
        val read = CommitWindow.read(git, replay?.first, replay?.second)
        return read to (if (read == null) "git could not list them" else null)
    }

    private companion object {
        const val BUILD_ID = "yoriwake.doctor.build"

        val memos: MutableMap<MavenExecutionRequest, Memo> = Collections.synchronizedMap(WeakHashMap())
    }
}
