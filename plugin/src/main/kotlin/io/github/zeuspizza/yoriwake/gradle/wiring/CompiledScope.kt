package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.bytecode.InstrumentationScope
import io.github.zeuspizza.yoriwake.gradle.facts.BuildMemo
import io.github.zeuspizza.yoriwake.gradle.facts.ProjectFacts
import io.github.zeuspizza.yoriwake.gradle.facts.anyCase
import io.github.zeuspizza.yoriwake.gradle.facts.LateFiles
import io.github.zeuspizza.yoriwake.gradle.facts.earlyFiles
import io.github.zeuspizza.yoriwake.gradle.facts.pathsIn
import io.github.zeuspizza.yoriwake.gradle.facts.projectFacts
import org.gradle.api.Action
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.plugins.JavaPlugin
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.testing.Test
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import java.io.File

/**
 * Widens the JaCoCo scope yoriwake configured to the packages of the compiled classes on the test
 * classpath, as the test task starts. The scope is derived from the sources before the build
 * generates any, so without this the classes of a package only generated sources declare read as
 * uncovered in a build that covers them. The test JVMs are not started yet, and Gradle builds
 * JaCoCo's agent argument from this extension when they are.
 *
 * What it adds follows from the class files on the test classpath, an input of the task already.
 * Which project a file of it comes from is told as the build is configured, never by resolving
 * another classpath here: that would start a transform of a jar the build has not made yet.
 */
