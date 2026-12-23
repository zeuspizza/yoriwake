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
 * checkout, user and tool homes are replaced by placeholders, and one whose name is secret kept as
 * [ValueDigests] says. It is read only when a build file changed, so a map without it narrows
 * everything else as before.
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

    private const val VARIABLE = "env:"
    private const val PROPERTY = "property:"
    private const val FILE_CONTENT = "file:"

    /** Paths no file has, which [DEPENDENCY_OUTPUT] components go by. */
    private val NO_FILE = setOf("?", "outside-root")

    /**
     * What Surefire and Failsafe write for the test JVM they start, new for each and read as it starts:
     * every system property in one file, a secret among them, all of which the record compares already.
     */
    private val SUREFIRE_HAND_OVER = Regex("""surefire(booter|_\d+)?-?\d+(_\d+)?(tmp|\.jar)""")

    /** Says the decode looked for [BUILT_READ] files: `recorded`, or `unknown` when it could not. */
    private const val BUILT_READS = "reads"

    /**
     * One test task's or execution's record before it is digested: component name to value. [plain]
     * names the components stored as they are (versions), every other value is digested. [named]
     * holds, for a component whose text is made of several values, the names some of them have.
     */
    data class View(
        val components: Map<String, String>,
        val plain: Set<String> = emptySet(),
        val named: Map<String, List<NamedText.Span>> = emptyMap(),
    ) : Serializable {
        private companion object {
            private const val serialVersionUID = 1L
        }
    }

    sealed interface Verdict {
        data object Matches : Verdict

        /** [component] is the first that differs; its value is never shown. */
        data class Changed(val component: String) : Verdict

        data class Unrecorded(val reason: String) : Verdict

        /** Nothing differs, and a value recorded under a key this run does not have could not be compared. */
        data class Uncomparable(val reason: String) : Verdict
    }

    /** The name a component goes by, a path when it is a [file]'s content. */
    private class Named(val name: String, val file: Boolean)

    /** Null for a component that names nothing of the build's. */
    private fun nameOf(component: String): Named? {
        for (prefix in listOf(VARIABLE, PROPERTY)) if (component.startsWith(prefix)) return Named(component.removePrefix(prefix), file = false)
        for (prefix in listOf(FILE_CONTENT, DEPENDENCY_OUTPUT, BUILT_READ)) if (component.startsWith(prefix)) {
            return component.removePrefix(prefix).takeUnless { prefix == DEPENDENCY_OUTPUT && it in NO_FILE }?.let { Named(it, file = true) }
        }
        return null
    }

    private fun isKeys(component: String) = component.startsWith(VARIABLE) && ValueDigests.isKeyVariable(component.removePrefix(VARIABLE))

    private fun textOf(view: View, component: String) = NamedText(view.components.getValue(component), view.named[component].orEmpty())

    /**
     * [view] as the map stores it: each value normalized by [rules], and digested with [salt] unless
     * plain, or kept as [protection] says when its name is secret.
     */
    fun compute(
        view: View,
        salt: ByteArray,
        rules: EnvironmentFingerprint.Rules,
        protection: ValueDigests.Protection = rules.protection(),
    ): Map<String, String> {
        val recorded = sortedMapOf<String, String>()
        view.components.filterKeys { !isKeys(it) }.forEach { (component, value) ->
            val name = nameOf(component)
            when {
                component in view.plain -> recorded[component] = rules.normalize(value).ifEmpty { "-" }
                name != null && protection.secretName(listOf(name.name), name.file) != null -> recorded[component] =
                    if (name.file) protection.fileForm(salt, component, value) else protection.form(salt, component, rules.normalize(value))
                else -> {
                    val told = name != null && protection.left(listOf(name.name), name.file)
                    recorded += SecretParts.record(component, textOf(view, component), salt, protection, told, normalize = rules::normalize)
                }
            }
        }
        protection.marker(salt)?.let { recorded[ValueDigests.PROTECTION] = it }
        return recorded
    }

    /** Writes [view]'s record for the decode to fold in, creating the map's salt if it has none. */
    fun writePending(
        mapDir: File, view: View, rules: EnvironmentFingerprint.Rules, protection: ValueDigests.Protection = rules.protection(),
    ) {
        records.writePending(mapDir, compute(view, EnvironmentFingerprint.saltOf(mapDir), rules, protection))
    }

    /** Every record of the map, by id; empty when they cannot be read. */
    fun recorded(mapDir: File): Collection<Map<String, String>> = records.readBlocks(mapDir)?.values.orEmpty()

    /** The pending record, or null when there is none or it cannot be read whole. */
    fun readPending(mapDir: File): Map<String, String>? = records.readPending(mapDir)

    /**
     * Rewrites the map's two tables: the rows of the [retained] JVMs and the records they name, and
     * a row per JVM of this capture for [pending]. With no [pending], this capture's JVMs get no row,
     * and until the next capture records one a build file's edit forces, or with `narrowDependencies`
     * is judged by its text. Whether a retained row was dropped is returned; see [JvmRecords.write].
     */
    fun write(mapDir: File, retained: Collection<String>, decodedJvms: List<String>, pending: Map<String, String>?) =
        records.write(mapDir, retained, decodedJvms, pending)

    /**
     * Compares [view] with the record of every JVM of the map that ran a test. A JVM without one, a
     * table that cannot be read whole, or no salt is [Verdict.Unrecorded]. Every component of every
     * record is read before one that cannot be compared is answered, so a difference is never hidden.
     */
    fun check(mapDir: File, view: View, rules: EnvironmentFingerprint.Rules, key: String? = ValueDigests.key()): Verdict {
        val jvms = runCatching { EnvironmentFingerprint.jvmsWithPositions(mapDir) }.getOrNull()
            ?: return Verdict.Unrecorded("the map's test positions could not be read")
        if (jvms.isEmpty()) return Verdict.Matches
        val salt = EnvironmentFingerprint.readSalt(mapDir) ?: return Verdict.Unrecorded(UNRECORDED)
        val rows = records.readRows(mapDir)
            ?: return Verdict.Unrecorded(UNRECORDED)
        val blocks = records.readBlocks(mapDir) ?: return Verdict.Unrecorded(UNRECORDED)
        val ids = jvms.map { rows[it] ?: return Verdict.Unrecorded(UNRECORDED) }.toSortedSet()
        var uncomparable: String? = null
        for (id in ids) {
            val recorded = blocks[id]?.takeIf { EnvironmentFingerprint.idOf(it) == id }
                ?.filterKeys { !builtRead(it) && it != ValueDigests.PROTECTION }
                ?: return Verdict.Unrecorded(UNRECORDED)
            val matches = compare(view, recorded, salt, rules, key)
            matches.entries.firstOrNull { it.value == ValueDigests.Match.DIFFERENT }?.let { return Verdict.Changed(it.key) }
            uncomparable = uncomparable ?: matches.entries.firstOrNull { it.value != ValueDigests.Match.SAME }
                ?.let { ValueDigests.uncomparable(it.key, it.value) }
        }
        return uncomparable?.let(Verdict::Uncomparable) ?: Verdict.Matches
    }

    /** Each component of [view] and of [recorded], in order, and whether it is the same; see [SecretParts.compare]. */
    private fun compare(
        view: View, recorded: Map<String, String>, salt: ByteArray, rules: EnvironmentFingerprint.Rules, key: String?,
    ): Map<String, ValueDigests.Match> {
        val matches = recorded.keys.associateWithTo(sortedMapOf()) { ValueDigests.Match.DIFFERENT }
        view.components.filterKeys { !isKeys(it) }.forEach { (component, value) ->
            val form = recorded[component]
            when {
                form != null && component in view.plain ->
                    if (form == rules.normalize(value).ifEmpty { "-" }) matches[component] = ValueDigests.Match.SAME
                form != null && nameOf(component)?.file == true ->
                    matches[component] = ValueDigests.compareFile(form, salt, key, component, value)
                else -> matches += SecretParts.compare(component, textOf(view, component), recorded, salt, key, rules::normalize)
            }
        }
        return matches
    }

    private fun builtRead(component: String) = component.startsWith(BUILT_READ) || component == BUILT_READS

    /**
     * [pending] with each file beneath [rootDir] a test JVM read ([resourceTouches], the decode's
     * rows) that git does not track and none of [classpath] holds, by its content, digested with the
     * map's salt: an archive's entry stands for the archive. yoriwake's own state, under `.gradle`
     * and `.yoriwake`, and [SUREFIRE_HAND_OVER] are left out. When git cannot tell, or [rootDir] or [classpath] is unknown, a
     * marker makes [builtReads] null, so a later acceptance by effect is forced; [check] ignores it.
     */
    fun withBuiltReads(
        mapDir: File,
        pending: Map<String, String>,
        resourceTouches: List<String>,
        rootDir: File?,
        classpath: Collection<File>?,
        protection: ValueDigests.Protection = ValueDigests.Protection.NONE,
    ): Map<String, String> {
        val unknown = pending + (BUILT_READS to "unknown")
        if (rootDir == null || classpath == null) return unknown
        val root = rootDir.absoluteFile.normalize()
        val entries = classpath.map { it.absoluteFile.normalize() }
        val read = resourceTouches.map(Tsv::split)
            .filter { it.size == 4 && it[2] == io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RESOURCE_READ }
            .map { it[3].substringBefore("!/") }
            .filter { it != io.github.zeuspizza.yoriwake.agent.contract.AgentContract.FIRST_TOUCH_ANY && !it.startsWith(".gradle/") && !it.startsWith(".yoriwake/") }
            .filterNot { SUREFIRE_HAND_OVER.matches(it.substringAfterLast('/')) }
            .distinct()
            .filter { path -> File(root, path).absoluteFile.normalize().let { file -> entries.none { file.startsWith(it) } } }
        if (read.isEmpty()) return pending + (BUILT_READS to "recorded")
        val git = io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection.directRunner(root)
        val tracked = read.chunked(500).flatMap { chunk -> git.run(listOf("ls-files", "--cached", "--") + chunk.map { "./$it" }) ?: return unknown }.toSet()
        val salt = EnvironmentFingerprint.saltOf(mapDir)
        return pending + (BUILT_READS to "recorded") + read.filter { it !in tracked }.associate { path ->
            val content = contentOf(File(root, path))
            if (!protection.hidesFile(path)) protection.left(listOf(path), file = true)
            BUILT_READ + path to if (protection.hidesFile(path)) protection.fileForm(salt, BUILT_READ + path, content)
            else EnvironmentFingerprint.digest(salt, BUILT_READ + path, content)
        }
    }

    /**
     * The files [withBuiltReads] recorded for any test JVM of the map, each to whether its content
     * now differs, or cannot be compared for want of the key it was recorded under; null when some
     * JVM's record holds none, or says they could not be told.
     */
    fun builtReads(mapDir: File, rootDir: File, key: String? = ValueDigests.key()): Map<String, Boolean>? {
        val jvms = runCatching { EnvironmentFingerprint.jvmsWithPositions(mapDir) }.getOrNull() ?: return null
        val rows = records.readRows(mapDir) ?: return null
        val blocks = records.readBlocks(mapDir) ?: return null
        val salt = EnvironmentFingerprint.readSalt(mapDir) ?: return null
        val recorded = mutableMapOf<String, MutableSet<String>>()
        for (id in jvms.map { rows[it] ?: return null }.toSet()) {
            val record = blocks[id] ?: return null
            if (record[BUILT_READS] != "recorded") return null
            record.filterKeys { it.startsWith(BUILT_READ) }.forEach { (name, value) -> recorded.getOrPut(name.removePrefix(BUILT_READ)) { mutableSetOf() } += value }
        }
        return recorded.mapValues { (path, digests) ->
            digests.size > 1 ||
                ValueDigests.compareFile(digests.first(), salt, key, BUILT_READ + path, contentOf(File(rootDir, path))) != ValueDigests.Match.SAME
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

    private val records = JvmRecords(PENDING_FILE, FILE, BLOCKS_FILE, naturalOrder())
}
