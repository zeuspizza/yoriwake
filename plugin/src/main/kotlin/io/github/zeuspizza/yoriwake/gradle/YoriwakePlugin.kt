package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.StrictStart
import io.github.zeuspizza.yoriwake.gradle.facts.BuildMemo
import io.github.zeuspizza.yoriwake.gradle.report.LastRun
import io.github.zeuspizza.yoriwake.gradle.tasks.AuditTask
import io.github.zeuspizza.yoriwake.gradle.tasks.DoctorTask
import io.github.zeuspizza.yoriwake.gradle.tasks.FetchMapTask
import io.github.zeuspizza.yoriwake.gradle.tasks.MapReportTask
import io.github.zeuspizza.yoriwake.gradle.tasks.McpSetupTask
import io.github.zeuspizza.yoriwake.gradle.tasks.SavingsTask
import io.github.zeuspizza.yoriwake.gradle.wiring.AgentJar
import io.github.zeuspizza.yoriwake.gradle.wiring.IsolatedCompanion
import io.github.zeuspizza.yoriwake.gradle.wiring.JacocoSwap
import io.github.zeuspizza.yoriwake.gradle.wiring.LastLook
import io.github.zeuspizza.yoriwake.gradle.wiring.ProjectSettings
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import io.github.zeuspizza.yoriwake.gradle.wiring.TestTaskWiring
import io.github.zeuspizza.yoriwake.gradle.wiring.TrialWiring
import io.github.zeuspizza.yoriwake.gradle.wiring.cacheDir
import io.github.zeuspizza.yoriwake.gradle.wiring.mapsHome
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.tasks.testing.Test
import java.io.File

/**
 * Applies per-test coverage selection to a project's test tasks.
 *
 * Two halves ship together: this plugin, which runs in the Gradle daemon and configures the build,
 * and an agent jar that rides inside each test JVM. They share only a map directory and a few
 * system properties; the agent carries nothing unshaded onto a foreign test classpath.
 *
 * Configuration happens after evaluation, so the host build's own conventions cannot overwrite
 * these settings afterwards.
 *
 * The plugin is a guest in someone else's build: it observes and, when asked, deselects. A build
 * that already scopes its own JaCoCo coverage keeps that scope.
 */
public abstract class YoriwakePlugin : Plugin<Project> {

    /**
     * Gradle's own answer to "is Isolated Projects on", injected rather than looked up
     * reflectively, which answered false on a build that had the feature enabled.
     */
    @get:javax.inject.Inject
    protected abstract val buildFeatures: org.gradle.api.configuration.BuildFeatures

    private lateinit var settings: Settings
    private lateinit var wiring: TestTaskWiring

    override fun apply(project: Project) {
        settings = Settings.of(project)
        wiring = TestTaskWiring(settings)
        val extension = project.extensions.create("yoriwake", YoriwakeExtension::class.java)
        followStrict(project, extension, settings)
        // Whatever the plugin later declines: setting up the server changes nothing in the build.
        McpSetupTask.register(project, project.cacheDir())

        // Before any host-plugin hook: the decline must come before the first cross-project read.
        if (declineOldGradle(project, extension)) {
            return
        }
        if (declineIsolatedProjects(project, extension)) {
            return
        }
        if (declineConfigureOnDemand(project, extension)) {
            return
        }
        // Here, before a build script adds its own `doFirst` actions: `doFirst` prepends, so this one
        // runs after them, right before the test JVM starts. Moved after any added earlier once every
        // build script has run. See LastLook.
        if (!settings.disabled) {
            val cacheDir = project.cacheDir()
            val maps = project.mapsHome()
            // Where the wiring puts the agent, so the configuration read again leaves it out too.
            val agentArgument = if (AgentJar.isBundled()) {
                AgentJar.argument(AgentJar.locationUnder(cacheDir))
            } else {
                null
            }
            // Asked when the configuration cache stores the action or the action runs: the build script sets them later.
            val strict = project.provider { StrictStart.of(ProjectSettings.of(project, extension, settings, validate = false)) }
            project.tasks.withType(Test::class.java).configureEach { test ->
                val records = MapLocation.forTask(maps, IsolatedCompanion.sourceOf(test.path))
                val look = LastLook(MapLocation.forTask(maps, test.path), agentArgument, strict, extension.secretNames, records)
                wiring.lastLooks[test.name] = look
                test.doFirst(LastLook.NAME, look)
            }
            project.plugins.withId("jacoco") { JacocoSwap.registerTask(project) }
        }
        val configured = java.util.concurrent.atomic.AtomicBoolean(false)
        HOST_PLUGINS.forEach { pluginId ->
            project.plugins.withId(pluginId) {
                // Once, however many of these a module applies.
                if (configured.compareAndSet(false, true)) {
                    configureWhenEvaluated(project, extension)
                }
            }
        }
        attachWhenMultiplatform(project, extension, configured)
        declineWhenNoHostPlugin(project, configured, extension)
    }

    /**
     * Attaches to a Kotlin Multiplatform module that has a JVM target, and only then.
     *
     * Not in [HOST_PLUGINS], which attach unconditionally. Attaching is safe only because
     * [multiplatformSourceDirs] puts the module's own sources in the scope; without it the scope
     * would name only other modules' packages and the map would speak for classes it never saw.
     */
    private fun attachWhenMultiplatform(
        project: Project,
        extension: YoriwakeExtension,
        configured: java.util.concurrent.atomic.AtomicBoolean,
    ) {
        project.plugins.withId(KOTLIN_MULTIPLATFORM_PLUGIN) {
            if (canAttachMultiplatform(project) && configured.compareAndSet(false, true)) {
                configureWhenEvaluated(project, extension)
            }
        }
    }

    /**
     * Declines the whole plugin, by name, on a Gradle older than [MINIMUM_GRADLE].
     *
     * Below it, API the plugin calls is missing, and the failure is swallowed into an empty answer
     * where it is read: an empty set of declared modules drops a sibling module's changes, which
     * skips tests that should run. So it refuses before anything else, and still registers
     * `yoriwakeAudit` so the owner's diagnostic command answers. The check itself calls only API
     * every Gradle 8 has.
     */
    private fun declineOldGradle(project: Project, extension: YoriwakeExtension): Boolean {
        val running = org.gradle.util.GradleVersion.current()
        // The base version, so a release candidate of 8.14 is not below the floor.
        if (running.baseVersion >= org.gradle.util.GradleVersion.version(MINIMUM_GRADLE)) {
            return false
        }
        project.afterEvaluate {
            // A disabled plugin is a no-op here as on every other path.
            if (isDisabled(extension)) {
                return@afterEvaluate
            }
            declareOldGradleDecline(project, running.version)
        }
        return true
    }

