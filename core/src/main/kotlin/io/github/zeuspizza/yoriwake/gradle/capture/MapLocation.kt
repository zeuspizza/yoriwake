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
