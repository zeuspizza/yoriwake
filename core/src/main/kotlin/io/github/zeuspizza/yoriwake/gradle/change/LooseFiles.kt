package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.capture.ZipContent
import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import java.io.File

/**
 * What a changed file of an absent Gradle module, outside the module's `src` and not its build
 * file, must clear beyond what a `src` file does. A module's directory also holds things that are
 * not that module's: build logic other modules apply, files of the modules below it, and data any
 * build script or test finds by path. An answer that cannot be had keeps the file.
 */
internal class LooseFiles(
    private val view: ClasspathView,
    /** The modules the task reaches, the tested one included. */
    private val present: Set<String>,
    private val ignore: PathIgnore.Declaration?,
    /** The changed paths a `pathIgnore` entry matched and a protection kept: that protection stands here too. */
    private val protectedPaths: Set<String>,
    /** What the test JVMs read ([PathIgnore.recordedReads]); null when that is not known of every one. */
    recordedReads: () -> List<String>?,
    /** Whether a test JVM opened this class source, which [recordedReads] may leave out; null when it is not known. */
    private val sourceRead: (path: String) -> Boolean?,
    private val read: (String) -> String? = BuildFileReach.reader(view.rootDir),
    private val letterCase: LetterCase = LetterCase.of(view.rootDir),
) {
    private val exists: (String) -> Boolean = { File(view.rootDir, it).isFile }

    private val scripts by lazy { BuildFileReach.scriptsConfiguring(present, view, read, exists, letterCase) }

    private val reads: List<String>? by lazy { recordedReads()?.map(letterCase::fold) }

    /** Why [path], a file of [module] at [dir] outside its `src`, keeps forcing; null lets it drop. */
    fun refusal(path: String, module: String, dir: String): String? {
        val declaration = ignore ?: return "the build logic directories are unknown"
        val segments = path.split('/')
        return when {
            path in protectedPaths -> "a pathIgnore protection keeps it"
            path in declaration.outsideRoot -> "it lies outside the root"
            PathIgnore.isBuildFile(segments.last(), segments.dropLast(1)) ||
                declaration.buildLogicDirs.any { path.startsWith("$it/") } -> "it is build logic"
            // `include ':libs:beta'` makes a `:libs` with no script of its own, whose directory's files are nobody's.
            view.buildFiles[module]?.let(exists) != true -> "its module has no build script"
            view.moduleDirs.any { (other, owner) -> owner in present && other.startsWith("$dir/") } ->
                "its module's directory holds a module the task reaches"
            // A submodule, which git names by its directory alone: no check here is asked about the files in it.
            File(view.rootDir, path).isDirectory -> "it is a directory"
            else -> readRefusal(path) ?: scripts.refusal(path, module, dir)
        }
    }

    private fun readRefusal(path: String): String? {
        // Whether a file is there leaves no read, and neither does its place in a listing.
        if (!File(view.rootDir, path).exists()) return "it is gone, which the map cannot show a test did not ask about"
        // The map keeps a class file's read by class name, and none of an archive a class loader opened.
        val rows = reads.takeUnless { path.endsWith(".class") || isArchive(path) } ?: return NOT_KNOWN_UNREAD
        val source = if (SOURCE_SUFFIXES.any(path::endsWith)) sourceRead(path) ?: return NOT_KNOWN_UNREAD else false
        // Rows below the path are the files of a submodule, which git names by its directory alone.
        val read = source || letterCase.fold(path).let { place ->
            PathIgnore.readLocations(rows, listOf(place), LetterCase.TOLD_APART).isNotEmpty() || rows.any { it.startsWith("$place/") }
        }
        return if (read) "a test JVM read it" else null
    }

    /** Whether [path] is an archive, or was one by its name before the change. */
    private fun isArchive(path: String): Boolean =
        path.substringAfterLast('.', "").lowercase() in ARCHIVES || ZipContent.holdsAZip(File(view.rootDir, path))

    private companion object {
        val ARCHIVES = setOf("jar", "zip", "war", "ear", "aar", "jmod")
        const val NOT_KNOWN_UNREAD = "the map does not show that no test JVM read it"
    }
}
