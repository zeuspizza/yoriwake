package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.gradle.report.QueryReport
import java.io.File

/**
 * What a query was asked about beyond the pending change, as paths relative to the build's root.
 * They only ever join the change the run would see: the run executes the whole working tree,
 * whatever a caller asks about, so a path left out of the answer would be a test left out of it.
 */
internal object QueryInputs {

    /**
     * The MCP server's request file: `java.util.Properties` text ending in a `#end` line, `files` and
     * `classes` one per line. A file without the end line was cut short, and is refused rather than
     * read as a smaller request.
     */
    fun readRequest(file: File): java.util.Properties {
        val text = file.readText()
        require(text.trimEnd().endsWith("#end")) { "the query request $file was cut short" }
        return java.util.Properties().apply { load(text.reader()) }
    }

    /** [name]'s lines in a request, blank ones dropped. */
    fun requestList(request: java.util.Properties, name: String): List<String> =
        request.getProperty(name)?.lines()?.map(String::trim)?.filter(String::isNotEmpty).orEmpty()

    class Resolved(val paths: List<String>, val inputs: QueryReport.Inputs)

    /**
     * Resolves [files], [classes] and the paths of the unified diff [patch] (file contents) against
     * [rootDir]. A class resolves to its source file in any of [sourceDirs] (root-relative), every
     * match counting; one that resolves nowhere is unresolved. A path that is not under the root as
     * given is taken as repository-relative and rebased as git's own paths are; an absolute path
     * outside the root stays as it is, which no rule maps, so it forces.
     */
    fun resolve(
        rootDir: File,
        sourceDirs: List<String>,
        files: List<String>,
        classes: List<String>,
        patch: String?,
        git: ChangeDetection.Runner,
    ): Resolved {
        val patchPaths = patch?.let(::patchPaths).orEmpty()
        val unresolved = mutableListOf<String>()
        val classPaths = classes.flatMap { name ->
            sourcesOf(rootDir, sourceDirs, name).ifEmpty { unresolved += name; emptyList() }
        }
        val given = (files + patchPaths).map { relative(rootDir, it) }
        val (here, elsewhere) = given.partition { File(rootDir, it).exists() || File(it).isAbsolute }
        val rebased = if (elsewhere.isEmpty()) emptyList() else ChangeDetection.rebaseToProject(git, rootDir, elsewhere)
        return Resolved(
            (here + rebased + classPaths).distinct(),
            QueryReport.Inputs(files, classes, patchPaths, unresolved),
        )
    }

    /** Both sides of every file a unified diff touches, as git writes them, `/dev/null` left out. */
    fun patchPaths(text: String): List<String> = text.lineSequence().flatMap { line ->
        when {
            line.startsWith("diff --git ") -> gitHeader(line.removePrefix("diff --git "))
            line.startsWith("--- ") || line.startsWith("+++ ") -> listOfNotNull(side(line.substring(4)))
            else -> emptyList()
        }
    }.filter { it != "/dev/null" }.distinct().toList()

    private fun gitHeader(rest: String): List<String> {
        // `a/<path> b/<path>`: split at the ` b/` that leaves the two sides the same length when the
        // path holds spaces, else at the first one.
        val candidates = Regex(" b/").findAll(rest).map { it.range.first }.toList()
        val at = candidates.firstOrNull { rest.substring(0, it).removePrefix("a/").length == rest.length - it - 3 } ?: candidates.firstOrNull()
            ?: return emptyList()
        return listOf(rest.substring(0, at).removePrefix("a/"), rest.substring(at + 3))
    }

    private fun side(value: String): String? {
        val path = value.substringBefore('\t').trim()
        if (path == "/dev/null") return null
        return path.removePrefix("a/").removePrefix("b/").takeIf { it.isNotEmpty() }
    }

    private fun relative(rootDir: File, path: String): String {
        val file = File(path)
        if (!file.isAbsolute) return path.replace('\\', '/').removePrefix("./")
        return file.relativeToOrNull(rootDir)?.invariantSeparatorsPath?.takeUnless { it.startsWith("..") } ?: path
    }

    /**
     * The source files that may declare [className] in [sourceDirs]: the outer class's file in each
     * JVM language, and for a Kotlin file facade (`FooKt`) `Foo.kt` as well.
     */
    fun sourcesOf(rootDir: File, sourceDirs: List<String>, className: String): List<String> {
        val outer = className.substringBefore('$')
        val packagePath = outer.substringBeforeLast('.', "").replace('.', '/')
        val simple = outer.substringAfterLast('.')
        val names = EXTENSIONS.map { "$simple.$it" } + listOfNotNull(simple.removeSuffix("Kt").takeIf { it != simple && it.isNotEmpty() }?.let { "$it.kt" })
        return sourceDirs.flatMap { dir ->
            names.map { listOf(dir, packagePath, it).filter(String::isNotEmpty).joinToString("/") }
        }.filter { File(rootDir, it).isFile }.distinct()
    }

    private val EXTENSIONS = listOf("java", "kt", "groovy", "scala")
}
