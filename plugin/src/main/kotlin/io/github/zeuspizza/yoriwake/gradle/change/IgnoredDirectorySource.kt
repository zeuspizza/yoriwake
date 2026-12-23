package io.github.zeuspizza.yoriwake.gradle.change

import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * What tells one state of a changed directory git lists as one path from another. For a submodule or a
 * clone, what its own git says: the commit checked out, and the names, sizes and times of the files it
 * lists as changed, so a build's ignored outputs in it move nothing. For a link, the text of the link.
 * A value source, so a reused configuration-cache entry sees the change.
 */
internal abstract class IgnoredDirectorySource : ValueSource<String, IgnoredDirectorySource.Parameters> {

    interface Parameters : ValueSourceParameters {
        val rootDir: Property<String>
        val path: Property<String>
    }

    override fun obtain(): String = stateOf(File(parameters.rootDir.get(), parameters.path.get()))

    companion object {
        /** Two status letters and a space precede each path. */
        private const val STATUS_WIDTH = 3

        /** The state of [file], a directory git lists as one path or a file in one. */
        fun stateOf(file: File): String {
            val path = file.toPath()
            return when {
                // Never followed: one naming a directory above itself would have no end.
                Files.isSymbolicLink(path) -> Files.readSymbolicLink(path).toString()
                File(file, ".git").exists() -> repositoryState(file)
                file.isDirectory -> ""
                else -> "${file.length()} ${file.lastModified()}"
            }
        }

        private fun repositoryState(directory: File): String {
            val head = ChangeDetection.exec(directory, listOf("rev-parse", "HEAD"))
            val status = ChangeDetection.exec(
                directory, listOf("status", "--porcelain", "-z", "--no-renames", "--untracked-files=all", "--ignore-submodules=none"),
            )
            if (status == ChangeDetection.FAILED || status == ChangeDetection.TIMED_OUT) return unknown()
            val changed = status.split('\u0000').filter { it.length > STATUS_WIDTH }
                // As in the change set itself: a marker the Kotlin plugin rewrites in every build is no change.
                .filterNot { it.startsWith("??") && NotRead.isKotlinState(it.substring(STATUS_WIDTH)) }
            return head.trim() + changed.joinToString("") { line ->
                val file = File(directory, line.substring(STATUS_WIDTH))
                // Listed as there, yet not found or refused: a name this JVM's encoding cannot spell.
                val state = runCatching {
                    stateOf(file).takeIf { 'D' in line.take(2) || Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS) }
                }.getOrNull()
                "\u0000$line\u0000${state ?: unknown()}"
            }
        }

        /** Never the same as before, so the task runs again. */
        private fun unknown() = "unknown ${System.nanoTime()}"
    }
}
