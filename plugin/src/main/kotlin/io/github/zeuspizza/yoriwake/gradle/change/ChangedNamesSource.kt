package io.github.zeuspizza.yoriwake.gradle.change

import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import java.io.File
import java.security.MessageDigest

/**
 * What a selecting run's configuration takes from the text of the changed sources: which names they
 * declare. A value source, so a second edit of a changed file costs the configuration cache its entry
 * only when it declares other types or stops holding code; the run splits the change set again itself.
 */
internal abstract class ChangedNamesSource : ValueSource<String, ChangedNamesSource.Parameters> {

    interface Parameters : ValueSourceParameters {
        val rootDir: Property<String>

        /** As the change set names them. */
        val paths: ListProperty<String>
    }

    override fun obtain(): String =
        Names.of(ChangeDetection.split(parameters.paths.get(), File(parameters.rootDir.get()))).encode()

    /** The [digest] of the change set as it was split, standing in for it as a task input, and its [unmappable] paths. */
    data class Names(val digest: String, val unmappable: List<String>) {

        fun encode(): String = (listOf(digest) + unmappable).joinToString("\u0000")

        companion object {
            fun decode(value: String): Names = value.split('\u0000').let { Names(it.first(), it.drop(1)) }

            fun of(change: ChangeDetection.Change): Names {
                val digest = MessageDigest.getInstance("SHA-256")
                (change.classPrefixes.sorted() + "\u0000" + change.unmappablePaths.sorted())
                    .forEach { digest.update(it.toByteArray(Charsets.UTF_8)); digest.update(0) }
                return Names(digest.digest().joinToString("") { "%02x".format(it) }, change.unmappablePaths.toList())
            }
        }
    }
}
