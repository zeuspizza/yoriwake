package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import java.io.File
import java.io.Serializable

/**
 * What a test task runs its tests with apart from its classpath and its test classes: the build
 * tool's version, the task's or execution's settings, its JVM arguments, its environment and the
 * files it takes in. A test sees a build file's edit only through these, the classpath and the
 * class bytes, so a selecting run whose changed build files leave this record equal hands the edit
 * to the rules that judge the classpath and the bytes instead of running every test.
 *
 * It follows [EnvironmentFingerprint]'s life: written pending by a capturing run before its test
 * JVM starts, folded into the map by the decode, values digested with the map's salt after the
 * checkout, user and tool homes are replaced by placeholders. It is read only when a build file
 * changed, so a map without it narrows everything else as before.
 */
internal object TestInputs {

    /** Written by a capturing run before its test JVM starts, folded into the map by its decode. */
    const val PENDING_FILE = "test-inputs.pending"

    /** Each test JVM of the map to the id of its record in [BLOCKS_FILE]. */
    const val FILE = "test-inputs.tsv"

    /** Each record by id, one component per line. */
    const val BLOCKS_FILE = "test-inputs-blocks.tsv"

    /** The name a component of the files a task the test task depends on wrote starts with. */
    const val DEPENDENCY_OUTPUT = "out:"

    /**
     * The name a component of a file beneath the root a test read starts with, when git does not
     * track it and no classpath entry holds it: the build wrote it, and an edit may change it.
     */
    const val BUILT_READ = "read:"

    /** Says the decode looked for [BUILT_READ] files: `recorded`, or `unknown` when it could not. */
    private const val BUILT_READS = "reads"

    /**
     * One test task's or execution's record before it is digested: component name to value. [plain]
     * names the components stored as they are (versions), every other value is digested.
     */
    data class View(val components: Map<String, String>, val plain: Set<String> = emptySet()) : Serializable {
        private companion object {
            private const val serialVersionUID = 1L
        }
    }

    sealed interface Verdict {
        data object Matches : Verdict

        /** [component] is the first that differs; its value is never shown. */
        data class Changed(val component: String) : Verdict

        data class Unrecorded(val reason: String) : Verdict
    }

    /** [view] as the map stores it: each value normalized by [rules], and digested with [salt] unless plain. */
    fun compute(view: View, salt: ByteArray, rules: EnvironmentFingerprint.Rules): Map<String, String> =
        view.components.entries.associateTo(sortedMapOf()) { (name, value) ->
            val normalized = rules.normalize(value)
            name to if (name in view.plain) normalized.ifEmpty { "-" } else EnvironmentFingerprint.digest(salt, name, normalized)
        }

    /** Writes [view]'s record for the decode to fold in, creating the map's salt if it has none. */
    fun writePending(mapDir: File, view: View, rules: EnvironmentFingerprint.Rules) {
        val components = compute(view, EnvironmentFingerprint.saltOf(mapDir), rules)
        writeAtomically(File(mapDir, PENDING_FILE), components.entries.joinToString("") { Tsv.join(it.key, it.value) + "\n" })
    }

    /** The pending record, or null when there is none or it cannot be read whole. */
    fun readPending(mapDir: File): Map<String, String>? = runCatching {
        val text = File(mapDir, PENDING_FILE).takeIf(File::isFile)?.readText() ?: return null
        if (!text.endsWith("\n")) return null
        val components = sortedMapOf<String, String>()
        text.trimEnd('\n').split('\n').forEach { line ->
            val parts = Tsv.split(line)
            if (parts.size != 2 || parts[0].isEmpty()) return null
            components[parts[0]] = parts[1]
        }
        components.takeIf { it.isNotEmpty() }
    }.getOrNull()

    /**
     * Rewrites the map's two tables: the rows of the [retained] JVMs and the records they name, and
     * a row per JVM of this capture for [pending]. With no [pending], this capture's JVMs get no row,
     * and until the next capture records one a build file's edit forces, or with `narrowDependencies`
     * is judged by its text.
     */
    fun write(mapDir: File, retained: Collection<String>, decodedJvms: List<String>, pending: Map<String, String>?) {
        val keep = retained.toHashSet()
        val rows = EnvironmentFingerprint.readTable(File(mapDir, FILE), 2).orEmpty().filter { it[0] in keep }
        val blocks = readBlocks(mapDir).orEmpty()
        val kept = rows.map { it[1] }.toHashSet()
        val table = blocks.filterKeys { it in kept }.toMutableMap()
        val newRows = rows.map { Tsv.join(it[0], it[1]) }.toMutableList()
        if (pending != null) {
            val id = EnvironmentFingerprint.idOf(pending)
            table[id] = pending
            decodedJvms.forEach { newRows += Tsv.join(it, id) }
        }
        writeAtomically(File(mapDir, BLOCKS_FILE), table.entries.sortedBy { it.key }.joinToString("") { (id, components) ->
            components.entries.sortedBy { it.key }.joinToString("") { Tsv.join(id, it.key, it.value) + "\n" }
        })
        writeAtomically(File(mapDir, FILE), newRows.distinct().sorted().joinToString("") { "$it\n" })
    }