    private fun declareOldGradleDecline(project: Project, running: String) {
        project.logger.warn(
            "[yoriwake] ${project.path} declined, ${ScopeOutcome.NotApplied.Kind.GRADLE_TOO_OLD.token}: " +
                "Gradle $running is older than $MINIMUM_GRADLE, the oldest " +
                "Gradle this plugin supports, and predictive test selection cannot run on it. " +
                "Nothing is captured or selected, every run is a full run, and your build is " +
                "otherwise untouched. `yoriwakeAudit<Task>` reports this as `gradle-too-old`."
        )
        val refusal = ScopeOutcome.NotApplied(
            "Gradle $running is older than $MINIMUM_GRADLE, the oldest this plugin supports",
            ScopeOutcome.NotApplied.Kind.GRADLE_TOO_OLD,
        )
        val names = project.tasks.withType(Test::class.java).names.toList()
        names.forEach { name ->
            AuditTask.register(project, name, settings, { test ->
                Triple(MapLocation.forTask(project.mapsHome(), test.path), refusal, null)
            })
            MapReportTask.registerAll(project, name) { test -> MapLocation.forTask(project.mapsHome(), test.path) to refusal }
            SavingsTask.register(project, name) { test -> MapLocation.forTask(project.mapsHome(), test.path) }
            DoctorTask.register(project, name, File(project.mapsHome(), AgentContract.MAP_ROOT_DIR), { test ->
                MapLocation.forTask(project.mapsHome(), test.path) to refusal
            })
        }
        leaveNoAnswer(project, names, refusal)
    }

    /**
     * What no declined build may do: leave an earlier run's `last-run.json` to speak for the tests it runs, or
     * fail for want of the command that fetches a map, which a new worktree's setup may call.
     */
    private fun leaveNoAnswer(project: Project, names: List<String>, refusal: ScopeOutcome.NotApplied) {
        names.forEach { name ->
            project.tasks.named(name, Test::class.java).configure { test ->
                val left = LastRun.fileIn(MapLocation.forTask(project.mapsHome(), test.path))
                test.doFirst { left.delete() }
            }
        }
        FetchMapTask.registerDeclined(project, names, refusal)
    }

    /**
     * Declines the whole plugin, by name, when the build has Isolated Projects enabled.
     *
     * The scope and module maps need cross-project reads (`projectsEvaluated`,
     * `rootProject.allprojects`), which Isolated Projects forbids. So this refuses before any such
     * read, letting the build configure instead of failing, and still registers `yoriwakeAudit` so
     * the owner's diagnostic command answers rather than reporting "task not found".
     */
    private fun declineIsolatedProjects(project: Project, extension: YoriwakeExtension): Boolean {
        if (!isolatedProjectsActive(project)) {
            return false
        }
        project.afterEvaluate {
            // A no-op is a no-op: a disabled plugin neither warns nor registers tasks. Asked here
            // because the extension is not final until the build script has run.
            if (isDisabled(extension)) {
                return@afterEvaluate
            }
            declareIsolatedProjectsDecline(project)
        }
        return true
    }

    private fun declareIsolatedProjectsDecline(project: Project) {
        // Warn: a plugin declining over a build feature should be visible by default.
        project.logger.warn(
            "[yoriwake] ${project.path} declined, ${ScopeOutcome.NotApplied.Kind.ISOLATED_PROJECTS.token}: " +
                "Isolated Projects is enabled, and predictive test selection " +
                "cannot run under it. Every way this plugin has of seeing the whole build -- the " +
                "instrumentation scope, the module directory maps -- is a cross-project read that " +
                "Isolated Projects forbids, and reading them per project instead gives a scope " +
                "that depends on evaluation order. Nothing is captured or selected, every run is a " +
                "full run, and your build is otherwise untouched. `yoriwakeAudit<Task>` reports this as " +
                "`isolated-projects`."
        )
        registerDeclined(project, ScopeOutcome.NotApplied(
            "Isolated Projects is enabled and this plugin's scope derivation is a " +
                "cross-project read, which it forbids",
            ScopeOutcome.NotApplied.Kind.ISOLATED_PROJECTS,
        ))
    }

    /**
     * Declines the whole plugin, by name, when the build is configured on demand.
     *
     * Every test task is wired once the whole build is configured. Under the flag Gradle says so only after
     * it has resolved what the asked tasks depend on, and leaves the projects none of them needs unconfigured:
     * the map would never be written, as the task that writes it comes too late to run, and Gradle 9 fails the
     * build, as the agent's configuration may no longer change.
     */
    private fun declineConfigureOnDemand(project: Project, extension: YoriwakeExtension): Boolean {
        if (!isConfiguredOnDemand(project)) return false
        Settings.keyOnDemand(project)
        project.afterEvaluate {
            if (isDisabled(extension)) return@afterEvaluate
            project.logger.warn(
                "[yoriwake] ${project.path} declined, ${ScopeOutcome.NotApplied.Kind.CONFIGURE_ON_DEMAND.token}: $ON_DEMAND. " +
                    "Nothing is captured or selected, every run is a full run, and your build is otherwise untouched."
            )
            registerDeclined(project, ScopeOutcome.NotApplied(
                ON_DEMAND, ScopeOutcome.NotApplied.Kind.CONFIGURE_ON_DEMAND,
                remedy = "leave out --configure-on-demand, or run with -D$ON_DEMAND_PROPERTY=false where gradle.properties sets it, " +
                    "for the runs that should record or select. Or accept full runs.",
            ))
        }
        return true
    }

    /** The two diagnostic tasks of each test task of [project], which answer with [refusal], and read no other project. */
    private fun registerDeclined(project: Project, refusal: ScopeOutcome.NotApplied) {
        val names = project.tasks.withType(Test::class.java).names.toList()
        names.forEach { name ->
            AuditTask.register(project, name, settings, { test ->
                Triple(MapLocation.forTask(project.mapsHome(), test.path), refusal, null)
            })
            MapReportTask.registerAll(project, name) { test -> MapLocation.forTask(project.mapsHome(), test.path) to refusal }
            SavingsTask.register(project, name) { test -> MapLocation.forTask(project.mapsHome(), test.path) }
            DoctorTask.register(project, name, File(project.mapsHome(), AgentContract.MAP_ROOT_DIR), { test ->
                MapLocation.forTask(project.mapsHome(), test.path) to refusal
            }, crossProject = false)
        }
        leaveNoAnswer(project, names, refusal)
    }

