package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.gradle.facts.anyCase

/**
 * Drops changed files of modules that are not in this task's JVM, unless a test can reach them.
 *
 * A module not on the classpath puts no class in the JVM, but a test can still read its files by
 * path, so a class source under an absent module's `src` drops only when no compiled class of this
 * task holds a path to it of two or more segments (`TaskArtifacts.Naming.CLASS_SOURCE`).
 *
 * On Gradle a module is absent only when, besides its output not being on the classpath, the task
 * neither hands its test JVM a path into it nor depends on a task of it
 * (`ClasspathView.reachedModules`).
 *
 * The module's build file and its other files drop only with more said of them ([Others]): a test
 * or the build can read a resource without naming its path, found by a pattern, by walking a
 * directory, or handed over by path, and a build script can configure another project. So each
 * drops only when no class or resource of the task names it, the task neither hands its module's
 * directory to the test JVM nor depends on a task of it, and no build script reaches across
 * ([BuildFileReach]). A file outside `src` must clear [LooseFiles] too, and keeps forcing on Maven.
 *
 * A class source of a module that is on the classpath drops when no entry of it carries any class
 * the file compiled to, or, when it was never compiled, when its source set's output is neither
 * built nor reachable ([unloadable]).
 */
internal object ClasspathScope {

    /** What the restriction did, so the run can report it rather than silently shrinking a diff. */
    data class Restriction(
        val kept: List<String>,
        val dropped: List<String>,
        /** The part of [dropped] that is not a class source: build files and other files. */
        val droppedFiles: List<String> = emptyList(),
    )

    /**
     * What a module's build file or a non-source file must clear before it drops.
     * Each answer that cannot be had keeps every such file.
     */
    class Others(
        /** Module path to its build file, repository-relative. */
        val buildFiles: Map<String, String>,
        /**
         * The modules the task reaches outside its classpath; null when unknown. Asked only for a
         * candidate. Gradle counts them present too, so its class sources stay; Maven does not.
         */
        val reached: () -> Set<String>?,
        /** Which of these files a compiled class or a resource of the task names; null when it cannot be asked. */
        val named: (Collection<String>) -> Set<String>?,
        /** Why this file of that module (its build file when the flag is set) keeps forcing; null lets it drop. */
        val refusal: (path: String, module: String, buildFile: Boolean) -> String?,
        /** Whether a repository-relative directory holds a build of its own: a settings script. */
        val ownBuild: (String) -> Boolean,
        /** Why a file [looseDir] places outside its module's `src` keeps forcing ([LooseFiles]); null lets it drop. */
        val looseRefusal: (path: String, module: String, dir: String) -> String?,
    )

    /**
     * Keeps every path except class sources of modules absent from the classpath that no class
     * names, and, with [others], those modules' build files and other files that clear it.
     *
     * @param paths repository-relative, forward-slashed
     * @param moduleDirs repository-relative directory of each module, mapped to its module path
     *   (its Gradle path, or its Maven project id).
     *   The root project appears as `""` and never owns a path by itself.
     * @param present module paths of the modules whose output is on this task's classpath. Empty
     *   means the classpath could not be established, and nothing is dropped.
     * @param namedInClasses which of the candidate paths this task's compiled classes name. Null or
     *   a throw means it could not be asked, and nothing is dropped.
     * @param others what lets a build file or another file drop; null keeps all of them.
     */
    fun restrict(
        paths: Collection<String>,
        moduleDirs: Map<String, String>,
        present: Set<String>,
        namedInClasses: (Collection<String>) -> Set<String>?,
        others: Others?,
    ): Restriction {
        if (present.isEmpty()) {
            return Restriction(paths.toList(), emptyList())
        }
        val candidates = paths.filterTo(mutableSetOf()) { path ->
            val owner = ownerOf(path, moduleDirs)
            owner != null && owner.second !in present && isClassSource(path, owner.first)
        }
        val dropped = mutableSetOf<String>()
        if (candidates.isNotEmpty()) {
            val named = runCatching { namedInClasses(candidates) }.getOrNull()
            if (named != null) dropped += candidates - named
        }
        val files = if (others == null) emptySet() else droppedOthers(paths, moduleDirs, present, others)
        val (gone, kept) = paths.partition { it in dropped || it in files }
        return Restriction(kept, gone, gone.filter { it in files })
    }

    /** [restrict] for class sources alone: every build file and other file is kept. */
    fun restrict(
        paths: Collection<String>,
        moduleDirs: Map<String, String>,
        present: Set<String>,
        namedInClasses: (Collection<String>) -> Set<String>?,
    ): Restriction = restrict(paths, moduleDirs, present, namedInClasses, null)

