package io.github.zeuspizza.yoriwake.gradle.change

import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * The content of the changed paths a selecting run cannot see on the classpath, as an input of the
 * test task: the change set's own input holds their names, which a second edit does not move. Asked
 * when Gradle fingerprints the task and never while configuring, which would make each file an input
 * of the configuration-cache entry.
 */
internal abstract class ChangedContentSource : ValueSource<String, ChangedContentSource.Parameters> {

    interface Parameters : ValueSourceParameters {
        val rootDir: Property<String>

        /** The repository's top directory, set only when the build lies below it. */
        val repositoryDir: Property<String>

        /** As the change set names them. */
        val paths: ListProperty<String>
    }

    override fun obtain(): String =
        digest(File(parameters.rootDir.get()), parameters.repositoryDir.orNull?.let(::File), parameters.paths.get())

    companion object {
        /**
         * One digest over the state of each of [paths]. One outside the build's root is named from
         * [repositoryDir], and its name does not say which it is, so both places are read.
         */
        fun digest(rootDir: File, repositoryDir: File?, paths: Collection<String>): String {
            val digest = MessageDigest.getInstance("SHA-256")
            paths.sorted().forEach { path ->
                digest.update(path.toByteArray(Charsets.UTF_8))
                digest.update(0)
                listOfNotNull(rootDir, repositoryDir).forEach { base ->
                    digest.update(stateOf(base, path).toByteArray(Charsets.UTF_8))
                    digest.update(0)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        /** A file's content, the state of a directory git lists as one path, or that nothing is there. */
        private fun stateOf(base: File, path: String): String {
            val name = unquoted(path)
            val file = File(base, name ?: path)
            return when {
                name == null -> unknown()
                file.isFile -> "file " + ChangedFileSource.stateOf(file)
                file.isDirectory -> "directory " + IgnoredDirectorySource.stateOf(file)
                // A name this JVM cannot spell is never found, whatever is there: it counts each time.
                runCatching(file::toPath).isFailure -> unknown()
                else -> "absent"
            }
        }

        /** Never the same as before, so the task runs again. */
        private fun unknown() = "unknown ${System.nanoTime()}"

        /**
         * [path] as the file system has it: git writes a name with a byte outside ASCII, a quote, a
         * backslash or a control character as a quoted C string, whose octal escapes are UTF-8 bytes.
         * Null for a name in another encoding.
         */
        fun unquoted(path: String): String? {
            if (path.length < 2 || !path.startsWith('"') || !path.endsWith('"')) return path
            val bytes = ByteArrayOutputStream()
            val inner = path.substring(1, path.length - 1)
            var i = 0
            while (i < inner.length) {
                // Up to the next escape as a whole: a character outside the basic plane is two of a string's.
                val escape = inner.indexOf('\\', i).takeIf { it in 0 until inner.length - 1 } ?: inner.length
                bytes.write(inner.substring(i, escape).toByteArray(Charsets.UTF_8))
                if (escape == inner.length) break
                i = escape + 1
                val octal = inner.substring(i, minOf(i + 3, inner.length)).takeWhile { it in '0'..'7' }
                if (octal.length == 3) {
                    bytes.write(octal.toInt(8))
                    i += 3
                } else {
                    val escaped = inner[i++]
                    bytes.write(ESCAPES[escaped] ?: escaped.code)
                }
            }
            // Strict, where a string of the bytes would hold a replacement character.
            return runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString() }.getOrNull()
        }

        private val ESCAPES = mapOf('a' to 7, 'b' to 8, 't' to 9, 'n' to 10, 'v' to 11, 'f' to 12, 'r' to 13)
    }
}