internal class CompiledScope(
    private val mapDir: File,
    /** The includes yoriwake set; null when the build set its own, which are never widened. */
    private val derived: List<String>?,
    private val jacoco: JacocoTaskExtension?,
    /** Whether [jacoco]'s includes are still the ones yoriwake set, once the build is configured. */
    private val untouched: Provider<Boolean>,
    /** Told that the task runs, before any other action of yoriwake's touches a file beside the map. */
    private val running: Provider<RunningTasks>,
) : Action<Task> {

    /** The modules that may have output on the test classpath; null when they could not be told. */
    private var modules: List<Module>? = null

    /** Modules of the task's suite, where its classpath could not be listed early: a transform may hide one. */
    private var unsure: Set<String> = emptySet()

    /**
     * A module by its path, with its build directory and where its main classes are compiled, null
     * when the build could not say. [jars] are those of its own that lie elsewhere; [behind] says it is
     * on the classpath through a transform, whose output names no module.
     */
    internal class Module(
        val path: String,
        val buildDir: File,
        val classes: List<File>?,
        val jars: Set<File> = emptySet(),
        val behind: Boolean = false,
    )

    override fun execute(task: Task) {
        val test = task as Test
        // Nothing this run records is kept then, as where another build runs the task too.
        runCatching { running.get().begin(mapDir) }
            .onFailure { test.logger.info("[yoriwake] ${test.path}: that it runs could not be noted beside the map ($it)") }
        val compiled = runCatching {
            val present = onClasspath(checkNotNull(modules) { "its modules are not known" }, test.classpath.files)
            present.filter { it.classes == null }.takeIf { it.isNotEmpty() }?.let { unlisted ->
                warn(test, "where ${unlisted.joinToString { it.path }} compiles its main classes is not known")
            }
            (unsure - present.map { it.path }.toSet()).takeIf { it.isNotEmpty() }?.let { hidden ->
                warn(test, "whether ${hidden.sorted().joinToString()} is on its classpath is not known")
            }
            InstrumentationScope.compiled(present.flatMap { it.classes.orEmpty() })
        }.onFailure { warn(test, it.toString()) }.getOrNull()
        runCatching { StartScope.begin(mapDir, compiled?.packages.orEmpty()) }
            .onFailure { test.logger.info("[yoriwake] ${test.path}: the scope its test JVMs start with could not be recorded ($it)") }
        if (compiled != null) runCatching { widen(test, compiled) }.onFailure { warn(test, it.toString()) }
    }

    private fun widen(test: Test, compiled: InstrumentationScope.Compiled) {
        val includes: List<String>? = jacoco?.includes
        if (jacoco == null || derived == null || includes != derived || !untouched.getOrElse(false)) return
        val widened = InstrumentationScope.widened(derived, compiled) ?: return
        if (widened.sumOf { it.length + 1 } > MAX_INCLUDES) {
            test.logger.warn(
                "[yoriwake] ${test.path}: its compiled classes are in more packages than a command line may hold, so " +
                    "JaCoCo covers those the sources declare; name the others in `includes` on the task's `jacoco` extension"
            )
            return
        }
        jacoco.includes = widened
    }

    private fun warn(test: Test, why: String) =
        test.logger.warn("[yoriwake] ${test.path}: could not add the compiled packages to JaCoCo's scope ($why)")

    companion object {
        /** Windows takes 32,767 characters for a process's command line, which Gradle starts without a shell. */
        const val MAX_INCLUDES = 16_000

        /** Registered after every other action of yoriwake's on [test], so that it runs before them. */
        fun register(project: Project, test: Test, mapDir: File, scope: ScopeOutcome, memo: BuildMemo?) {
            val jacoco = test.extensions.findByName("jacoco") as? JacocoTaskExtension
            val derived = (scope as? ScopeOutcome.Applied)?.patterns
            // By identity: a build that sets the same packages itself has still set them. One that edits
            // the list in place no longer holds what [derived] says.
            val given: List<String>? = jacoco?.includes
            val untouched = project.provider { derived != null && jacoco?.includes === given }
            val action = CompiledScope(mapDir, derived, jacoco, untouched, RunningTasks.of(project).also(test::usesService))
            test.doFirst(YORIWAKE_ACTION, action)
            val facts = projectFacts(project, memo)
            // Once every task is configured, and before the configuration cache stores the action.
            project.gradle.taskGraph.whenReady { graph ->
                if (graph.hasTask(test)) runCatching { action.tell(project, test, facts) }
            }
        }

        /**
         * The modules with what tells their main output on [test]'s classpath. Where they compile it is
         * asked only of those that may be on it, since that may configure the tasks compiling it: of
         * every module when the classpath cannot be listed before the tasks it depends on ran.
         */
        private fun CompiledScope.tell(project: Project, test: Test, facts: ProjectFacts) {
            val main = facts.moduleDirs.mapNotNull { (dir, path) ->
                facts.sourceSets[dir]?.firstOrNull { it.name == SourceSet.MAIN_SOURCE_SET_NAME }?.let { path to it }
            }.toMap()
            val all = facts.buildDirs.map { (path, dir) -> Module(path, File(dir), emptyList()) }
            val buildPath = project.rootProject.buildTreePath
            val late = mutableListOf<LateFiles>()
            val early = earlyFiles(test.classpath, late = late, now = facts.readsNow)
            val told = early != null && late.isEmpty()
            val resolved = runCatching { resolvedModules(project, test, buildPath) }.getOrDefault(emptySet())
            val behind = early?.projects?.pathsIn(buildPath).orEmpty()
            val placed = early?.let { onClasspath(all, it.files) }.orEmpty().mapTo(mutableSetOf()) { it.path }
            val named = if (!told) null else placed + resolved + behind + project.path
            if (!told) unsure = (resolved - placed - behind).filterTo(mutableSetOf()) { it in main }
            modules = all.map { module ->
                val set = main[module.path]?.takeIf { named == null || module.path in named }
                    ?: return@map Module(module.path, module.buildDir, emptyList(), behind = module.path in behind)
                // One that cannot be read before a task of the build ran must not cost the others theirs.
                val classes = runCatching { earlyFiles(set.classes, now = true)?.files?.toList() }.getOrNull()
                val jars = if (module.path in resolved - placed - behind) jarsOf(project, module) else emptySet()
                Module(module.path, module.buildDir, classes, jars, module.path in behind)
            }
        }

        /** The files [module] gives those that run on it, by the paths its tasks will write them to. */
        private fun jarsOf(project: Project, module: Module): Set<File> = runCatching {
            project.project(module.path).configurations.findByName(JavaPlugin.RUNTIME_ELEMENTS_CONFIGURATION_NAME)
                ?.let { earlyFiles(it.outgoing.artifacts.files, now = true) }?.files?.mapTo(mutableSetOf(), File::getAbsoluteFile)
        }.getOrNull().orEmpty()

        /**
         * The projects of this build that [test]'s suite runs on, wherever their jars lie. Read off the
         * dependency graph, which makes no file. None when no configuration is known for the suite:
         * resolving others now would fail a build that still adds to them.
         */
        private fun resolvedModules(project: Project, test: Test, buildPath: String): Set<String> {
            val suite = suiteClasspath(project, test) ?: return emptySet()
            return suite.incoming.resolutionResult.allComponents.mapNotNull { it.id as? ProjectComponentIdentifier }
                .filter { it.build.buildPath == buildPath }.mapTo(mutableSetOf()) { it.projectPath }
        }

        /** The configuration of [test]'s own runtime classpath: its source set's, or the one its name gives, as Android's and Kotlin's. */
        private fun suiteClasspath(project: Project, test: Test): Configuration? {
            val sourceSets = project.extensions.findByType(SourceSetContainer::class.java)
                ?.filter { it.output.classesDirs === test.testClassesDirs }?.map { it.runtimeClasspathConfigurationName }.orEmpty()
            val named = listOf(test.name, test.name.removePrefix("test").replaceFirstChar(Char::lowercase)).map { it + "RuntimeClasspath" }
            return (sourceSets + named).firstNotNullOfOrNull { name -> project.configurations.findByName(name)?.takeIf { it.isCanBeResolved } }
        }

        /**
         * Those of [modules] with a file on [classpath]: the one whose jar it is, wherever it lies, or
         * else the one whose build directory holds it, the innermost where one holds another's.
         */
        internal fun onClasspath(modules: List<Module>, classpath: Collection<File>): List<Module> {
            val jars = modules.flatMap { module -> module.jars.map { it to module.path } }.toMap()
            // Looked up, never compared one by one: every test task asks it of its whole classpath.
            val buildDirs = modules.groupBy({ File(anyCase(it.buildDir.path)) }, { it.path })
            val holding = classpath.map(File::getAbsoluteFile).flatMapTo(mutableSetOf()) { file ->
                jars[file]?.let { return@flatMapTo listOf(it) }
                generateSequence(File(anyCase(file.path))) { it.parentFile }.firstNotNullOfOrNull { buildDirs[it] }.orEmpty()
            }
            return modules.filter { it.behind || it.path in holding }
        }
    }
}
