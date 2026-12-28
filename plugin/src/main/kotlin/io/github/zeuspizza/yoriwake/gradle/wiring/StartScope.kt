package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import java.io.File

/**
 * What a run's test JVMs start with, for the decode to record: the [packages] of the compiled
 * classes the loaded-class union may speak for, and the [effective] scope of JaCoCo's agent, null
 * when it is not known. The test task's first action begins the file ([CompiledScope]) and
 * [LastLook] completes it. The decode reads it instead of the configured scope, which neither the
 * compiled packages nor `includes` a build's own action sets are in: a map that claimed a scope the
 * agent never had would read a class nobody watched as one no test runs.
 */
internal class StartScope(val packages: Set<String>, val effective: EffectiveScope?) {

    companion object {
        private const val PENDING_FILE = "start-scope.pending"
        private const val PACKAGE = "package\t"
        private const val END = "end"

        internal fun file(mapDir: File) = File(mapDir, PENDING_FILE)

        /** Starts this run's file, in place of one an earlier run left. */
        fun begin(mapDir: File, packages: Set<String>) {
            val file = file(mapDir)
            file.delete()
            file.parentFile.mkdirs()
            writeAtomically(file, packages.sorted().joinToString("") { "$PACKAGE$it\n" })
        }

        /**
         * Adds [effective], or that it is not known, to the file [begin] left. Without one there is
         * nothing to complete: the task is not one yoriwake captures.
         */
        fun complete(mapDir: File, effective: EffectiveScope?) {
            val file = file(mapDir)
            if (!file.isFile) return
            runCatching { writeAtomically(file, file.readText() + effective?.serialize().orEmpty() + "$END\n") }
                .onFailure { runCatching { file.delete() } }
        }

        /** This run's, read once and removed; null when there is none or it was not completed. */
        fun take(mapDir: File): StartScope? {
            val file = file(mapDir)
            val text = runCatching { file.takeIf(File::isFile)?.readText() }.getOrNull()
            runCatching { file.delete() }
            val lines = text?.removeSuffix("\n")?.split('\n') ?: return null
            return of(lines)
        }

        /** As [take], leaving it for the decode. */
        fun read(mapDir: File): StartScope? =
            runCatching { file(mapDir).readText() }.getOrNull()?.removeSuffix("\n")?.split('\n')?.let(::of)

        private fun of(lines: List<String>): StartScope? {
            if (lines.last() != END) return null
            val (packages, scope) = lines.dropLast(1).partition { it.startsWith(PACKAGE) }
            return StartScope(packages.mapTo(mutableSetOf()) { it.removePrefix(PACKAGE) }, EffectiveScope.parse(scope.joinToString("\n")))
        }

        /**
         * The prefixes the run's records are kept by, none for every class: the [configured] ones and
         * those of the scope the agent had. An include that is no prefix (`*`, `*.core.*`) adds none:
         * the decode keeps every record under a scope its prefixes do not hold whole.
         */
        fun patterns(configured: List<String>, start: StartScope?): List<String> {
            val effective = start?.effective ?: return configured
            if (configured.isEmpty()) return emptyList()
            val had = effective.includes.map(EffectiveScope::prefixOf)
                .filter { name -> name.isNotEmpty() && name.none { it in "*?:" } }
            return (configured + had.filter { name -> configured.none { name == it || name.startsWith("$it.") } }).distinct()
        }
    }
}
