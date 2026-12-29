package io.github.zeuspizza.yoriwake.gradle.capture

import java.io.File
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters

/** What the map's [ProbeStore] holds, as an input of a test task whose run may carry it: read as the task runs. */
internal abstract class ProbeStoreSource : ValueSource<String, ProbeStoreSource.Parameters> {

    interface Parameters : ValueSourceParameters {
        val mapDir: Property<String>
    }

    override fun obtain(): String =
        runCatching { MapProvenance.digest(File(parameters.mapDir.get()), listOf(ProbeStore.FILE)) }.getOrDefault("unreadable")
}