    private fun isDisabled(extension: YoriwakeExtension): Boolean =
        settings.disabled || !extension.enabled.getOrElse(true)

    /**
     * Whether Isolated Projects is on, asked of the injected [buildFeatures] rather than of a
     * property whose spelling changed between Gradle versions. A provider that cannot be resolved
     * answers false.
     */
    private fun isolatedProjectsActive(project: Project): Boolean = runCatching {
        buildFeatures.isolatedProjects.active.get()
    }.getOrElse {
        project.logger.info("[yoriwake] could not ask whether Isolated Projects is active: $it")
        false
    }

    /**
     * Says so when this project has tests and the plugin will do nothing about them, so a build
     * that applies the plugin directly does not see it succeed and then do nothing. Also registers
     * `yoriwakeAudit` for each `Test` task, so the diagnostic command answers.
     */
    private fun declineWhenNoHostPlugin(
        project: Project,
        configured: java.util.concurrent.atomic.AtomicBoolean,
        extension: YoriwakeExtension,
    ) {
        // `projectsEvaluated`, not `afterEvaluate`: a host applying `java` in its own
        // `afterEvaluate` may run after ours. By then `configured` is final.
        project.gradle.projectsEvaluated { declareNoHostPluginDecline(project, configured, extension) }
    }

    private fun declareNoHostPluginDecline(
        project: Project,
        configured: java.util.concurrent.atomic.AtomicBoolean,
        extension: YoriwakeExtension,
    ) {
        if (configured.get() || isDisabled(extension)) {
            return
        }
        val tests = project.tasks.withType(Test::class.java).names.toList()
        if (tests.isEmpty()) {
            // No tests to select from; a warning would be noise on every non-test module.
            return
        }
        val refusal = hostPluginRefusal(project)
        project.logger.warn("[yoriwake] ${project.path} declined, ${refusal.kind.token}: ${refusal.detail}")
        tests.forEach { name ->
            AuditTask.register(project, name, settings, { test ->
                Triple(MapLocation.forTask(project.mapsHome(), test.path), refusal, null)
            })
            MapReportTask.registerAll(project, name) { test -> MapLocation.forTask(project.mapsHome(), test.path) to refusal }
            SavingsTask.register(project, name) { test -> MapLocation.forTask(project.mapsHome(), test.path) }
            DoctorTask.register(project, name, File(project.mapsHome(), AgentContract.MAP_ROOT_DIR), { test ->
                MapLocation.forTask(project.mapsHome(), test.path) to refusal
            })
        }
    }

    /** Why this project's tests are not selectable, named for the cause rather than the symptom. */
    private fun hostPluginRefusal(project: Project): ScopeOutcome.NotApplied =
        if (project.plugins.hasPlugin(KOTLIN_MULTIPLATFORM_PLUGIN)) {
            ScopeOutcome.NotApplied(
                "this is a Kotlin Multiplatform module with no JVM target this plugin can see. It " +
                    "looks for $MULTIPLATFORM_JVM_MARKERS beside at least one `<target>Main` " +
                    "source directory. A module it cannot both see tests in AND scope is declined " +
                    "here rather than scoped from directories that are not its own. Nothing is " +
                    "captured or selected here and every run is a full run",
                ScopeOutcome.NotApplied.Kind.KOTLIN_MULTIPLATFORM,
            )
        } else {
            ScopeOutcome.NotApplied(
                "this project has test tasks but applies none of $HOST_PLUGINS, so predictive " +
                    "test selection is not configured here and nothing is captured or selected",
                ScopeOutcome.NotApplied.Kind.NO_HOST_PLUGIN,
            )
        }

    /**
     * Wires every `Test` task once the whole build has been evaluated: the scope spans every
     * project, and from a project's own `afterEvaluate` it would depend on evaluation order.
     */
    private fun configureWhenEvaluated(project: Project, extension: YoriwakeExtension) {
        project.gradle.projectsEvaluated {
            // Once per project, not per `Test` task. It cannot be deduplicated per build: the
            // state would live in the service that just failed to register.
            if (BuildMemo.of(project) == null) {
                project.logger.lifecycle(
                    "[yoriwake] ${project.path}: this build loads the plugin through more than one " +
                        "classloader, so git answers cannot be shared between projects and every " +
                        "configured task asks again. Selection is unaffected; configuration is slower."
                )
            }
            // Timed as a whole, so an adopter sees what the plugin costs their configuration. The
            // per-mechanism counters nest inside and would double-count if summed.
            wiring.timedConfigure(project) { wiring.register(project, extension) }
        }
    }

