package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.capture.ValueDigests.Match
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathFiles
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.change.RealPlace
import java.io.File
import java.security.SecureRandom

/**
 * What `complementStampStrict` adds to a selection record's stamp: the test JVM's working directory,
 * the variables the map's tests read by name, and the files they read by path that git does not
 * track. Each of [components] is kept as a map keeps a value, under a [salt] of the record's own: the
 * record travels without its map.
 */
internal data class ExtendedStamp(val salt: String, val components: Map<String, String>) {

    /**
     * One run's side. A selecting run's names come from the map at [mapDir], a complement's from the
     * record alone, so both compare the same ones though their maps differ.
     */
    class Source(
        private val mapDir: File,
        private val rootDir: File,
        private val workingDir: File?,
        private val classpath: Collection<File>,
        private val view: EnvironmentFingerprint.View?,
        private val rules: EnvironmentFingerprint.Rules?,
        private val protection: ValueDigests.Protection,
        private val key: String? = ValueDigests.key(),
        /** The files a directory read by path may hold, as the classpath stamp's walk has a budget. */
        private val maxFiles: Int = ClasspathFiles.MAX_FILES,
    ) {
        /** What a selecting run's start stores, and what its log says of it in [notes]. */
        fun record(notes: MutableList<String> = mutableListOf()): ExtendedStamp {
            val salt = ByteArray(SALT_BYTES).also(SecureRandom()::nextBytes)
            val components = sortedMapOf(WORKING_DIR to workingDirForm(salt))
            val names = EnvironmentFingerprint.variableReads(mapDir)
            when {
                view == null || rules == null -> components[EVERY_VARIABLE] = unmatched("the environment of the test JVM could not be read")
                names == null -> components[EVERY_VARIABLE] = unmatched("which variables the tests read was not observed")
                else -> {
                    components += EnvironmentFingerprint.readForms(view, names, salt, rules, protection)
                    if (AgentContract.ENV_READ_WHOLE in names) {
                        notes += "a test read the whole environment; the selection record holds only the variables read by name"
                    }
                }
            }
            components += files(salt)
            if (protection.withheld.isNotEmpty()) {
                notes += "the selection record holds only whether these are set, as their names look secret: " +
                    "${ValueDigests.listNames(protection.withheld)}; set ${ValueDigests.KEY_VARIABLE} on both runs to compare them"
            }
            return ExtendedStamp(EnvironmentFingerprint.hex(salt), components)
        }

        private fun workingDirForm(salt: ByteArray): String {
            val dir = workingDir?.absoluteFile?.normalize() ?: return unmatched("it could not be told")
            val name = dir.relativeToOrNull(rootDir.absoluteFile.normalize())?.invariantSeparatorsPath?.takeUnless { it.startsWith("..") }
            return EnvironmentFingerprint.digest(salt, WORKING_DIR, name?.let { "<root>/$it" } ?: dir.path)
        }

        private fun files(salt: ByteArray): Map<String, String> {
            fun unknown(why: String) = mapOf(EVERY_FILE to unmatched(why))
            val reads = PathIgnore.recordedReads(mapDir) ?: return unknown("the map does not list them")
            if (AgentContract.FIRST_TOUCH_ANY in reads) return unknown("a test may have read every file")
            // What the agents read as the JVM starts is no test's: JaCoCo's jar, unpacked where a machine's Gradle puts it.
            val paths = TestInputs.readByPath(reads, rootDir, classpath)
                .filterNot { it.substringAfterLast('/') in setOf(WARM_UP, "jacocoagent.jar") }
            // A tracked file is told by the commit and the clean tree, but for a link to what git does not track.
            val tracked = TestInputs.trackedPaths(rootDir, paths) ?: return unknown("git could not say which of them it tracks")
            val links = linksToUntracked(paths.filter { it in tracked }) ?: return unknown("git could not say which of them it tracks")
            var left = maxFiles
            val components = sortedMapOf<String, String>()
            for (path in paths.filter { it !in tracked || it in links }) {
                val file = File(rootDir, path)
                val below = if (file.isDirectory) filesBelow(file) { --left < 0 } else if (--left < 0) null else emptyList()
                below ?: return unknown("they are more than $maxFiles, the most that are read")
                if (file.isDirectory) components[DIRECTORY + path] = names(salt, path, below)
                // Each file of a directory by its own name, which may be a secret's.
                (if (file.isDirectory) below.map { "$path/$it" } else listOf(path)).forEach { each ->
                    val component = FILE + each
                    val content = TestInputs.contentOf(File(rootDir, each))
                    components[component] =
                        if (protection.hide(TestInputs.namesOf(rootDir, each), file = true, comparedBefore = false) != null) protection.fileForm(salt, component, content)
                        else EnvironmentFingerprint.digest(salt, component, content)
                }
            }
            return components
        }

        /** Those of [tracked] that are, or lie below, a link to a file outside the project or one git does not track; null when it could not say. */
        private fun linksToUntracked(tracked: List<String>): Set<String>? {
            val root = RealPlace.of(rootDir)
            val targets = tracked.associateWith { path -> TestInputs.targetOf(root, path) }
                .filter { (path, target) -> target != File(root, path) }
            fun inside(target: File) = target.takeIf { it.startsWith(root) }?.relativeTo(root)?.invariantSeparatorsPath
            val held = TestInputs.trackedPaths(rootDir, targets.values.mapNotNull(::inside).distinct()) ?: return null
            return targets.filterValues { inside(it) !in held }.keys
        }

        /** The first component in which this run differs from [recorded], as a reader names it, or null. */
        fun mismatch(recorded: ExtendedStamp): String? {
            val salt = saltOf(recorded.salt) ?: return "what $SETTING recorded, which cannot be read"
            recorded.components.entries.firstOrNull { it.value.startsWith(UNMATCHED) }
                ?.let { (component, form) -> return "${describe(component)}: ${form.removePrefix(UNMATCHED)}" }
            if (workingDirForm(salt) != recorded.components[WORKING_DIR]) return describe(WORKING_DIR)
            if (view == null || rules == null) return "${describe(EVERY_VARIABLE)}: the environment of the test JVM could not be read"
            val (files, others) = (recorded.components - WORKING_DIR).entries.partition { it.key.startsWith(FILE) }
            val (directories, variables) = others.partition { it.key.startsWith(DIRECTORY) }
            val matches = EnvironmentFingerprint.compareReads(view, variables.associate { it.key to it.value }, salt, rules, key) +
                directories.associate { (component, form) ->
                    var left = maxFiles
                    val path = component.removePrefix(DIRECTORY)
                    val below = File(rootDir, path).takeIf(File::isDirectory)?.let { dir -> filesBelow(dir) { --left < 0 } }
                    component to if (below != null && names(salt, path, below) == form) Match.SAME else Match.DIFFERENT
                } +
                files.associate { (component, form) ->
                    val file = File(rootDir, component.removePrefix(FILE))
                    // A file when it was recorded.
                    component to if (file.isDirectory) Match.DIFFERENT else ValueDigests.compareFile(form, salt, key, component, TestInputs.contentOf(file))
                }
            matches.entries.firstOrNull { it.value == Match.DIFFERENT }?.let { return describe(it.key) }
            return matches.entries.firstOrNull { it.value != Match.SAME }?.let { "${describe(it.key)}: ${ValueDigests.uncomparable(it.key, it.value)}" }
        }
    }

