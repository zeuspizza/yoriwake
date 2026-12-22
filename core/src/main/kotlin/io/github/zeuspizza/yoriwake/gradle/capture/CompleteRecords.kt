package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import java.io.File

/**
 * Every record each test JVM finished writing under [recordsDir], in worker and sequence order. The index row is written after its record, so a record a killed JVM left half
 * written has no row, or a row whose length its file does not match.
 */
internal fun completeRecords(recordsDir: File): List<File> =
    recordsDir.listFiles { f: File -> f.isDirectory && f.name.startsWith(AgentContract.WORKER_DIR_PREFIX) }
        .orEmpty().sortedBy(File::getName).flatMap { worker ->
            val index = File(worker, AgentContract.INDEX_FILE)
            if (!index.isFile) return@flatMap emptyList()
            index.readLines().mapNotNull { line ->
                val parts = Tsv.split(line)
                val sequence = parts.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
                val length = parts.getOrNull(2)?.toLongOrNull() ?: return@mapNotNull null
                File(worker, String.format(AgentContract.EXEC_FILE_FORMAT, sequence))
                    .takeIf { parts.size == 5 && it.isFile && it.length() == length }
            }
        }
