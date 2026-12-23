package io.github.zeuspizza.yoriwake.gradle.capture

import java.io.File
import java.io.IOException

/**
 * Copies the map at [mapDir] to [copy], for a task that takes a selecting run's steps without
 * touching the map. A test task running beside it replaces its files as it writes them: one that is
 * gone by the time it is copied was a write in progress, and is left out.
 */
internal fun copyMap(mapDir: File, copy: File) {
    mapDir.walkTopDown().forEach { file ->
        val target = File(copy, file.relativeTo(mapDir).path)
        try {
            if (file.isDirectory) target.mkdirs() else file.copyTo(target, overwrite = true)
        } catch (failed: IOException) {
            if (file.exists()) throw failed
        }
    }
}