    companion object {
        /** Named by what a reader is told of a stamp only one of the two runs extended. */
        const val SETTING = "complementStampStrict"

        private const val SALT_BYTES = 16

        /** The name of a file that is not there, by which yoriwake's agent warms its hooks up. */
        private const val WARM_UP = "yoriwake-warm-up"
        private const val WORKING_DIR = "workingDir"
        private const val FILE = "file:"
        private const val DIRECTORY = "dir:"
        private const val EVERY_FILE = "$FILE*"
        private const val EVERY_VARIABLE = "env:*"

        /** Before why a component cannot be compared; no run's matches it. */
        private const val UNMATCHED = "unmatched:"

        private fun unmatched(why: String) = UNMATCHED + why

        private fun saltOf(hex: String): ByteArray? =
            runCatching { hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }.getOrNull()?.takeIf { it.size == SALT_BYTES }

        private fun describe(component: String): String = when {
            component == WORKING_DIR -> "the test JVM's working directory"
            component == EVERY_FILE -> "the files its tests read by path"
            component == EVERY_VARIABLE -> "the environment variables its tests read"
            component.startsWith(FILE) -> "`${component.removePrefix(FILE)}`, which a test reads by its path"
            component.startsWith(DIRECTORY) -> "the files below `${component.removePrefix(DIRECTORY)}`, which a test reads by its path"
            else -> "the environment variable `${EnvironmentFingerprint.variableOf(component)}`, which a test reads"
        }

        /** The files below [directory] by their paths in it; null once [spent], asked per file, says they are too many. */
        private fun filesBelow(directory: File, spent: () -> Boolean): List<String>? {
            val below = mutableListOf<String>()
            for (each in directory.walkTopDown().filter(File::isFile)) {
                if (spent()) return null
                below += each.relativeTo(directory).invariantSeparatorsPath
            }
            return below.sorted()
        }

        private fun names(salt: ByteArray, path: String, below: List<String>) =
            EnvironmentFingerprint.digest(salt, DIRECTORY + path, below.joinToString("\u0000"))
    }
}