    // Public only where scripts/yoriwake.init.gradle.kts reads it: that script is compiled apart
    // from this module and cannot see `internal`.
    public companion object {
        /** Key prefixes for [BuildMemo.value]. Distinct, because one map holds both. */
        internal const val SCOPE_KEY = "scope:"
        internal const val FACTS_KEY = "projectFacts:"
        internal const val WORKTREE_KEY = "worktreeListing:"
        internal const val CAPTURE_START_KEY = "captureStart:"
        internal const val CAPTURE_STATS_KEY = "captureStats:"
        internal const val CAPTURE_SNAPSHOT_KEY = "captureSnapshot:"

        internal const val TEST_TASKS_COUNTER = "testTasksConfigured"

        /** The pass at `projectsEvaluated` plus each `Test` task's wiring. It nests around every other timer. */
        internal const val CONFIGURE_COUNTER = "configure"
        internal const val DERIVE_SCOPE_COUNTER = "deriveScope"
        internal const val WALK_COUNTER = "allprojectsWalk"
        internal const val SOURCE_FILES_OPENED_COUNTER = "sourceFilesOpened"
        internal const val CLASSPATH_FACTS_COUNTER = "classpathFacts"
        /** The working tree listed and filtered at configuration: once per build, however many tasks ask. */
        internal const val WORKTREE_LISTING_COUNTER = "worktreeListing"
        /** The working tree hashed where a capture starts: once per build, however many tasks capture. */
        internal const val WORKTREE_SNAPSHOT_COUNTER = "worktreeSnapshot"
        /** The trees gone through to tell which modules the tasks before a test read: twice per build, or per test task one with a condition of its own. */
        internal const val INPUT_TREES_COUNTER = "inputTrees"

        /** Where `yoriwakeExplain` writes the decision for a machine to read. */
        internal const val EXPLANATION_FILE = io.github.zeuspizza.yoriwake.gradle.report.EXPLANATION_FILE

        /** Whether Gradle configures only the projects the asked tasks need (`--configure-on-demand`, or its property). */
        internal fun isConfiguredOnDemand(project: Project): Boolean = project.gradle.startParameter.isConfigureOnDemand

        /** Why the plugin declines such a build, and what to do about it. */
        internal const val ON_DEMAND = "the build is configured on demand (--configure-on-demand, or " +
            "$ON_DEMAND_PROPERTY=true in gradle.properties), and predictive test selection has to see the whole " +
            "build configured before its tasks are listed; run with -D$ON_DEMAND_PROPERTY=false to record and select"

        /** The oldest Gradle the plugin runs on; below it the plugin declines. */
        internal const val MINIMUM_GRADLE = "8.14"


        /**
         * Plugins whose presence means this project has JVM tests worth selecting.
         * scripts/yoriwake.init.gradle.kts, the other entry point, attaches on the same list.
         */
        public val HOST_PLUGINS: List<String> = listOf(
            "java",
            "com.android.application",
            "com.android.library",
            "com.android.test",
            "com.android.dynamic-feature",
            "com.android.kotlin.multiplatform.library",
        )

        /** Attached through [attachWhenMultiplatform], not [HOST_PLUGINS]: it needs a condition. */
        public const val KOTLIN_MULTIPLATFORM_PLUGIN: String = "org.jetbrains.kotlin.multiplatform"

        /**
         * A multiplatform module's own main source directories, found by layout rather than
         * through KGP's extension. Every `<target>Main`, since a JVM half may live in an
         * intermediate source set such as `androidAndJvmMain`; non-JVM ones are harmless.
         */
        internal fun multiplatformSourceDirs(projectDir: File): List<File> =
            File(projectDir, "src").listFiles()
                ?.filter { it.isDirectory && it.name.endsWith("Main") }
                ?.flatMap { listOf(File(it, "kotlin"), File(it, "java")) }
                ?.filter { it.isDirectory }
                .orEmpty()

        /** The layout an ordinary JVM or Android module uses. */
        internal val CONVENTIONAL_SOURCE_DIRS = listOf("src/main/java", "src/main/kotlin")

        /**
         * The directories whose presence says this module has a JVM target. `jvmTest` counts too,
         * since JVM main sources may sit in an intermediate source set.
         */
        internal val MULTIPLATFORM_JVM_MARKERS = listOf("src/jvmMain", "src/jvmTest")

        /** Whether this multiplatform module has a JVM target, asked without KGP's extension. */
        internal fun hasJvmTarget(project: Project): Boolean =
            MULTIPLATFORM_JVM_MARKERS
                .any { File(project.projectDir, it).isDirectory }

        /**
         * Whether attaching to this multiplatform module can also scope it, so a module never
         * attaches without contributing its own packages. Used by scripts/yoriwake.init.gradle.kts.
         */
        public fun canAttachMultiplatform(project: Project): Boolean =
            hasJvmTarget(project) && multiplatformSourceDirs(project.projectDir).isNotEmpty()

        /** Whether `-Pyoriwake.disabled` is on for [project], as the plugin reads it. */
        public fun isDisabled(project: Project): Boolean = Settings.of(project).disabled

        /** Whether `-Pyoriwake.trial` is on for [project], as the plugin reads it. */
        public fun isTrial(project: Project): Boolean = Settings.of(project).trial

        /**
         * Registers the trial's tasks on [root]. [seen] answers every test task path the init script
         * saw, with whether it applied the plugin there; [buildDirs] each project's build directory.
         */
        public fun registerTrial(root: Project, seen: () -> Map<String, Boolean>, buildDirs: () -> List<String>) {
            TrialWiring.registerRoot(root, seen, buildDirs)
        }

        /** Registers `yoriwakeReplay` on [root]; the init script calls it, since every replayed build applies the plugin through it. */
        public fun registerReplay(root: Project) {
            io.github.zeuspizza.yoriwake.gradle.tasks.ReplayTask.register(root, root.cacheDir())
        }

        /** Registers a `yoriwakeTrial` on [root] that fails with [reason]. */
        public fun declineTrial(root: Project, reason: String) {
            TrialWiring.registerDeclined(root, reason)
        }

        /** The last resort when no branch base resolves: the working tree alone, a full run. */
        internal const val DEFAULT_BASE = "HEAD"

        /** The reason attached to [DEFAULT_BASE], in one place so every caller shows the remedy. */
        internal fun noBaseFound(): ChangeDetection.Base = ChangeDetection.Base(
            DEFAULT_BASE,
            // Safe and useless: nothing narrows. The usual cause is a CI checkout with a detached
            // HEAD, no upstream and no refs/remotes/origin/HEAD, on a branch not named main/master.
            "no branch base found, so the working tree only -- every run will be a full run until " +
                "you pass -P${Settings.BASE}=<ref> (in CI, the pull request base or the commit " +
                "you are comparing against)",
        )
    }
}

/** Configuration surface. Deliberately small: the plugin should be usable by applying it alone. */
public abstract class YoriwakeExtension {
    /** Set false to leave the build entirely alone — no scoping, no refusals, no selection. */
    public abstract val enabled: org.gradle.api.provider.Property<Boolean>

    /**
     * Tests selection must never skip, as globs: `alwaysRun.add("com.acme.FlakyTest")`.
     *
     * A name matches the class and everything in it; `com.acme.FlakyTest.oneMethod` pins just that
     * method; `*` inside a pattern matches anything. The equivalent for a single run is
     * `-Pyoriwake.alwaysRun=<glob>`, and in a test's own source `@Tag("yoriwake-always-run")`,
     * which needs nothing on the compile classpath. An entry `@` and an annotation's full name,
     * `alwaysRun.add("@org.testcontainers.junit.jupiter.Testcontainers")`, pins every test class
     * carrying it, directly, through a supertype or enclosing class, or as a meta-annotation. It can
     * only cause more tests to run.
     */
    public abstract val alwaysRun: org.gradle.api.provider.ListProperty<String>

