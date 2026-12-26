package io.github.zeuspizza.yoriwake.gradle.change

import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import java.io.File

/** [KeptSources.input], asked when Gradle fingerprints the task, as [ChangedContentSource] is. */
internal abstract class KeptSourcesSource : ValueSource<String, KeptSourcesSource.Parameters> {

    interface Parameters : ValueSourceParameters {
        val rootDir: Property<String>
        val mapDir: Property<String>

        /** The change set, and the [KeptSources.among] it. */
        val changed: ListProperty<String>
        val sources: ListProperty<String>
    }

    override fun obtain(): String =
        KeptSources.input(File(parameters.mapDir.get()), File(parameters.rootDir.get()), parameters.changed.get(), parameters.sources.get())
}
