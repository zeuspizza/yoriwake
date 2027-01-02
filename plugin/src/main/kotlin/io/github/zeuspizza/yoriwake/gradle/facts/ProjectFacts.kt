package io.github.zeuspizza.yoriwake.gradle.facts

import io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin
import io.github.zeuspizza.yoriwake.gradle.change.ForcingPaths
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import io.github.zeuspizza.yoriwake.gradle.wiring.buildLogicDirs
import io.github.zeuspizza.yoriwake.gradle.wiring.includedBuildDirs
import org.gradle.api.Project
import org.gradle.api.file.FileCollection
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSetContainer
import java.io.File

// Build-wide facts read once per build, for derivations that must not depend on evaluation
// order.

/**
 * Everything a build-wide derivation needs from every project, read once per build at
 * `projectsEvaluated` so the result does not depend on evaluation order.
 */
internal class ProjectFacts(
    val moduleDirs: Map<String, String>,
    val buildDirs: Map<String, String>,
    val sourceDirs: List<File>,
    /**
     * Every source set's directories, tests and resources included. Only names where a forcing
     * path lies; [sourceDirs] stays main-only because the instrumentation scope is derived from it.
     */
    val allSourceDirs: List<File>,
    /** Gradle path to the project's build file, repository-relative, whether or not it exists. */
    val buildFiles: Map<String, String> = emptyMap(),
    /**
     * Module directory to its source sets, for each project whose source sets Gradle reports in
     * full: one with a source set container and no Android or Kotlin Multiplatform plugin.
     */
    val sourceSets: Map<String, List<SourceSetFacts>> = emptyMap(),
    /**
     * Those of [sourceDirs] whose packages the compiled classes also tell: the main ones of the
     * modules of [sourceSets].
     */
    val compiledSourceDirs: Set<File> = emptySet(),
    /** The directories of the projects with an Android or Kotlin Multiplatform plugin, whose source trees [allSourceDirs] may miss. */
    val unreported: Set<String> = emptySet(),
    /** The directories of the builds this one includes, at any depth, repository-relative. */
    private val includedBuildDirs: () -> List<String> = { emptyList() },
    private val rootDir: File,
    private val lookups: TaskLookups,
    /** Whether any value may be computed while the build is configured ([keepsNoEntry]). */
    val readsNow: Boolean = false,
    private val readingTree: () -> Unit = {},
) {
    /** Without the root's own, which every file lies in. */
    val moduleDirectories: ModuleDirectories by lazy {
        ModuleDirectories.of(rootDir, moduleDirs.keys, readingTree)
    }

    /** The [dependencyClosure] of every test task, told together. */
    val closures: DependencyClosures by lazy { DependencyClosures(moduleDirectories, lookups, readsNow) }

    /** [allSourceDirs], and [buildDirs] with [buildOutput], by their paths from the root: told once per build, as every test task asks for them. */
    val sourceDirPaths: List<String> by lazy { ForcingPaths.sourceDirs(rootDir, allSourceDirs) }

    /**
     * Those of [sourceDirPaths] a source is compiled from that are no `src/<set>/<language>`, which a path tells
     * by itself: none in most builds, and every test task stores them. Not a resource directory, nor what a build generates.
     */
    val ownSourceRoots: List<String> by lazy {
        val resources = sourceSets.values.flatten().flatMapTo(HashSet()) { it.resourceDirs }
        val built = buildOutput.map { "$it/" }
        sourceDirPaths.filter { path -> path !in resources && !CONVENTIONAL_ROOT.containsMatchIn(path) && built.none(path::startsWith) }
    }
    val excludedPaths: List<String> by lazy { (WorkingTree.excluded(rootDir, buildDirs.values) + buildOutput).distinct() }

    /**
     * The directories whose untracked files are no change, ignored by git or not: those of [buildDirs]
     * and the root's `.gradle`, and `build` and `.gradle` of `buildSrc` and of each included build.
     * Told by place and never by name, as a fixture may hold a directory named `build`.
     */
    val buildOutput: List<String> by lazy {
        val logic = includedBuildDirs() + "buildSrc"
        val modules = moduleDirs.keys + logic
        // Only those below a module's `src`: a build adds what it generates below `build` as a source directory too.
        val conventional = modules.mapTo(mutableSetOf()) { "$it/src".trimStart('/') }
        val sources = sourceDirPaths.filter { path -> generateSequence(path) { it.substringBeforeLast('/', "").ifEmpty { null } }.any(conventional::contains) }
        fun at(paths: Collection<String>) = paths.map { File(rootDir, it).path }
        WorkingTree.buildOutput(
            rootDir, buildDirs.values + at(logic.flatMap { listOf("$it/build", "$it/.gradle") } + ".gradle"), at(modules), at(sources),
        )
    }

    private companion object {
        val CONVENTIONAL_ROOT = Regex("""(^|/)src/[^/]+/(java|kotlin|groovy|scala)$""")
    }

    /** Module directory to its source sets' names, for the projects of [sourceSets]. */
    val sourceSetNames: Map<String, Set<String>> get() = sourceSets.mapValues { (_, sets) -> sets.mapTo(mutableSetOf()) { it.name } }
}