    /**
     * Branches on which a run asked to select runs every test and records the map instead:
     * `fullRunBranches.add("main")`. Names match whole, and `*` matches any characters, so one
     * entry can list every release branch. A detached HEAD counts as a listed branch when that
     * branch, local or remote-tracking, contains it. It can only cause more tests to run.
     */
    public abstract val fullRunBranches: org.gradle.api.provider.ListProperty<String>

    /**
     * Runs every test once this many builds of a `Test` task have passed without a full run, so a gap
     * in the map cannot hide for longer: `fullRunEveryBuilds = 20`. A build is one execution of the
     * task; the count lives beside the map and travels with it. Unset by default.
     */
    public abstract val fullRunEveryBuilds: org.gradle.api.provider.Property<Int>

    /**
     * Runs every test once this many days have passed since the last full run of a `Test` task:
     * `fullRunEveryDays = 7`. Unset by default; with both set, whichever is reached first.
     */
    public abstract val fullRunEveryDays: org.gradle.api.provider.Property<Int>

    /**
     * Deprecated: use [pathIgnore], which keeps the protections this lacks; this is removed in a later
     * release.
     *
     * Files neither the tests nor the build ever read, as globs over paths relative to the root
     * project: `notReadByTests.addAll("*.md", "LICENSE")`. Paths match whole, and `*` matches any
     * characters, slashes included, so `docs` followed by a slash and a star is every file under
     * `docs`. A changed file one matches is no change, where it would otherwise force a full run.
     * Empty by default; an entry that names a file a test does read skips that test.
     */
    @Deprecated("Use pathIgnore, which keeps a path forcing when a build or a test reads it.")
    public abstract val notReadByTests: org.gradle.api.provider.ListProperty<String>

    /**
     * Paths no test reads, as Ant-style globs over paths relative to the root project, as Gradle's
     * `include` takes them: `pathIgnore.add("CHANGELOG.md")`, and `docs/` for everything under
     * `docs`. A changed path one matches leaves the change set, and every run that leaves one out
     * names it. Sources, resources and build files are never left out, nor is anything under a
     * `src` directory a default matches, and a test the map saw reading a path runs when it
     * changes. Empty by default; its entries are matched before the defaults [pathIgnoreDefaults] adds.
     */
    public abstract val pathIgnore: org.gradle.api.provider.ListProperty<String>

    /**
     * Build output on the test classpath that changes on every build with no test outcome depending
     * on it, such as a manifest or properties file stamped with the build time or the commit: globs
     * as [pathIgnore] takes them, over the root-relative path of a file in an output directory
     * (`build/resources/main/build.properties`) or of a jar entry (`build/libs/app.jar!/META-INF/MANIFEST.MF`).
     * A change to only such a file selects no test, even one that read it; every run that leaves
     * one out names it, with how many tests read it. Empty by default.
     */
    public abstract val stampedFiles: org.gradle.api.provider.ListProperty<String>

    /**
     * Compile-time constants of the build's own classes that change on every build with no test
     * outcome depending on them, such as Android's `BuildConfig` fields stamped with the build time
     * or the commit: `<class>#<field>` each (`com.example.BuildConfig#BUILD_TIME`), a `static final`
     * field or a Kotlin `const val`. When every constant whose value moved is declared, a class whose
     * only change is the values of declared constants, copied into it by the compiler, is no change:
     * the tests that executed it do not run for it. Every run that leaves one out names it, with how
     * many tests executed what it left out. Masked digests are recorded at the next capture. Empty by
     * default.
     */
    public abstract val stampedConstants: org.gradle.api.provider.ListProperty<String>

    /**
     * Whether README and release-notes files, Markdown and AsciiDoc files, docs-site sources
     * (`.mdx`, `mkdocs.yml`, `antora-playbook.yml`), API dumps (`.api` files under an `api`
     * directory), whatever lies under the root project's `docs` and `.github` directories, the files
     * of another build kept beside this one (a directory with its own settings file that this build
     * neither includes nor builds), and those of a Node project beside the build (a directory with
     * its own `package.json` that is no project) are ignored as [pathIgnore] entries without being
     * listed. A path one matches is also kept unless the map recorded every test JVM's reads, and
     * whenever the test task declares an input file of its own under the root. On by default:
     * `pathIgnoreDefaults = false` turns them off.
     */
    public abstract val pathIgnoreDefaults: org.gradle.api.provider.Property<Boolean>

    /**
     * Whether the files of a Node project beside the build, which the defaults leave out, also stay
     * whenever a compiled test class names `node`: for a test that runs `node` on a script in the
     * project, which then reads a changed file. Off by default, since `node` is part of many names
     * (`nodes`, `nodeId`) and would keep most such projects.
     */
    public abstract val pathIgnoreNodeStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Environment variables compared between the run that recorded the map and a selecting run, as
     * names in which `*` matches any characters: `environmentInclude.add("DB_MODE")`. `TZ`, `LANG`
     * and `LC_ALL` are always compared. A listed variable whose value differs makes the run run
     * every test and record the map again. Only a digest of each value is stored, salted per map,
     * and the map travels wherever its cache does: list a secret in [secretNames] too.
     */
    public abstract val environmentInclude: org.gradle.api.provider.ListProperty<String>

    /**
     * System properties of the test task left out of that comparison, as names in which `*` matches
     * any characters: `systemPropertyIgnore.add("build.number")`. For a property whose value changes
     * on every build, which would otherwise make every selecting run run everything.
     */
    public abstract val systemPropertyIgnore: org.gradle.api.provider.ListProperty<String>

    /**
     * Names whose values are secret, in which `*` matches any characters: environment variables,
     * system properties, options such as an agent's, and files by their path from the root project,
     * where `*` stays within a directory: `secretNames.addAll("DATABASE_URL", "local.properties")`. The map then holds no digest of such a
     * value that whoever reads it could test a guess against: only whether it is set, or, with
     * `YORIWAKE_FINGERPRINT_KEY` in the environment, a digest that takes that key to compare. Without
     * the key a changed value of a listed name runs no test. Names that read as a secret's
     * (`password`, `token`, `api key`) are kept under the key without being listed.
     */
    public abstract val secretNames: org.gradle.api.provider.ListProperty<String>