    /**
     * What a class source of a module on the classpath must clear before it drops as one no test of
     * the task can load. Each answer that cannot be had (null, or a throw) keeps the path.
     */
    class Loadability(
        /** The binary names of the classes [path] compiled to under its module's build directory, on the classpath or not. */
        val compiled: (path: String) -> List<String>?,
        /** Which of these class names some entry of the classpath carries, a library's included. */
        val carried: (Collection<String>) -> Set<String>?,
        /** Which of these paths a compiled class of the task names. */
        val namedInClasses: (Collection<String>) -> Set<String>?,
        /** Which of these class names a resource the task can read names. */
        val namedInResources: (Collection<String>) -> Set<String>?,
        /** Which of these paths a capturing test JVM may have read as a source file. */
        val readAsSource: (Collection<String>) -> Set<String>?,
        /** Which of these class names a capturing test JVM may have loaded, by a class loader of its own say. */
        val loaded: (Collection<String>) -> Set<String>?,
        /** Whether the task hands its test JVM a path beyond its classpath that reaches this module directory. */
        val handsOver: (moduleDir: String) -> Boolean?,
        /** Whether the task runs code in JVMs the agent cannot see, whose classpath is another one. */
        val unobservedJvm: () -> Boolean?,
        /**
         * The class names [path] would compile to, asked only when [compiled] finds none: see
         * [uncompiledNames]. Null keeps the path.
         */
        val uncompiled: (path: String) -> List<String>? = { null },
        /**
         * Whether the map recorded every touch [readAsSource] and [loaded] answer from; null when
         * unknown. Only labels why a path was kept.
         */
        val touchesComplete: () -> Boolean? = { null },
    )

    /**
     * [unloadable]'s drops, and each class source of a [unloadable] `present` module it keeps,
     * mapped to the checks that kept it in check order: the first gate that kept it
     * ([UNOBSERVED_JVM], [NOT_COMPILED], [CARRIED]), or every check of the last stage that did
     * ([NAMED_IN_CLASS], [NAMED_IN_RESOURCE], [READ_AS_SOURCE], [LOADED], [HANDED_PATH]);
     * [UNANSWERED] when a check gave no answer.
     */
    data class Judgement(val dropped: List<String>, val kept: Map<String, List<String>>)

    const val UNOBSERVED_JVM = "unobserved-jvm"
    const val NOT_COMPILED = "not-compiled"
    const val CARRIED = "carried"
    const val NAMED_IN_CLASS = "named-in-class"
    const val NAMED_IN_RESOURCE = "named-in-resource"
    const val READ_AS_SOURCE = "read-as-source"
    const val LOADED = "loaded"
    const val HANDED_PATH = "handed-path"
    const val UNANSWERED = "unanswered"

    /** Added to [READ_AS_SOURCE] and [LOADED] when the map could not say, so every name counted. */
    const val TOUCHES_INCOMPLETE = " (touches incomplete)"

    /**
     * The class sources of [present] modules whose every compiled class no classpath entry carries,
     * such as another module's test class: a test JVM resolves a class name only against its
     * classpath, so no test of the task can execute, load or reflect on them. Each must also clear
     * [loadability]: no class or resource of the task names it, no capturing JVM read it as a
     * source or loaded one of its classes, no path handed to the test JVM reaches its module, and
     * the task runs no JVM of another classpath. A class whose compiled output cannot be found
     * keeps forcing, unless its source set's output is neither built nor reachable
     * ([Loadability.uncompiled]): it is then judged by the names its source gives. [present] holds
     * only other modules with an entry on the test runtime classpath: the task's own module, and one
     * it reaches only at compile time or through a task, are judged as before.
     */
    fun unloadable(
        paths: Collection<String>,
        moduleDirs: Map<String, String>,
        present: Set<String>,
        loadability: Loadability,
    ): List<String> = judgeUnloadable(paths, moduleDirs, present, loadability).dropped

    /** [unloadable], with why each class source of a [present] module it keeps was kept. */
    fun judgeUnloadable(
        paths: Collection<String>,
        moduleDirs: Map<String, String>,
        present: Set<String>,
        loadability: Loadability,
    ): Judgement {
        if (present.isEmpty()) return Judgement(emptyList(), emptyMap())
        val owned = runCatching {
            paths.mapNotNull { path ->
                val (dir, module) = ownerOf(path, moduleDirs) ?: return@mapNotNull null
                if (module !in present || !isClassSource(path, dir)) null else path to dir
            }
        }.getOrElse { return Judgement(emptyList(), emptyMap()) }
        val reasons = mutableMapOf<String, List<String>>()
        val dropped = runCatching { drops(owned, loadability, reasons) }
            .getOrElse { return Judgement(emptyList(), owned.associate { (path, _) -> path to listOf(UNANSWERED) }) }
        val kept = owned.filter { (path, _) -> path !in dropped }
            .associate { (path, _) -> path to (reasons[path]?.takeIf { it.isNotEmpty() } ?: listOf(UNANSWERED)) }
        return Judgement(dropped, kept)
    }

