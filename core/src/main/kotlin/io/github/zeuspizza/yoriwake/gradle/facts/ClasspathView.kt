package io.github.zeuspizza.yoriwake.gradle.facts

import io.github.zeuspizza.yoriwake.gradle.change.DigestMemo
import java.io.File

/**
 * What a task's classpath says about which modules a change can reach, as the shared rules read it.
 * Each front end backs it by its own build model; every function is asked only when a rule needs
 * its answer, and may cost a resolution then.
 */
internal interface ClasspathView {
    val rootDir: File

    /** Repository-relative module directory to module path, for every module in the build. */
    val moduleDirs: Map<String, String>

    /** Module path to build directory, so a classpath entry can be traced back to its module. */
    val buildDirs: Map<String, String>

    /**
     * Placeholder to directory for where the classpath takes dependencies from (the Gradle user
     * home, the project cache directory, the Maven local repository, the user's home), so the
     * classpath-files table names a dependency alike in another checkout or on another machine.
     */
    val dependencyHomes: Map<String, File>

    /** The module under test, which is present whether or not it has produced output yet. */
    val ownPath: String

    /** The test runtime classpath. */
    fun classpathFiles(): Set<File>

    /** The running build's digests of transformed jars; null where none are kept. */
    fun digestMemo(): DigestMemo? = null

    /** This task's own compiled test classes. */
    fun testOutputFiles(): Set<File>

    /** Compile and annotation-processor classpaths, which the test runtime classpath omits. */
    fun compileTimeFiles(): Set<File>

    /** Modules the build's dependency resolution names; null means "could not be asked", not "none". */
    fun declaredModules(): Set<String>?

    /** The host's JaCoCo version, empty when unreadable; null when these facts leave JaCoCo out. */
    fun jacocoVersion(): String?

    /** Where the build sets [jacocoVersion], as the refusal and its remedy name it. */
    fun jacocoSetting(): String

    /**
     * The JaCoCo version whose agent captures this task's runs: [jacocoVersion], unless the front
     * end attaches another in its place; null as [jacocoVersion] is.
     */
    fun capturingJacocoVersion(): String? = jacocoVersion()

    /** The test JVM's feature version, null when nobody can tell. */
    fun testJvm(): Int?

    /** A lower agent ceiling the task hands its test JVM, for tests on installed JDKs; else null. */
    fun agentCeiling(): String?

    /**
     * Module path to its build file, repository-relative and forward-slashed (a Gradle module's
     * build script, a Maven module's POM). A module it leaves out has no build file a rule may drop.
     */
    val buildFiles: Map<String, String> get() = emptyMap()

    /**
     * Every path the task hands its test JVM: in a JVM argument, an environment value, a declared
     * input, or as its working directory. Null when it cannot be told, or when these facts do not say.
     */
    fun handedPaths(): Set<File>? = null

    /** These facts, whose [handedPaths] know the directories of the [changed] files by name, whatever character that holds. */
    fun knowing(changed: Collection<String>): ClasspathView = this

    /**
     * The modules that own a task the test task depends on, directly or not, or hold a file such a
     * task reads. Null when it cannot be told, or when these facts do not say.
     */
    fun closureModules(): Set<String>? = null

    /**
     * The directories a compiler compiles class sources from, including `src/<set>/(java|kotlin|groovy)`,
     * root-relative and forward-slashed, such as a multi-release overlay's `src/main/java11`. A
     * resource directory is never one. Empty when these facts do not say.
     */
    fun compileRoots(): List<String> = emptyList()

    /**
     * Repository-relative module directory to the source sets the build reports for it. A module
     * it leaves out (Android, Kotlin Multiplatform, a Maven module) has none known. Empty when these
     * facts do not say.
     */
    fun sourceSets(): Map<String, List<SourceSetLayout>> = emptyMap()