    /**
     * Paths a `Test` task's tests depend on in ways coverage cannot see (a compose file handed to a
     * container, migrations a database runs), as `task=glob` entries: `dependsOn("integrationTest",
     * "/docker/compose.yml")`. Globs are Ant-style, relative to this project or to the root project with a
     * leading `/`. A changed path an entry matches runs that task in full, or, for an entry
     * `task=glob{pattern,...}`, only the tests the patterns name, as `alwaysRun` names them. It can
     * only cause more tests to run. A single test declares the same with
     * `@Tag("yoriwake-depends-on:<glob>")`.
     */
    public abstract val dependsOn: org.gradle.api.provider.ListProperty<String>

    /**
     * Records a suite that runs its tests in parallel inside one JVM by running them one at a time
     * on a recording run, so it can be selected on: `recordSequentially = true`, or
     * `-Pyoriwake.recordSequentially` for one invocation. Recording runs take longer; selecting runs
     * keep the suite's own scheduling. Off by default, and such a suite is then never selected on.
     */
    public abstract val recordSequentially: org.gradle.api.provider.Property<Boolean>

    /** Declares that every test of the `Test` task [task] depends on the paths [glob] matches. */
    public fun dependsOn(task: String, glob: String) {
        dependsOn.add("$task=$glob")
    }

    /**
     * Declares that the tests of the `Test` task [task] that [tests] name (a class, `Class.method`,
     * or a glob over names) depend on the paths [glob] matches: a change to one runs them, not the
     * whole task.
     */
    public fun dependsOn(task: String, glob: String, vararg tests: String) {
        // Joined into one entry, so a pattern holding the entry's own separators would split silently.
        tests.firstOrNull { pattern -> pattern.any { it in ",{};=" } }?.let {
            throw org.gradle.api.InvalidUserDataException(
                "[yoriwake] dependsOn(\"$task\", \"$glob\", ...) has a test pattern, '$it', holding one of `,{};=`, which no " +
                    "test name holds."
            )
        }
        dependsOn.add(if (tests.isEmpty()) "$task=$glob" else "$task=$glob{${tests.joinToString(",")}}")
    }

    /**
     * Above this many changed paths, a selecting run runs every test without analysing the change:
     * a change that size (a rename across packages, a formatter run) selects almost everything or
     * forces a full run anyway. 5,000 by default; 1 or more.
     */
    public abstract val largeChangeThreshold: org.gradle.api.provider.Property<Int>

    /**
     * Lets a selecting run of a plain JUnit 4 task (`useJUnit()`) leave out whole test classes:
     * `narrowPlainRunners = true`, or `-Pyoriwake.narrowPlainRunners` for one invocation. A class is
     * left out only when its runner runs exactly its own methods and none of them can reach the
     * change. Off by default, and such a task then runs every test when it selects. TestNG is not
     * covered yet.
     */
    public abstract val narrowPlainRunners: org.gradle.api.provider.Property<Boolean>

    /**
     * Lets a selecting run narrow a commit that only bumps library versions:
     * `narrowDependencies = true`, or `-Pyoriwake.narrowDependencies` for one invocation. A version
     * catalog value or a `group:name:version` notation in a module's `dependencies` block that
     * changes nothing but the version is accepted; the resolved classpath, compared with the one the
     * map recorded, says which libraries moved, and the tests whose JVM reached their jars run. Any
     * other build change, a new library on the classpath, a changed classpath order and a version a
     * plugin or the build logic also reads still run everything. Off by default.
     */
    public abstract val narrowDependencies: org.gradle.api.provider.Property<Boolean>

    /**
     * Lets a selecting run narrow an edit that changes only comments, blank lines or line breaks:
     * `narrowLineOnlyChanges = true`, or `-Pyoriwake.narrowLineOnlyChanges` for one invocation. A
     * changed source whose compiled classes match the map's line digests, which leave out line
     * numbers and nothing else, selects only the tests whose JVM could have seen a line number or
     * read the class or source file from then on. Off by default.
     */
    public abstract val narrowLineOnlyChanges: org.gradle.api.provider.Property<Boolean>

    /**
     * Lets a selecting run leave out an untracked file the recording saw and no test JVM read, such as
     * a log the tests write into the source tree: `testWrittenPathsUnread = true`, or
     * `-Pyoriwake.testWrittenPathsUnread` for one invocation. Without it such a file runs every test
     * whenever it changed. A test that only asks whether the file exists, or that reads it only once
     * it is there, can be skipped. Off by default.
     */
    public abstract val testWrittenPathsUnread: org.gradle.api.provider.Property<Boolean>

    /**
     * Whether a selecting run leaves out a changed `.java`, `.kt`, `.groovy` or `.scala` file git tracks
     * that lies in no source set, such as a `.jbang/` script: `looseSourcesUnread = true`, or
     * `-Pyoriwake.looseSourcesUnread` for one invocation. Without it such a file runs every test. A
     * file a class or a build script names stays in the change set, and the tests from a recorded read
     * of it on run.
     *
     * Off by default, since a test that only asks whether the file exists or how big it is, or
     * that the file reaches through a convention plugin, a container or a server, is skipped.
     */
    public abstract val looseSourcesUnread: org.gradle.api.provider.Property<Boolean>

    /**
     * Has a selecting run start with the JUnit Jupiter tests most likely to fail for the change: those
     * whose recorded coverage reaches it, the shortest first. `failFastOrder = true`, or
     * `-Pyoriwake.failFastOrder` for one invocation. The same tests run. Set to `false`, no invocation
     * turns it on, which keeps the order of a suite that depends on it. Off when not set.
     */
    public abstract val failFastOrder: org.gradle.api.provider.Property<Boolean>

    /**
     * How many changed lines of this project `yoriwakeChangedCoverage` accepts that no recorded test
     * executes, before it fails the build: `maxUncoveredChangedLines = 0`, or
     * `-Pyoriwake.maxUncoveredChangedLines=0` for every project. It counts only lines a recording of the
     * checked-out commit shows no test executes, never one the map cannot tell of. Unset by default, and
     * the report then never fails the build.
     */
    public abstract val maxUncoveredChangedLines: org.gradle.api.provider.Property<Int>