/**
 * A source set's source directories (repository-relative), its [resourceDirs] among them, and its
 * output, read only when asked: resolving the output may configure the compile tasks that produce it.
 */
internal class SourceSetFacts(
    val name: String,
    val sourceDirs: List<String>,
    val output: FileCollection,
    val resourceDirs: List<String> = emptyList(),
    /** The part of [output] that holds compiled classes. */
    val classes: FileCollection,
)

/** [ProjectFacts] for this build, computed once and keyed by the root it was read from. */
internal fun projectFacts(project: Project, memo: BuildMemo?): ProjectFacts {
    val walk = {
        val moduleDirs = mutableMapOf<String, String>()
        val buildDirs = mutableMapOf<String, String>()
        val sourceDirs = mutableListOf<File>()
        val allSourceDirs = mutableListOf<File>()
        val buildFiles = mutableMapOf<String, String>()
        val sourceSetFacts = mutableMapOf<String, List<SourceSetFacts>>()
        val compiledSourceDirs = mutableSetOf<File>()
        val unreported = mutableSetOf<String>()
        project.rootProject.allprojects.forEach { candidate ->
            buildFiles[candidate.path] = candidate.buildFile.relativeTo(project.rootDir).invariantSeparatorsPath
            moduleDirs[
                candidate.projectDir.relativeTo(project.rootDir).invariantSeparatorsPath.trim('/')
            ] = candidate.path
            buildDirs[candidate.path] = candidate.layout.buildDirectory.get().asFile.absolutePath
            val sourceSets = candidate.extensions.findByType(SourceSetContainer::class.java)
            val declared = sourceSets
                ?.findByName(SourceSet.MAIN_SOURCE_SET_NAME)
                ?.allSource?.srcDirs
                .orEmpty()
            // Android and Kotlin Multiplatform modules have no SourceSetContainer, so the
            // conventional directories stand in. A missed directory is safe: absent from the map
            // forces. The union is build-global, so this can only instrument more.
            sourceDirs += declared.ifEmpty {
                YoriwakePlugin.CONVENTIONAL_SOURCE_DIRS
                    .map { File(candidate.projectDir, it) }
                    .filter { it.isDirectory } +
                    YoriwakePlugin.multiplatformSourceDirs(candidate.projectDir)
            }
            // Without a SourceSetContainer, every directory under `src` stands in.
            allSourceDirs += sourceSets?.flatMap { it.allSource.srcDirs }.orEmpty().ifEmpty {
                File(candidate.projectDir, "src").listFiles()?.filter(File::isDirectory).orEmpty()
            }
            // Android and multiplatform modules keep source trees under `src` that no source set names.
            val moduleDir = candidate.projectDir.relativeTo(project.rootDir).invariantSeparatorsPath.trim('/')
            if (candidate.extensions.findByName("android") != null || candidate.pluginManager.hasPlugin("org.jetbrains.kotlin.multiplatform")) {
                unreported += moduleDir
            } else if (sourceSets != null) {
                compiledSourceDirs += declared
                sourceSetFacts[moduleDir] = sourceSets.map { set ->
                    SourceSetFacts(
                        set.name,
                        // A directory off the root (another drive) holds no repository path.
                        set.allSource.srcDirs.mapNotNull { it.relativeToOrNull(project.rootDir)?.invariantSeparatorsPath?.trimEnd('/') },
                        set.output,
                        set.resources.srcDirs.mapNotNull { it.relativeToOrNull(project.rootDir)?.invariantSeparatorsPath?.trimEnd('/') },
                        set.output.classesDirs,
                    )
                }
            }
        }
        ProjectFacts(moduleDirs, buildDirs, sourceDirs, allSourceDirs, buildFiles, sourceSetFacts, compiledSourceDirs, unreported,
            { (buildLogicDirs(project) + includedBuildDirs(project).orEmpty()).distinct() }, project.rootDir, TaskLookups.of(project),
            keepsNoEntry(project),
        ) {
            memo?.count(YoriwakePlugin.INPUT_TREES_COUNTER)
        }
    }
    val compute = { memo?.time(YoriwakePlugin.WALK_COUNTER, walk) ?: walk() }
    return if (memo == null) compute() else memo.value(YoriwakePlugin.FACTS_KEY + project.rootDir.path, compute)
}
