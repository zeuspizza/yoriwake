package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale

/**
 * Where a test task's coverage map lives.
 *
 * Under the host's own state directory (`.gradle/` on Gradle, `.yoriwake/` on Maven), not its
 * build output: a map costs a full suite run to rebuild and must survive `clean`. One directory
 * per test task (on Maven, per Surefire or Failsafe execution), so two never share a record
 * sequence space.
 */
internal object MapLocation {

    /**
     * What stands in for the project cache directory [cacheDir] above the maps of the build at [rootDir]: a
     * directory of its own below it when [linked], a git worktree beside another, keeps it somewhere else,
     * where the main checkout or another worktree may keep it too. Two worktrees never write one map.
     */
    fun homeFor(rootDir: File, cacheDir: File, linked: Boolean): File {
        val root = canonical(rootDir)
        if (!linked || canonical(cacheDir).startsWith(root)) return cacheDir
        return File(cacheDir, "$OF_WORKTREES/${fingerprint(root.path)}")
    }

    /** Whether [rootDir] lies in a git worktree beside the clone's main one: its `.git` is a file that names a directory of the clone's. */
    fun isLinkedWorktree(rootDir: File): Boolean = gitDirectory(rootDir)?.let { File(it, COMMON).isFile } ?: false

    /** The git directory every worktree of [rootDir]'s clone shares, or null when it lies in none. */
    fun commonGitDirectory(rootDir: File): File? = runCatching {
        val own = gitDirectory(rootDir) ?: return null
        val common = File(own, COMMON).takeIf(File::isFile)?.readText()?.trim()?.let(::File) ?: return own
        (if (common.isAbsolute) common else File(own, common.path)).canonicalFile.takeIf(File::isDirectory)
    }.getOrNull()

    /** The git directory of [rootDir]'s own worktree, read from the files: asking git would cost every recording a process. */
    private fun gitDirectory(rootDir: File): File? = runCatching {
        val git = generateSequence(rootDir.absoluteFile, File::getParentFile).map { File(it, ".git") }.firstOrNull(File::exists) ?: return null
        if (git.isDirectory) return git
        val named = File(git.readText().trim().removePrefix("gitdir:").trim())
        (if (named.isAbsolute) named else File(git.parentFile, named.path)).takeIf(File::isDirectory)
    }.getOrNull()

    /** Names the shared directory in a linked worktree's own. A submodule's, which `.git` names as well, has none. */
    private const val COMMON = "commondir"

    private fun canonical(file: File): File = runCatching { file.canonicalFile }.getOrDefault(file.absoluteFile)

    private const val OF_WORKTREES = "yoriwake-worktrees"

    /** The map directory for one test task. */
    fun forTask(gradleUserSubdir: File, taskPath: String): File =
        File(File(gradleUserSubdir, AgentContract.MAP_ROOT_DIR), sanitize(taskPath))

    /**
     * Turns a task path into a directory name that no other task path can produce.
     *
     * The readable part is lossy (`:` is illegal on Windows), so a hash of the full task path is
     * appended: otherwise `:app:test` and a root task `app-test` collide, as do `:App:test` and
     * `:app:test` on a case-insensitive filesystem.
     */
    fun sanitize(taskPath: String): String {
        val readable = taskPath.trim(':')
            .replace(':', '-')
            .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
            .ifEmpty { "root" }
        return "$readable-${fingerprint(taskPath)}"
    }

    /**
     * The bytes of [mapDir] a CI cache keeps: all of it but its top-level raw records and selection
     * file, which the cache leaves out. Null when the directory or anything in it cannot be read.
     */
    fun cachedSize(mapDir: File): Long? = runCatching {
        if (!mapDir.isDirectory) return null
        val raw = File(mapDir, AgentContract.RAW_DIR).toPath()
        val selection = File(mapDir, AgentContract.SELECTION_FILE).toPath()
        var total = 0L
        Files.walkFileTree(mapDir.toPath(), object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes) =
                if (dir == raw) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (file != selection) total += attrs.size()
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = throw exc
        })
        total
    }.getOrNull()

    /** [bytes] in the largest binary unit up to MiB that keeps it at one or more, one decimal. */
    fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
        else -> String.format(Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024.0))
    }

    /** Short, stable, and only ever used to disambiguate — not for integrity. */
    private fun fingerprint(value: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        return digest.take(4).joinToString("") { "%02x".format(it) }
    }
}
