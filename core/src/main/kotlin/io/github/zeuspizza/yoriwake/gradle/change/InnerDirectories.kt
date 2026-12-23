package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Under `aliasReadsStrict`, the directories of the project a test JVM may read a generated classpath
 * file through under another name (a bind mount, a `subst` drive), for its agent to know them by; and,
 * for the doctor, the other names this machine gives one.
 */
internal object InnerDirectories {

    /** Where a recording lists them for its test JVMs, one absolute path a line; machine paths, so the decode removes it. */
    const val FILE = "inner-directories.tsv"

    /** How many directories below the classpath's own are listed; an alias of a deeper one is not told. */
    const val MAX_BELOW = 2_000

    /** Writes [FILE] for a test task's [classpath]; why it could not, when the test JVMs count as having read every file. */
    fun record(mapDir: File, classpath: Collection<File>, buildDirs: Collection<String>, rootDir: File, homes: Map<String, File>): Throwable? =
        runCatching {
            mapDir.mkdirs()
            val directories = around(ofClasspath(classpath, buildDirs, rootDir, homes), rootDir)
            File(mapDir, FILE).writeText(directories.joinToString("") { Tsv.escape(it.path) + "\n" })
        }.exceptionOrNull()

    /**
     * The root-relative directories that hold the build's own files of [classpath]: each directory
     * among them, and the one each jar lies in. The root itself is none of them.
     */
    fun ofClasspath(classpath: Collection<File>, buildDirs: Collection<String>, rootDir: File, homes: Map<String, File>): List<String> =
        ClasspathFiles.keys(classpath, buildDirs, rootDir, homes).filter { it.read == ClasspathFiles.Read.BUILT }
            .mapNotNull { if (it.file.isDirectory) it.file else it.file.parentFile?.takeIf(File::isDirectory) }
            .mapNotNull { it.absoluteFile.normalize().relativeToOrNull(rootDir.absoluteFile.normalize())?.invariantSeparatorsPath }
            .filterNot { it.isEmpty() || it == ".." || it.startsWith("../") }
            .distinct()

    /**
     * [own], root-relative directories, with each one above them below [rootDir], and up to [maxBelow]
     * below them, the nearest first. A link is not followed: what is read through it resolves already.
     */
    fun around(own: List<String>, rootDir: File, maxBelow: Int = MAX_BELOW): List<File> {
        val root = rootDir.absoluteFile
        val listed = linkedSetOf<String>()
        for (path in own) {
            generateSequence(path) { it.substringBeforeLast('/', "").ifEmpty { null } }.forEach(listed::add)
        }
        val above = listed.size
        // Its own set: one above a directory may hold others, though it is listed already.
        val pending = ArrayDeque(own)
        val visited = hashSetOf<String>()
        while (pending.isNotEmpty() && listed.size - above < maxBelow) {
            val path = pending.removeFirst()
            if (!visited.add(path)) continue
            for (below in File(root, path).listFiles().orEmpty().sorted()) {
                if (listed.size - above >= maxBelow) break
                if (!below.isDirectory || Files.isSymbolicLink(below.toPath())) continue
                listed += "$path/${below.name}"
                pending.addLast("$path/${below.name}")
            }
        }
        return listed.map { File(root, it) }
    }

    /**
     * The other names this machine gives a directory at, above or below one of [own], each as
     * `<name> is <root-relative directory>`; none where the platform does not say, as macOS does not.
     */
    fun aliases(own: List<String>, rootDir: File): List<String> = runCatching {
        if (own.isEmpty()) return emptyList()
        val mounts = File("/proc/self/mountinfo")
        val root = rootDir.toPath().toRealPath().toString()
        when {
            mounts.isFile -> mounted(mounts.readText(), root)
            File.separatorChar == '\\' -> substituted(subst(), root)
            else -> emptyList()
        }.let { showing(it, own) }.map { (name, path) -> "$name is $path" }
    }.getOrDefault(emptyList())

    /** Those of [aliases], names with root-relative directories, that show one at, above or below one of [own]. */
    fun showing(aliases: List<Pair<String, String>>, own: List<String>): List<Pair<String, String>> =
        aliases.filter { (_, path) -> own.any { it == path || it.startsWith("$path/") || path.startsWith("$it/") } }

    /**
     * What [mountinfo], Linux's `/proc/self/mountinfo`, mounts of the project at [root] besides the project
     * itself: each mount point with the root-relative directory it shows. A mount names the directory of
     * its file system it shows, so the project's place in that file system is read from its own mount.
     */
    fun mounted(mountinfo: String, root: String): List<Pair<String, String>> {
        // `id parent major:minor root mount-point options...`, a space in a path written `\040`.
        val mounts = mountinfo.lineSequence().map { it.split(' ') }.filter { it.size > 5 }
            .map { Mount(device = it[2], root = unescaped(it[3]), point = unescaped(it[4])) }.toList()
        // The last of two on one point hides the other.
        val holding = mounts.asReversed().filter { beneath(root, it.point) != null }.maxByOrNull { it.point.length } ?: return emptyList()
        val project = joined(holding.root, beneath(root, holding.point)!!)
        return mounts.filter { it.device == holding.device }.mapNotNull { mount ->
            val path = beneath(mount.root, project)?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
            (mount.point to path).takeUnless { mount.point == joined(root, path) }
        }.distinct()
    }

    /** What [listing], the output of Windows' `subst`, gives a drive of its own inside the project at [root]. */
    fun substituted(listing: String, root: String): List<Pair<String, String>> {
        val project = root.replace('\\', '/').trimEnd('/')
        return listing.lineSequence().mapNotNull { SUBST.matchEntire(it.trim()) }.mapNotNull { line ->
            val target = line.groupValues[2].replace('\\', '/').trimEnd('/')
            if (!target.startsWith("$project/", ignoreCase = true)) null
            else line.groupValues[1] to target.substring(project.length + 1)
        }.toList()
    }

    private data class Mount(val device: String, val root: String, val point: String)

    /** Where [path] is below [directory], empty for the directory itself; null when it is neither. */
    private fun beneath(path: String, directory: String): String? = when {
        path == directory -> ""
        directory == "/" -> path.removePrefix("/")
        path.startsWith("$directory/") -> path.substring(directory.length + 1)
        else -> null
    }

    private fun joined(directory: String, path: String) =
        if (path.isEmpty()) directory else directory.trimEnd('/') + "/" + path

    private fun unescaped(field: String) = OCTAL.replace(field) { it.groupValues[1].toInt(8).toChar().toString() }

    private fun subst(): String {
        val process = ProcessBuilder("subst").redirectErrorStream(true).start()
        process.outputStream.close()
        val listing = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
        return listing
    }

    private val OCTAL = Regex("""\\([0-7]{3})""")

    /** `Z:\: => C:\project\build\resources\test` */
    private val SUBST = Regex("""([A-Za-z]:)\\?: => (.+)""")
}
