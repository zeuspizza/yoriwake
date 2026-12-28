package io.github.zeuspizza.yoriwake.gradle.change

import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest

/**
 * What tells one content of a changed file from another: its digest, or its size and time when it is
 * larger than [MAX_READ_BYTES] or cannot be read. An untracked file in the change set can be a heap
 * dump, or one a container's root user wrote, and neither may fail the build or be read whole into
 * memory. A value source, so a reused configuration-cache entry sees the change.
 */
internal abstract class ChangedFileSource : ValueSource<String, ChangedFileSource.Parameters> {

    interface Parameters : ValueSourceParameters {
        val file: Property<String>
    }

    override fun obtain(): String = stateOf(File(parameters.file.get()))

    companion object {
        private const val MAX_READ_BYTES = 64L * 1024 * 1024
        private const val BUFFER_BYTES = 64 * 1024

        /** The state of [file], as the class says, and whether it can be executed, which Windows tells of every file. */
        fun stateOf(file: File): String = contentOf(file) + if (File.separatorChar == '/' && file.canExecute()) " executable" else ""

        private fun contentOf(file: File): String {
            val stat = "${file.length()} ${file.lastModified()}"
            if (file.length() > MAX_READ_BYTES) return stat
            return runCatching {
                val digest = MessageDigest.getInstance("SHA-256")
                DigestInputStream(file.inputStream(), digest).use { input ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (input.read(buffer) >= 0) Unit
                }
                digest.digest().joinToString("") { "%02x".format(it) }
            }.getOrDefault(stat)
        }
    }
}
