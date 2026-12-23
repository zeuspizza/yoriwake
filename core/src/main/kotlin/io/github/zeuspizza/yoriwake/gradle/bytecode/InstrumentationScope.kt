package io.github.zeuspizza.yoriwake.gradle.bytecode

import java.io.File

/**
 * The set of packages a build owns, used as JaCoCo's instrumentation scope.
 *
 * Left open, JaCoCo instruments the whole classpath and capture gets expensive; too narrow, and a
 * class outside the scope is invisible to the map and forces a full run.
 *
 * Packages come from the sources' `package` declarations, not directory shape: a source set rooted
 * at `src` would otherwise yield `main.java.com.acme`, which matches nothing.
 */
internal object InstrumentationScope {

    /** Bounds the symlink-cycle case; no real source tree is anywhere near this deep. */
    private const val MAX_DEPTH = 64

    /**
     * The JVM source languages whose `package` declaration reads like Java's. A module in any other
     * language derives no packages, so its task declines to capture.
     */
    private val SOURCE_EXTENSIONS = setOf("kt", "java", "groovy", "scala")

    /**
     * Source files that declare no type. Without this, `module-info.java` (no `package` line) would
     * read as a default-package class and widen every modular build's scope to `*`.
     */
    private val DECLARES_NO_TYPE = setOf("module-info.java")

    private val PACKAGE_DECLARATION =
        Regex("""^\s*package\s+([A-Za-z_][A-Za-z0-9_]*(?:\s*\.\s*[A-Za-z_][A-Za-z0-9_]*)*)""")

    private val WHITESPACE = Regex("""\s+""")

    /**
     * Reads the distinct package roots declared beneath these source directories, with
     * [DEFAULT_PACKAGE] beside them when any code lives in the default package.
     *
     * A package is dropped only when another declared package is its ancestor. Siblings are not
     * merged into a common parent, which would widen the scope to packages the build never declared.
     */
    fun derive(sourceDirs: Collection<File>, onFilesOpened: (Int) -> Unit = {}): Set<String> {
        var opened = 0
        val packages = sourceDirs
            .filter(File::isDirectory)
            .flatMap { declaredPackages(it) { opened++ } }
            .toSet()
        // Reported to the caller, which cannot otherwise see how many files configuration opened.
        onFilesOpened(opened)
        return collapseToRoots(packages)
    }

    private fun declaredPackages(root: File, onOpen: () -> Unit): List<String> {
        val found = mutableListOf<String>()
        walk(root, depth = 0) { file ->
            onOpen()
            when (val scan = packageOf(file)) {
                // Code with no package declaration lives in the default package; only `*` covers it.
                is PackageScan.DefaultPackage -> found += DEFAULT_PACKAGE
                is PackageScan.Declared -> found += scan.name
                // An empty or wholly commented-out file compiles to no class, so it must not widen
                // the scope to `*`. An unreadable file is not this case: it may declare a class.
                is PackageScan.DeclaresNothing -> Unit
            }
        }
        return found
    }

    /** What one source file said about its package, and whether it said anything at all. */
    private sealed interface PackageScan {
        data class Declared(val name: String) : PackageScan

        /** Code, but no `package` line: the default package. */
        object DefaultPackage : PackageScan

        /** No package line and no code: an empty or wholly commented-out file. */
        object DeclaresNothing : PackageScan
    }

    /** Depth-bounded so a directory symlink cycle cannot spin the configuration phase forever. */
    private fun walk(dir: File, depth: Int, onSource: (File) -> Unit) {
        if (depth > MAX_DEPTH) return
        val entries = dir.listFiles() ?: return
        entries.forEach { entry ->
            when {
                entry.isDirectory -> walk(entry, depth + 1, onSource)
                entry.name in DECLARES_NO_TYPE -> Unit
                entry.extension in SOURCE_EXTENSIONS -> onSource(entry)
            }
        }
    }

    /**
     * What a source file says about its package: a declared name, the default package, or nothing.
     */
    private fun packageOf(file: File): PackageScan =
        runCatching { file.useLines { lines -> declaredPackage(lines) } }
            // An unreadable file may declare a class, so it widens rather than narrows the scope.
            .getOrDefault(PackageScan.DefaultPackage)

    /**
     * The first package declaration in a file, reading past comments; [PackageScan.DefaultPackage]
     * when it holds code and no declaration, [PackageScan.DeclaresNothing] when it holds no code.
     *
     * No line bound: a licence header can push the declaration past line 200, and one default
     * package collapses the whole build's scope to `*`. Comments are stripped, not skipped by shape,
     * so prose like `package private helpers` in a header cannot match. Multi-line file annotations
     * mean no earlier line proves a declaration will not follow.
     */
    private fun declaredPackage(lines: Sequence<String>): PackageScan {
        var inBlockComment = false
        var sawCode = false
        for (line in lines) {
            val code = StringBuilder()
            var i = 0
            while (i < line.length) {
                when {
                    inBlockComment && line.startsWith("*/", i) -> { inBlockComment = false; i += 2 }
                    inBlockComment -> i++
                    line.startsWith("/*", i) -> { inBlockComment = true; i += 2 }
                    line.startsWith("//", i) -> i = line.length
                    else -> code.append(line[i++])
                }
            }
            if (code.isNotBlank()) sawCode = true
            PACKAGE_DECLARATION.find(code)?.let {
                return PackageScan.Declared(it.groupValues[1].replace(WHITESPACE, ""))
            }
        }
        return if (sawCode) PackageScan.DefaultPackage else PackageScan.DeclaresNothing
    }