    /**
     * Compares [view] with the record of every JVM of the map that ran a test. A JVM without one, a
     * table that cannot be read whole, or no salt is [Verdict.Unrecorded].
     */
    fun check(mapDir: File, view: View, rules: EnvironmentFingerprint.Rules): Verdict {
        val jvms = runCatching { EnvironmentFingerprint.jvmsWithPositions(mapDir) }.getOrNull()
            ?: return Verdict.Unrecorded("the map's test positions could not be read")
        if (jvms.isEmpty()) return Verdict.Matches
        val salt = EnvironmentFingerprint.readSalt(mapDir) ?: return Verdict.Unrecorded(UNRECORDED)
        val rows = EnvironmentFingerprint.readTable(File(mapDir, FILE), 2)?.associate { it[0] to it[1] }
            ?: return Verdict.Unrecorded(UNRECORDED)
        val blocks = readBlocks(mapDir) ?: return Verdict.Unrecorded(UNRECORDED)
        val ids = jvms.map { rows[it] ?: return Verdict.Unrecorded(UNRECORDED) }.toSortedSet()
        val current = compute(view, salt, rules)
        for (id in ids) {
            val recorded = blocks[id]?.takeIf { EnvironmentFingerprint.idOf(it) == id }?.filterKeys { !builtRead(it) }
                ?: return Verdict.Unrecorded(UNRECORDED)
            val first = (recorded.keys + current.keys).sorted().firstOrNull { recorded[it] != current[it] } ?: continue
            return Verdict.Changed(first)
        }
        return Verdict.Matches
    }

    private fun builtRead(component: String) = component.startsWith(BUILT_READ) || component == BUILT_READS

    /**
     * [pending] with each file beneath [rootDir] a test JVM read ([resourceTouches], the decode's
     * rows) that git does not track and none of [classpath] holds, by its content, digested with the
     * map's salt: an archive's entry stands for the archive. yoriwake's own state, under `.gradle`
     * and `.yoriwake`, is left out. When git cannot tell, or [rootDir] or [classpath] is unknown, a
     * marker makes [builtReads] null, so a later acceptance by effect is forced; [check] ignores it.
     */
    fun withBuiltReads(
        mapDir: File,
        pending: Map<String, String>,
        resourceTouches: List<String>,
        rootDir: File?,
        classpath: Collection<File>?,
    ): Map<String, String> {
        val unknown = pending + (BUILT_READS to "unknown")
        if (rootDir == null || classpath == null) return unknown
        val root = rootDir.absoluteFile.normalize()
        val entries = classpath.map { it.absoluteFile.normalize() }
        val read = resourceTouches.map(Tsv::split)
            .filter { it.size == 4 && it[2] == io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RESOURCE_READ }
            .map { it[3].substringBefore("!/") }
            .filter { it != io.github.zeuspizza.yoriwake.agent.contract.AgentContract.FIRST_TOUCH_ANY && !it.startsWith(".gradle/") && !it.startsWith(".yoriwake/") }
            .distinct()
            .filter { path -> File(root, path).absoluteFile.normalize().let { file -> entries.none { file.startsWith(it) } } }
        if (read.isEmpty()) return pending + (BUILT_READS to "recorded")
        val git = io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection.directRunner(root)
        val tracked = read.chunked(500).flatMap { chunk -> git.run(listOf("ls-files", "--cached", "--") + chunk.map { "./$it" }) ?: return unknown }.toSet()
        val salt = EnvironmentFingerprint.saltOf(mapDir)
        return pending + (BUILT_READS to "recorded") + read.filter { it !in tracked }.associate { path ->
            BUILT_READ + path to EnvironmentFingerprint.digest(salt, BUILT_READ + path, contentOf(File(root, path)))
        }
    }

    /**
     * The files [withBuiltReads] recorded for any test JVM of the map, each to whether its content
     * now differs; null when some JVM's record holds none, or says they could not be told.
     */
    fun builtReads(mapDir: File, rootDir: File): Map<String, Boolean>? {
        val jvms = runCatching { EnvironmentFingerprint.jvmsWithPositions(mapDir) }.getOrNull() ?: return null
        val rows = EnvironmentFingerprint.readTable(File(mapDir, FILE), 2)?.associate { it[0] to it[1] } ?: return null
        val blocks = readBlocks(mapDir) ?: return null
        val salt = EnvironmentFingerprint.readSalt(mapDir) ?: return null
        val recorded = mutableMapOf<String, MutableSet<String>>()
        for (id in jvms.map { rows[it] ?: return null }.toSet()) {
            val record = blocks[id] ?: return null
            if (record[BUILT_READS] != "recorded") return null
            record.filterKeys { it.startsWith(BUILT_READ) }.forEach { (name, value) -> recorded.getOrPut(name.removePrefix(BUILT_READ)) { mutableSetOf() } += value }
        }
        return recorded.mapValues { (path, digests) ->
            EnvironmentFingerprint.digest(salt, BUILT_READ + path, contentOf(File(rootDir, path))) !in digests || digests.size > 1
        }
    }

    /** [file]'s content as a digest, `absent` when there is none, as every component of a file's content reads it. */
    fun contentOf(file: File): String = runCatching {
        if (!file.isFile) return@runCatching "absent"
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        EnvironmentFingerprint.hex(digest.digest())
    }.getOrDefault("unreadable")

    private const val UNRECORDED =
        "the map records no test inputs for its test JVMs; a map recorded before they were recorded looks like this, " +
            "and the next capture records them"

    private fun readBlocks(mapDir: File): Map<String, Map<String, String>>? =
        EnvironmentFingerprint.readTable(File(mapDir, BLOCKS_FILE), 3)?.groupBy({ it[0] }, { it[1] to it[2] })
            ?.mapValues { (_, components) -> components.toMap() }
}
