package io.github.zeuspizza.yoriwake.gradle.change

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Digests of regular files kept for one build, so a jar on many test tasks' classpaths is read once.
 * A file is told by its path, length and modification time; a directory's own do not move when a
 * file in it is rewritten, so only files are kept. Never kept across builds: a file rewritten with
 * its length and time unchanged would stay hidden.
 */
internal class DigestMemo {
    private data class Stat(val path: String, val kind: String, val length: Long, val modified: Long)

    private val digests = ConcurrentHashMap<Stat, String>()

    /** [compute]'s digest of [file], or the one kept for it; [kind] tells apart the ways one file is digested. */
    fun digest(file: File, kind: String, compute: () -> String): String {
        val stat = runCatching {
            val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            Stat(file.absolutePath, kind, attributes.size(), attributes.lastModifiedTime().to(TimeUnit.NANOSECONDS))
        }.getOrNull() ?: return compute()
        digests[stat]?.let { return it }
        // Computed outside the map: a jar may take long to read, and a map bin's lock holds others.
        return compute().also { if (it != ClasspathFiles.UNREADABLE) digests[stat] = it }
    }
}