    /**
     * Gives the build's own JaCoCo report, on a run that leaves tests out, what those tests covered when the
     * map was recorded, for every class whose bytes are still the same: `carryCoverage = true`, or
     * `-Pyoriwake.carryCoverage` for one invocation. A recording has to run with it too. The carried part
     * is a file and a JaCoCo session of its own. JaCoCo then stays on where a run narrows. Off by default.
     */
    public abstract val carryCoverage: org.gradle.api.provider.Property<Boolean>

    /**
     * Adds the tests a selecting run leaves out to the build's own JUnit XML report, as skipped tests under the
     * names they have when they run: `reportDeselected = true`, or `-Pyoriwake.reportDeselected` for one
     * invocation. It raises the report's `tests` and `skipped` counts and changes nothing that runs. Off
     * by default.
     */
    public abstract val reportDeselected: org.gradle.api.provider.Property<Boolean>

    /**
     * After a run whose tests were named with `--tests`, says that other recorded tests ran the changed classes
     * too, and how to have yoriwake choose. `namedTestsHint = false`, or `-Pyoriwake.namedTestsHint=false`
     * for one invocation, turns the line off. It changes nothing else. On by default.
     */
    public abstract val namedTestsHint: org.gradle.api.provider.Property<Boolean>

    /**
     * Trusts no list of the classes the test JVMs loaded, and makes a recording keep none:
     * `loadedClassesStrict = true`, or `-Pyoriwake.loadedClassesStrict` for one invocation. Without
     * the list, a change to a class no test executes runs every test instead of none, which a class
     * only a process outside the test JVMs loads (a server the tests start and call) needs. Off by
     * default.
     */
    public abstract val loadedClassesStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Stops honouring the build's `normalization { runtimeClasspath { ... } }` when judging a change:
     * `normalizationStrict = true`, or `-Pyoriwake.normalizationStrict` for one invocation. A classpath
     * file or jar manifest attribute the normalization ignores then counts as a change, for a test
     * that reads and asserts on it; [stampedFiles] still leaves out what it lists. Off by default.
     */
    public abstract val normalizationStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Judges every native library a test JVM loads as unreviewed: `nativeReviewedStrict = true`, or
     * `-Pyoriwake.nativeReviewedStrict` on a recording. Each load then runs every later test in its
     * JVM after any change, for a reviewed library handed a class file, a jar or a file the build
     * generates as data, or reached past what its review covers. Takes effect from the next recording. Off by default.
     */
    public abstract val nativeReviewedStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Drops the exemption an edited test class nothing else names has: `editedTestClassStrict = true`,
     * or `-Pyoriwake.editedTestClassStrict` for one invocation. Such an edit then runs every test of
     * its JVM, for a test class a dependency's listener, filter or class orderer is handed during
     * discovery, or that a dependency's class names. Off by default.
     */
    public abstract val editedTestClassStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Counts every other module's changed file as a change for this project's tests:
     * `otherModulesStrict = true`, or `-Pyoriwake.otherModulesStrict` for one invocation. A source,
     * build script or other file of a module the test task neither loads nor names is then no longer
     * left out, for a test that reaches it by joined names, a tree walk or the repository root. Off
     * by default.
     */
    public abstract val otherModulesStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Runs this project's test task again on each further edit of another module's class source, where a test of the
     * last run started: `secondEditStrict = true`, or `-Pyoriwake.secondEditStrict` for one invocation. For a test
     * that reads such a source without naming its path, which Gradle else finds up to date after a second edit in
     * the same checkout. [otherModulesStrict] covers it too. Off by default.
     */
    public abstract val secondEditStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Counts a change to a tracked IDE file (under `.idea`, `.vscode` or `.fleet`, or a `*.iml`
     * file) as any other file's: `ideStateStrict = true`, or `-Pyoriwake.ideStateStrict` for one
     * invocation. For a test that reads a committed one; an untracked one is still no change. Off by
     * default.
     */
    public abstract val ideStateStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Compares every classpath file, and every tracked file a test opens by its path, by its bytes,
     * one git checks out with `\r\n` too: `lineEndingsStrict = true`, or
     * `-Pyoriwake.lineEndingsStrict` for one invocation. For a test that asserts a file's exact bytes, where a map or selection record moves between
     * checkouts with other line endings. Set it on the runs that record too. Off by default.
     */
    public abstract val lineEndingsStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Runs every test of a selecting run whose test JVM starts with a Java agent besides yoriwake's,
     * JaCoCo's and the reviewed ones: `javaAgentStrict = true`, or `-Pyoriwake.javaAgentStrict` for one invocation. Such an
     * agent can rewrite JDK methods unseen. Set it on the runs that record too. Off by default.
     */
    public abstract val javaAgentStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Tells apart a JUnit launcher another one's discovery starts, which then runs all its tests, and
     * runs every test of a selecting run whose build switches JUnit Platform listeners off, yoriwake's
     * included: `nestedLauncherStrict = true`, or `-Pyoriwake.nestedLauncherStrict` for one
     * invocation. Set it on the runs that record too. Off by default.
     */
    public abstract val nestedLauncherStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Runs every test of a selecting run whose build wraps the test task's actions, which hides what
     * runs after yoriwake's last one: `wrappedActionsStrict = true`, or
     * `-Pyoriwake.wrappedActionsStrict` for one invocation. Set it on the runs that record too. Off by
     * default.
     */
    public abstract val wrappedActionsStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Counts by content each file under a build directory that the recording saw a test open by its
     * path, off the test classpath: `buildOutputStrict = true`, or `-Pyoriwake.buildOutputStrict` for
     * one invocation. For a test that reads a generated fixture there. Set it on the runs that record
     * too. Off by default.
     */
    public abstract val buildOutputStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Records a read through a bind mount or drive alias of a directory inside the project under the
     * file's own path: `aliasReadsStrict = true`, or `-Pyoriwake.aliasReadsStrict` for one invocation.
     * For tests that reach generated classpath files that way. Set it on the runs that record too. Off
     * by default.
     */
    public abstract val aliasReadsStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Compares every argument of the test JVM with the ones the map was recorded with, not only its
     * system properties, and the variables the JVM takes options from (`JAVA_TOOL_OPTIONS`,
     * `JDK_JAVA_OPTIONS`, `_JAVA_OPTIONS`): `jvmArgumentsStrict = true`, or
     * `-Pyoriwake.jvmArgumentsStrict` for one invocation. A selecting run that differs runs every test.
     * Set it on the runs that record too. Off by default.
     */
    public abstract val jvmArgumentsStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Compares the machine's own time zone where the build sets none for the test JVM (`TZ`,
     * `-Duser.timezone`): `zoneAndLocaleStrict = true`, or `-Pyoriwake.zoneAndLocaleStrict` for one
     * invocation. A selecting run on a machine in another one than the recording's runs every test. Set
     * it on the runs that record too. Off by default.
     */
    public abstract val zoneAndLocaleStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Compares every environment variable the recording's tests read by name, listed in
     * [environmentInclude] or not: `environmentReadsStrict = true`, or
     * `-Pyoriwake.environmentReadsStrict` for one invocation. A selecting run where one differs runs
     * every test, so a variable the tests read must not differ between builds. Set it on the runs that
     * record too. Off by default.
     */
    public abstract val environmentReadsStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Compares the test JVM's environment again once the `doFirst` actions the build adds to the test
     * task have run, for a system property, variable or JVM option set there:
     * `doFirstEnvironmentStrict = true`, or `-Pyoriwake.doFirstEnvironmentStrict` for one invocation. A
     * selecting run that differs then runs every test. Set it on the runs that record too. Off by
     * default.
     */
    public abstract val doFirstEnvironmentStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Has a complement run compare, with the selecting run it completes, the test JVM's working
     * directory, the variables the tests read by name and the untracked files they read by path:
     * `complementStampStrict = true`, or `-Pyoriwake.complementStampStrict` for one invocation. Where
     * one differs the complement runs every test. Set it on both runs. Off by default.
     */
    public abstract val complementStampStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Counts a test's query of a file's size, time, type, access or existence as a read of the file:
     * `attributeReadsStrict = true`, or `-Pyoriwake.attributeReadsStrict` for one invocation. For tests
     * that check a class or classpath file without opening it. Set it on the runs that record too. Off
     * by default.
     */
    public abstract val attributeReadsStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Counts code let into the JDK's class- or library-loading internals as having touched every class from
     * there: `jdkInternalsStrict = true`, or `-Pyoriwake.jdkInternalsStrict` for one invocation. For tests
     * that reach a class by reflection into them, or through a class defined into a JDK package. Set it on
     * the runs that record too. Off by default.
     */
    public abstract val jdkInternalsStrict: org.gradle.api.provider.Property<Boolean>

    /**
     * Turns on every setting that closes a known gap and needs no input: `strict = true`, or
     * `-Pyoriwake.strict` (in the root `gradle.properties`, for every project) for one invocation.
     * Each such setting the build sets itself keeps its value; later releases add theirs. Off by
     * default.
     */
    public abstract val strict: org.gradle.api.provider.Property<Boolean>

    init {
        @Suppress("LeakingThis")
        enabled.convention(true)
        recordSequentially.convention(false)
        @Suppress("LeakingThis")
        largeChangeThreshold.convention(io.github.zeuspizza.yoriwake.gradle.change.LargeChange.DEFAULT_THRESHOLD)
        @Suppress("LeakingThis")
        narrowPlainRunners.convention(false)
        @Suppress("LeakingThis")
        narrowDependencies.convention(false)
        @Suppress("LeakingThis")
        narrowLineOnlyChanges.convention(false)
        @Suppress("LeakingThis")
        testWrittenPathsUnread.convention(false)
        looseSourcesUnread.convention(false)
        @Suppress("LeakingThis")
        namedTestsHint.convention(true)
        @Suppress("LeakingThis")
        carryCoverage.convention(false)
        @Suppress("LeakingThis")
        reportDeselected.convention(false)
        @Suppress("LeakingThis")
        pathIgnoreDefaults.convention(true)
        @Suppress("LeakingThis")
        pathIgnoreNodeStrict.convention(false)
        @Suppress("LeakingThis")
        loadedClassesStrict.convention(false)
        @Suppress("LeakingThis")
        normalizationStrict.convention(false)
        @Suppress("LeakingThis")
        nativeReviewedStrict.convention(false)
        @Suppress("LeakingThis")
        editedTestClassStrict.convention(false)
        @Suppress("LeakingThis")
        otherModulesStrict.convention(false)
        @Suppress("LeakingThis")
        secondEditStrict.convention(false)
        @Suppress("LeakingThis")
        ideStateStrict.convention(false)
        @Suppress("LeakingThis")
        lineEndingsStrict.convention(false)
        @Suppress("LeakingThis")
        javaAgentStrict.convention(false)
        @Suppress("LeakingThis")
        nestedLauncherStrict.convention(false)
        @Suppress("LeakingThis")
        wrappedActionsStrict.convention(false)
        @Suppress("LeakingThis")
        buildOutputStrict.convention(false)
        @Suppress("LeakingThis")
        aliasReadsStrict.convention(false)
        @Suppress("LeakingThis")
        jvmArgumentsStrict.convention(false)
        @Suppress("LeakingThis")
        zoneAndLocaleStrict.convention(false)
        @Suppress("LeakingThis")
        environmentReadsStrict.convention(false)
        complementStampStrict.convention(false)
        @Suppress("LeakingThis")
        doFirstEnvironmentStrict.convention(false)
        @Suppress("LeakingThis")
        attributeReadsStrict.convention(false)
        @Suppress("LeakingThis")
        jdkInternalsStrict.convention(false)
        @Suppress("LeakingThis")
        strict.convention(false)
    }
}

/**
 * Makes each setting `strict` covers that has an extension property take its closing value when
 * not set, with `strict` on: `-Pyoriwake.strict` over the extension's own. A value the build sets,
 * by the property or its `-P` form, wins; every reader sees the result through the property.
 */
internal fun followStrict(project: Project, extension: YoriwakeExtension, settings: Settings) {
    val strict = project.provider { settings.strict ?: extension.strict.getOrElse(false) }
    @Suppress("UNCHECKED_CAST")
    SettingsCatalog.COVERED_BY_STRICT.forEach { entry ->
        val name = entry.extension ?: return@forEach
        val property = YoriwakeExtension::class.java.getMethod("get" + name.replaceFirstChar(Char::uppercase))
            .invoke(extension) as org.gradle.api.provider.Property<Any>
        property.convention(strict.map { SettingsCatalog.unset(entry as SettingsCatalog.Entry<Any?>, it)!! })
    }
}