    /**
     * Reduces a package set to the shortest prefixes covering it. The default package is kept beside
     * them: it widens JaCoCo's scope to `*`, while the declared packages still say which loaded
     * classes are the build's own.
     */
    private fun collapseToRoots(packages: Set<String>): Set<String> {
        val sorted = (packages - DEFAULT_PACKAGE).sorted()
        val roots = mutableListOf<String>()
        sorted.forEach { candidate ->
            if (roots.none { candidate == it || candidate.startsWith("$it.") }) {
                roots += candidate
            }
        }
        return if (DEFAULT_PACKAGE in packages) roots.toSet() + DEFAULT_PACKAGE else roots.toSet()
    }

    /**
     * The package prefixes the loaded-class union may speak for: the declared roots, without the
     * default package, which no prefix can name without naming every class.
     */
    fun ownedPackages(packageRoots: Set<String>): List<String> = (packageRoots - DEFAULT_PACKAGE).sorted()

    /**
     * Turns package roots into JaCoCo include patterns.
     *
     * Returns null when nothing was found, rather than throwing: a module with tests but no main
     * sources is legitimate. The caller decides what an absent scope means.
     */
    fun toIncludePatterns(packageRoots: Set<String>): List<String>? = when {
        packageRoots.isEmpty() -> null
        DEFAULT_PACKAGE in packageRoots -> listOf("*")
        else -> packageRoots.sorted().map { "$it.*" }
    }

    /**
     * [patterns], as [toIncludePatterns] gave them, widened to the packages of the classes compiled
     * into [outputs]; null when they cover those already. A package only a generated source declares
     * is in no source directory when the scope is derived, but its classes are here once compiled.
     *
     * A class compiled into the default package joins by its own name, where a source there gives
     * `*`: one generated class would otherwise have every library class instrumented.
     */
    fun widened(patterns: List<String>, outputs: Collection<File>): List<String>? = widened(patterns, compiled(outputs))

    /** The same for a caller that reads [compiled] for more than the scope. */
    fun widened(patterns: List<String>, compiled: Compiled): List<String>? {
        val roots = patterns.mapTo(mutableSetOf()) { it.removeSuffix(".*") }
        if ("*" in roots) return null
        val packages = mutableSetOf<String>()
        val classes = sortedSetOf<String>()
        compiled.classes.forEach { (name, simpleNames) ->
            if (name.isEmpty()) classes += simpleNames.map { it.substringBefore('$') }.filter(::namesPackage)
            else if (roots.none { name == it || name.startsWith("$it.") }) packages += name
        }
        if (packages.isEmpty() && classes.isEmpty()) return null
        // `?` stands for the `$` of a nested class's name, which a shell that starts the test JVM would read.
        return toIncludePatterns(collapseToRoots(roots + packages)).orEmpty() + classes.flatMap { listOf(it, "$it?*") }
    }

    /** What lies compiled in a build's output directories: each package, empty for the default one, to its classes' names. */
    class Compiled(val classes: Map<String, Set<String>>) {
        /** The packages the classes are in, but for the default one, which no prefix can name. */
        val packages: Set<String> get() = classes.keys.filterTo(mutableSetOf()) { it.isNotEmpty() }
    }

    /** The classes compiled into [outputs]; a directory that cannot be listed holds none. */
    fun compiled(outputs: Collection<File>): Compiled {
        val classes = mutableMapOf<String, MutableSet<String>>()
        outputs.forEach { output -> compiledClasses(output) { name, names -> classes.getOrPut(name, ::mutableSetOf) += names } }
        return Compiled(classes)
    }

    /**
     * [owned], as [ownedPackages] gave them, with the packages of [compiled] they do not cover: what
     * the loaded-class union may speak for once the build's generated sources are compiled.
     */
    fun ownedPackages(owned: Collection<String>, compiled: Set<String>): List<String> =
        ownedPackages(collapseToRoots(owned.toSet() + compiled))

    /**
     * Hands [found] each package of the classes compiled into [output], empty for the default one,
     * with the names of the classes in it; read from where the files lie, no class opened.
     */
    private fun compiledClasses(output: File, found: (String, Set<String>) -> Unit) {
        fun walk(dir: File, path: List<String>) {
            if (path.size > MAX_DEPTH) return
            val entries = dir.listFiles() ?: return
            val names = entries.filter { it.extension == "class" && it.name !in DECLARES_NO_CLASS && it.isFile }
                .mapTo(mutableSetOf()) { it.nameWithoutExtension }
            if (names.isNotEmpty()) {
                val versioned = path.size >= 3 && path[0] == "META-INF" && path[1] == "versions"
                val parts = if (versioned) path.drop(3) else path
                // A class file elsewhere, such as a test fixture, is a resource, not a class of this build.
                if (parts.all(::namesPackage)) found(parts.joinToString("."), names)
            }
            entries.filter(File::isDirectory).forEach { walk(it, path + it.name) }
        }
        walk(output, emptyList())
    }

    /** Whether [part] can stand in an include pattern as a package or class name; one with a `$` cannot, as above. */
    private fun namesPackage(part: String) =
        part.isNotEmpty() && part.first().isJavaIdentifierStart() && part.all { it.isJavaIdentifierPart() && it != '$' }

    /** Class files that hold no code of their package. */
    private val DECLARES_NO_CLASS = setOf("module-info.class", "package-info.class")

    /** Marker for "sources live in the default package", where no narrowing is possible. */
    const val DEFAULT_PACKAGE = "<default>"
}