    /** The [owned] paths (each with its module directory) that drop; [reasons] gets why others stay. */
    private fun drops(owned: List<Pair<String, String>>, loadability: Loadability, reasons: MutableMap<String, List<String>>): List<String> {
        if (owned.isEmpty()) return emptyList()
        val unobserved = loadability.unobservedJvm()
        if (unobserved == true) owned.forEach { (path, _) -> reasons[path] = listOf(UNOBSERVED_JVM) }
        if (unobserved != false) return emptyList()
        val classes = owned.mapNotNull { (path, dir) ->
            (loadability.compiled(path)?.takeIf { it.isNotEmpty() } ?: runCatching { loadability.uncompiled(path) }.getOrNull())
                ?.let { Triple(path, dir, it) }
        }
            .filter { (_, _, names) -> names.isNotEmpty() }
        owned.forEach { (path, _) -> if (classes.none { it.first == path }) reasons[path] = listOf(NOT_COMPILED) }
        if (classes.isEmpty()) return emptyList()
        val carried = loadability.carried(classes.flatMap { it.third }.distinct()) ?: return emptyList()
        val candidates = classes.filter { (_, _, names) -> names.none { it in carried } }
        classes.forEach { (path, _, names) -> if (names.any { it in carried }) reasons[path] = listOf(CARRIED) }
        if (candidates.isEmpty()) return emptyList()
        val named = loadability.namedInClasses(candidates.map { it.first }) ?: return emptyList()
        val inResources = loadability.namedInResources(candidates.flatMap { it.third }.distinct()) ?: return emptyList()
        val read = loadability.readAsSource(candidates.map { it.first }) ?: return emptyList()
        val loaded = loadability.loaded(candidates.flatMap { it.third }.distinct()) ?: return emptyList()
        val dropped = candidates.filter { (path, dir, names) ->
            path !in named &&
                path !in read &&
                names.none { it in loaded } &&
                names.none { it in inResources } &&
                loadability.handsOver(dir) == false
        }
        // Labels only: a check that fails here keeps the path, as it would have anyway.
        val incomplete by lazy { if (runCatching { loadability.touchesComplete() }.getOrNull() == true) "" else TOUCHES_INCOMPLETE }
        val handed = mutableMapOf<String, Boolean?>()
        (candidates - dropped.toSet()).forEach { (path, dir, names) ->
            reasons[path] = buildList {
                if (path in named) add(NAMED_IN_CLASS)
                if (names.any { it in inResources }) add(NAMED_IN_RESOURCE)
                if (path in read) add(READ_AS_SOURCE + incomplete)
                if (names.any { it in loaded }) add(LOADED + incomplete)
                when (handed.getOrPut(dir) { runCatching { loadability.handsOver(dir) }.getOrNull() }) {
                    true -> add(HANDED_PATH)
                    null -> add(UNANSWERED)
                    false -> Unit
                }
            }
        }
        return dropped.map { it.first }
    }

    /**
     * The class names a class source of a module's non-`main` source set would compile to, taken
     * from its [packageName] and file name (a Kotlin file's facade `<Stem>Kt` too), when nothing
     * built from it can reach the test JVM; null keeps it forcing. It must lie under the source
     * directories of exactly one source set of the whole build, one of its own module's; no entry
     * in [entries] (the classpath and the task's test output) may be, hold or lie under one of
     * that set's output directories; and under no build directory in [buildDirs] holding an entry
     * may [compiledFrom] find a class compiled from it, or fail to answer.
     *
     * Null for a Scala source: its classes need be named after neither its path nor its file.
     *
     * The names are a floor: a class they miss loads only from an entry under a build directory,
     * which [compiledFrom] searches, or from a library, whose copy the change does not alter.
     */
    fun uncompiledNames(
        path: String,
        packageName: String?,
        moduleDirs: Map<String, String>,
        sourceSets: Map<String, List<io.github.zeuspizza.yoriwake.gradle.facts.SourceSetLayout>>,
        entries: Collection<java.io.File>,
        buildDirs: Collection<String>,
        compiledFrom: (buildDir: String, packageName: String, fileName: String) -> List<String>?,
    ): List<String>? {
        if (packageName == null || path.endsWith(ChangeDetection.SCALA)) return null
        val (ownDir, _) = ownerOf(path, moduleDirs) ?: return null
        val holding = sourceSets.flatMap { (dir, sets) ->
            sets.filter { set -> set.sourceDirs.any { it.isNotEmpty() && path.startsWith("${it.trimEnd('/')}/") } }.map { dir to it }
        }
        val (dir, set) = holding.singleOrNull() ?: return null
        if (dir != ownDir || set.name == "main" || set.outputDirs.isEmpty()) return null
        val held = entries.map { anyCase(it.absoluteFile.toPath().normalize()) }
        val outputs = set.outputDirs.map { anyCase(it.absoluteFile.toPath().normalize()) }
        if (held.any { entry -> outputs.any { it.startsWith(entry) || entry.startsWith(it) } }) return null
        val fileName = path.substringAfterLast('/')
        for (buildDir in buildDirs) {
            val base = anyCase(java.io.File(buildDir).absoluteFile.toPath().normalize())
            if (held.none { it.startsWith(base) }) continue
            val found = compiledFrom(buildDir, packageName, fileName) ?: return null
            if (found.isNotEmpty()) return null
        }
        val name = (if (packageName.isEmpty()) "" else "$packageName.") + fileName.substringBeforeLast('.')
        return if (fileName.endsWith(".kt")) listOf(name, "${name}Kt") else listOf(name)
    }