    /**
     * The modules other than its own this task reaches outside its classpath: those owning a task
     * it depends on, and those a path it hands its test JVM lies in, or lies above strictly below
     * the repository root. The root, and anything above it, reaches nothing: every task hands one,
     * and a test that walks the repository from there is a documented limit. Null when either part
     * is unknown.
     */
    fun reachedModules(): Set<String>? {
        val closure = closureModules() ?: return null
        val handed = handedPaths() ?: return null
        val reached = closure.toMutableSet()
        reached += modulesHolding(handed, rootDir, moduleDirs, RealPaths(rootDir.toPath()))
        return reached - ownPath
    }
}

/** A source set: its source directories, repository-relative, and the directories it compiles to. */
internal data class SourceSetLayout(val name: String, val sourceDirs: List<String>, val outputDirs: List<File>)

/**
 * The modules [paths] lie in, or lie above strictly below [rootDir]: a directory above a module
 * hands over every module under it, and the root or anything above it hands over none. A name
 * counts in any letter case ([anyCase]). With [real], a path lies where its links lead as well as where
 * it is written, and so does a module. Looked up by directory, since a build asks it of every path its
 * tasks read for each test task.
 */
internal fun modulesHolding(paths: Collection<File>, rootDir: File, moduleDirs: Map<String, String>, real: RealPaths? = null): Set<String> {
    val named = rootDir.absoluteFile.toPath().normalize()
    val root = anyCase(named)
    val dirs = moduleDirs.filterKeys { it.isNotEmpty() }
        .flatMap { (dir, module) -> named.resolve(dir).normalize().let { listOfNotNull(it, real?.of(it)) }.map { anyCase(it) to module } }
    fun upwards(path: java.nio.file.Path) = generateSequence(path) { it.parent }
    val at = dirs.groupBy({ it.first }, { it.second })
    val below = mutableMapOf<java.nio.file.Path, MutableSet<String>>()
    dirs.forEach { (dir, module) -> upwards(dir).forEach { below.getOrPut(it, ::mutableSetOf) += module } }
    val held = mutableSetOf<String>()
    (paths + real?.of(paths).orEmpty()).forEach { file ->
        val path = pathOf(file)?.let(::anyCase) ?: return@forEach
        upwards(path).forEach { held += at[it].orEmpty() }
        if (path != root && path.startsWith(root)) held += below[path].orEmpty()
    }
    return held
}

/**
 * [file] as a normalised absolute path; a glob or another name the file system refuses is taken up
 * to its first such character, as a glob's directory part is still a path the test reads.
 */
internal fun pathOf(file: File): java.nio.file.Path? {
    fun of(f: File) = runCatching { f.absoluteFile.toPath().normalize() }.getOrNull()
    return of(file) ?: of(File(file.path.substringBefore('*').substringBefore('?').takeWhile { it !in "<>|\"" }))
}

/**
 * The paths a JVM argument or an environment value can hand over: after the first `=` or `:` of an
 * option, and in each part [places] cuts it into. A relative one is resolved against [workingDir].
 * The plugin's own contract properties (`-Dyoriwake.`) hand over nothing a test reads.
 */
internal fun handedPathTokens(values: Collection<String>, workingDir: File, places: HandedPlaces): Set<File> {
    val tokens = mutableSetOf<File>()
    values.forEach { value ->
        if (value.startsWith("-D" + CONTRACT_PREFIX)) return@forEach
        val pieces = mutableSetOf(value)
        if (value.startsWith("-")) {
            if (':' in value) pieces += value.substringAfter(':')
            if ('=' in value) pieces += value.substringAfter('=')
        }
        // A file URL names its directory only once decoded: on Windows no token of it is a path.
        pieces.filter { it.startsWith("file:") }.forEach { url -> runCatching { File(java.net.URI(url)) }.getOrNull()?.let { tokens += it } }
        pieces.flatMapTo(linkedSetOf()) { places.parts(it) }.forEach { token ->
            val file = File(token)
            tokens += if (file.isAbsolute) file else File(workingDir, token)
        }
    }
    return tokens
}

private const val CONTRACT_PREFIX = "yoriwake."
