package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import java.io.File

/**
 * The names [LinkedPaths] gives the changed paths, for a run's configuration. A value source, so that a
 * reused configuration-cache entry sees a link that came, went or leads elsewhere.
 */
internal abstract class LinkedNamesSource : ValueSource<Map<String, String>, LinkedNamesSource.Parameters> {

    interface Parameters : ValueSourceParameters {
        val rootDir: Property<String>

        /** As the change set names them. */
        val paths: ListProperty<String>
    }

    override fun obtain(): Map<String, String> =
        File(parameters.rootDir.get()).let { root -> LinkedPaths.of(root, parameters.paths.get(), LetterCase.of(root)) }
}