    /** The build files and other files of absent modules that clear [others]. */
    private fun droppedOthers(
        paths: Collection<String>,
        moduleDirs: Map<String, String>,
        present: Set<String>,
        others: Others,
    ): Set<String> {
        val candidates = paths.mapNotNull { path ->
            val (dir, module) = ownerOf(path, moduleDirs) ?: return@mapNotNull null
            if (module in present || isClassSource(path, dir)) return@mapNotNull null
            val buildFile = path == others.buildFiles[module]
            val loose = looseDir(path, moduleDirs, others.buildFiles) != null
            // Maven's checks read no build script for a file, so there one outside `src` stays; so does
            // one of a module whose build file is unknown.
            val gradleScript = others.buildFiles[module]?.endsWith(".xml") == false
            if (loose && !gradleScript) return@mapNotNull null
            if (inOwnBuild(path, dir, others)) return@mapNotNull null
            OtherFile(path, module, dir, buildFile, loose)
        }
        if (candidates.isEmpty()) return emptySet()
        val reached = runCatching { others.reached() }.getOrNull() ?: return emptySet()
        val unreached = candidates.filter { it.module !in reached }.filter { (path, module, dir, _, loose) ->
            !loose || runCatching { others.looseRefusal(path, module, dir) }.getOrDefault("it could not be read") == null
        }
        if (unreached.isEmpty()) return emptySet()
        val named = runCatching { others.named(unreached.map { it.path }) }.getOrNull() ?: return emptySet()
        return unreached.filter { (path, module, _, buildFile) ->
            path !in named && runCatching { others.refusal(path, module, buildFile) }.getOrDefault("it could not be read") == null
        }.mapTo(mutableSetOf()) { it.path }
    }

    /** A changed file of an absent module that is no class source; [loose] outside `src` and not the build file. */
    private data class OtherFile(val path: String, val module: String, val dir: String, val buildFile: Boolean, val loose: Boolean)

    /** The directory of the module that owns [path], when the path is neither its build file nor under its `src`; else null. */
    internal fun looseDir(path: String, moduleDirs: Map<String, String>, buildFiles: Map<String, String>): String? =
        ownerOf(path, moduleDirs)?.takeUnless { (dir, module) -> path == buildFiles[module] || path.startsWith("$dir/src/") }?.first

    /** Whether a directory from the module's own down to the file's holds a build of its own. */
    private fun inOwnBuild(path: String, moduleDir: String, others: Others): Boolean {
        var dir = path.substringBeforeLast('/', "")
        while (dir.length >= moduleDir.length) {
            if (runCatching { others.ownBuild(dir) }.getOrDefault(true)) return true
            dir = dir.substringBeforeLast('/', "")
            if (dir.isEmpty()) break
        }
        return false
    }

    /**
     * The module whose directory is the longest prefix of this path, so a present parent module
     * never vouches for an absent nested one, or the reverse.
     */
    internal fun ownerOf(path: String, moduleDirs: Map<String, String>): Pair<String, String>? =
        // Looked up from the path upwards: asked for each changed path by every test task, so it may
        // not cost the number of modules.
        generateSequence(path) { it.substringBeforeLast('/', "") }.takeWhile(String::isNotEmpty)
            .firstNotNullOfOrNull { dir -> moduleDirs[dir]?.let { dir to it } }

    /**
     * Whether the path is a Java, Kotlin, Groovy or Scala source of that module, which compiles to
     * classes. A source in another layout is judged as any other file, which asks more of it. Every
     * such path must have a [ChangeDetection.pathName], or a whole batch goes unanswered.
     */
    internal fun isClassSource(path: String, moduleDir: String): Boolean =
        CLASS_SOURCE.matches(path.removePrefix("$moduleDir/"))

    private val CLASS_SOURCE = Regex(
        """^src/[^/]+/(?:(?:java|kotlin)/.+\.(?:java|kt)|groovy/.+\.(?:groovy|java)|scala/.+\.(?:scala|java))$"""
    )
}
