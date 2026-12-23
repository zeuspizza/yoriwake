package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import java.io.File

/**
 * What the build says when a test JVM could not list the tests it left out for GraalVM's native test
 * image. The image is made from those lists alone, so nothing later would say that it lacks them.
 */
internal object NativeImageIds {

    /** Whether a test JVM of the last run, whose record parts are in [mapDir], could not list what it left out. */
    fun notListed(mapDir: File): Boolean = line("", mapDir) != null

    /** The line for the last test run, whose record parts are in [mapDir]; null when every list was written. */
    fun line(taskPath: String, mapDir: File): String? {
        val note = "${AgentContract.NOTE_PREFIX}${AgentContract.NATIVE_TEST_IDS_NOTE}\t"
        // One failure speaks for every test JVM's: they share the directory.
        val fields = mapDir.listFiles { file ->
            file.name.startsWith("${AgentContract.DECISIONS_FILE}.") && file.name.endsWith(AgentContract.DECISIONS_PART_SUFFIX)
        }.orEmpty().firstNotNullOfOrNull { part ->
            runCatching { part.useLines { lines -> lines.firstOrNull { it.startsWith(note) } } }.getOrNull()
        }?.let { Tsv.split(it.removePrefix(note)) } ?: return null
        return "[yoriwake] $taskPath: could not list the tests this run left out in ${fields[0]} " +
            "(${fields.getOrElse(1) { "" }}), so a GraalVM native test image made from there lacks them. " +
            "Run every test before making that image."
    }
}
