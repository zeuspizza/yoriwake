package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.change.RealPlace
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

    /**
     * The name a component of a file git tracks that a test read by its path starts with, under
     * `lineEndingsStrict`: git reports no change of one that differs only by the checkout's line endings.
     */
    const val TRACKED_READ = "tracked:"

    /**
     * The name a component starts with for each file the recording's checkout converted, by its path,
     * when some test JVM counts as reading every file.
     */
    private const val CONVERTED = "converted:"

    /**
     * Says a capture under `lineEndingsStrict` looked for [TRACKED_READ] files: [WANTED] until its
     * decode does, then `recorded`, `recorded-all` when the [CONVERTED] ones are listed too, or
     * `unknown` when it could not.
     */
    private const val TRACKED_READS = "tracked-reads"
    private const val WANTED = "wanted"

    /** What a [TRACKED_READ] file whose name is secret is kept as starts with. */
    private const val ENDINGS = "endings:"

    private const val VARIABLE = "env:"
    private const val PROPERTY = "property:"
    private const val FILE_CONTENT = "file:"

    /** What the name of a [DEPENDENCY_OUTPUT] component ends with that stands for every file of a directory. */
    const val WHOLE_DIRECTORY = "/**"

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
            return component.removePrefix(prefix).takeUnless { prefix == DEPENDENCY_OUTPUT && (it in NO_FILE || it.endsWith(WHOLE_DIRECTORY)) }?.let { Named(it, file = true) }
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

    /**
     * Writes [view]'s record for the decode to fold in, creating the map's salt if it has none; with
     * [trackedReads], under `lineEndingsStrict`, the decode adds the tracked files the tests read.
     */
    fun writePending(
        mapDir: File, view: View, rules: EnvironmentFingerprint.Rules, protection: ValueDigests.Protection = rules.protection(),
        trackedReads: Boolean = false,
    ) {
        val wanted = if (trackedReads) mapOf(TRACKED_READS to WANTED) else emptyMap()
        records.writePending(mapDir, compute(view, EnvironmentFingerprint.saltOf(mapDir), rules, protection) + wanted)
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
                ?.filterKeys { !readByATest(it) && it != ValueDigests.PROTECTION }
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

    /** Whether the decode added [component] for what the tests read, which no [View] holds. */
    private fun readByATest(component: String) = component == BUILT_READS || component == TRACKED_READS ||
        listOf(BUILT_READ, TRACKED_READ, CONVERTED).any(component::startsWith)

    /**
     * [pending] with each file beneath [rootDir] a test JVM read ([resourceTouches], the decode's
     * rows) that git does not track and none of [classpath] holds, by its content, digested with the
     * map's salt: an archive's entry stands for the archive. yoriwake's own state, under `.gradle`
     * and `.yoriwake`, and [SUREFIRE_HAND_OVER] are left out. When git cannot tell, or [rootDir] or [classpath] is unknown, a
     * marker makes [builtReads] null, so a later acceptance by effect is forced; [check] ignores it.
     *
     * Under `lineEndingsStrict` the files git does track are recorded as well, for [trackedReads].
     * [jvms] are the map's test JVMs: one with no row saying its reads were recorded may have read
     * every file.
     */
    fun withBuiltReads(
        mapDir: File,
        pending: Map<String, String>,
        resourceTouches: List<String>,
        rootDir: File?,
        classpath: Collection<File>?,
        protection: ValueDigests.Protection = ValueDigests.Protection.NONE,
        jvms: Collection<String> = emptyList(),
    ): Map<String, String> {
        val wanted = pending[TRACKED_READS] == WANTED
        val untold = pending + if (wanted) mapOf(TRACKED_READS to "unknown") else emptyMap()
        val unknown = untold + (BUILT_READS to "unknown")
        if (rootDir == null || classpath == null) return unknown
        val root = rootDir.absoluteFile.normalize()
        val read = readByPath(
            resourceTouches.map(Tsv::split)
                .filter { it.size == 4 && it[2] == io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RESOURCE_READ }.map { it[3] },
            root, classpath,
        )
        fun recorded(prefix: String, paths: List<String>, salt: ByteArray) = paths.associate { path ->
            val content = contentOf(File(root, path))
            prefix + path to if (protection.hidesRead(root, path)) protection.fileForm(salt, prefix + path, content)
            else EnvironmentFingerprint.digest(salt, prefix + path, content)
        }
        // No run compared one before, so a secret one is no guessable digest; as git tracks it, what can
        // differ unreported is how its lines end.
        fun trackedForms(paths: List<String>, salt: ByteArray) = paths.associate { path ->
            val component = TRACKED_READ + path
            component to if (protection.hide(namesOf(root, path), file = true, comparedBefore = false) != null) endingsOf(File(root, path))
            else EnvironmentFingerprint.digest(salt, component, contentOf(File(root, path)))
        }
        val byPath = if (wanted) trackedPaths(root, read) else null
        val trackedReads = when {
            !wanted -> emptyMap()
            byPath == null -> mapOf(TRACKED_READS to "unknown")
            !anyReadsEveryFile(resourceTouches, jvms) ->
                trackedForms(read.filter { it in byPath }, EnvironmentFingerprint.saltOf(mapDir)) + (TRACKED_READS to "recorded")
            else -> converted(root)?.let { converted ->
                trackedForms(read.filter { it in byPath }, EnvironmentFingerprint.saltOf(mapDir)) +
                    converted.associate { CONVERTED + it to "crlf" } + (TRACKED_READS to "recorded-all")
            } ?: mapOf(TRACKED_READS to "unknown")
        }
        if (read.isEmpty()) return pending + (BUILT_READS to "recorded") + trackedReads
        val git = io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection.directRunner(root)
        val tracked = commandLines(read).flatMap { chunk -> git.run(listOf("ls-files", "--cached", "--") + chunk.map { "./$it" }) ?: return unknown }.toSet()
        return pending + (BUILT_READS to "recorded") + trackedReads +
            recorded(BUILT_READ, read.filter { it !in tracked && it !in byPath.orEmpty() }, EnvironmentFingerprint.saltOf(mapDir))
    }

    /**
     * Those of [reads], as the map lists what a test JVM read, that are files of the project's own no
     * entry of [classpath] holds, relative to [root]: an archive's entry stands for the archive.
     */
    fun readByPath(reads: Collection<String>, root: File, classpath: Collection<File>): List<String> {
        val entries = classpath.map { it.absoluteFile.normalize() }
        return reads.map { it.substringBefore("!/") }
            .filter { it != io.github.zeuspizza.yoriwake.agent.contract.AgentContract.FIRST_TOUCH_ANY && !it.startsWith(".gradle/") && !it.startsWith(".yoriwake/") }
            .filterNot { SUREFIRE_HAND_OVER.matches(it.substringAfterLast('/')) }
            .distinct()
            .filter { path -> File(root, path).absoluteFile.normalize().let { file -> entries.none { file.startsWith(it) } } }
    }

    /** Whether some of [jvms] read every file, or has no row that says its reads were recorded. */
    private fun anyReadsEveryFile(resourceTouches: List<String>, jvms: Collection<String>): Boolean {
        val rows = resourceTouches.map(Tsv::split).filter { it.size == 4 }
        val recorded = rows.filter { it[2] == io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RESOURCE_RECORDED }.mapTo(hashSetOf()) { it[0] }
        return jvms.any { it !in recorded } || rows.any { it[3] == io.github.zeuspizza.yoriwake.agent.contract.AgentContract.FIRST_TOUCH_ANY }
    }

    /**
     * Those of [paths] git tracks, a submodule's included; null when git could not say. Not the listing
     * [withBuiltReads] always made, which quotes a name that is not ASCII, so it passes for untracked.
     */
    fun trackedPaths(root: File, paths: List<String>): Set<String>? =
        commandLines(paths).flatMapTo(hashSetOf()) { chunk ->
            val listed = io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection.rawGit(
                root, listOf("--literal-pathspecs", "ls-files", "-z", "--cached", "--recurse-submodules", "--") + chunk.map { "./$it" },
            ) ?: return null
            listed.split('\u0000').filter(String::isNotEmpty)
        }

    /** [paths] in parts one command line can take: Windows allows 32,767 characters in all. */
    internal fun commandLines(paths: List<String>): List<List<String>> {
        val parts = mutableListOf<MutableList<String>>()
        var length = 0
        for (path in paths) {
            // The path, `./`, and the quotes and space around it.
            val each = path.length + 5
            if (parts.isEmpty() || length + each > COMMAND_LINE) {
                parts += mutableListOf<String>()
                length = 0
            }
            parts.last() += path
            length += each
        }
        return parts
    }

    private const val COMMAND_LINE = 24_000

    /** The names the file at [path] below [root] goes by: each link on the way to it too, as any of them may be the secret one. */
    fun namesOf(root: File, path: String): List<String> {
        fun nameIn(top: File, file: File) = (file.relativeToOrNull(top)?.takeUnless { it.path.startsWith("..") } ?: file).invariantSeparatorsPath
        return (listOf(path) + linked(root, path).map { nameIn(root, it) } + nameIn(RealPlace.of(root), targetOf(root, path))).distinct()
    }

    /** Each file the links at [path] below [root] lead to, one after another. */
    private fun linked(root: File, path: String): List<File> = runCatching {
        generateSequence(File(root, path).toPath()) { at ->
            at.takeIf(java.nio.file.Files::isSymbolicLink)?.let { it.resolveSibling(java.nio.file.Files.readSymbolicLink(it)).normalize() }
        }.drop(1).take(MAX_LINKS).map { it.toFile() }.toList()
    }.getOrDefault(emptyList())

    /** The file [path] below [root] is, whatever links lead to it. */
    fun targetOf(root: File, path: String): File = RealPlace.of(File(root, path))

    private const val MAX_LINKS = 40

    private fun converted(root: File): List<String>? = io.github.zeuspizza.yoriwake.gradle.report.DoctorGaps.convertedText(
        io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection.directRunner(root), listOf(""),
    )

    /**
     * What this checkout holds with other bytes than the one a test JVM was recorded in: [read], the
     * tracked files a test read by their path, and [converted], those only one of the two converts,
     * for a JVM that counts as reading every file.
     */
    class TrackedReads(val read: Set<String>, val converted: Set<String>)

    /**
     * The map's [TrackedReads] against [rootDir]; null when some test JVM's record holds none, as in a
     * map recorded without `lineEndingsStrict`, or when git could not say what this checkout converts.
     */
    fun trackedReads(mapDir: File, rootDir: File): TrackedReads? {
        val records = recordsOfTestJvms(mapDir) ?: return null
        val salt = EnvironmentFingerprint.readSalt(mapDir) ?: return null
        val states = records.map { it[TRACKED_READS] }
        if (states.any { it != "recorded" && it != "recorded-all" }) return null
        val read = records.flatMap { it.entries }.filter { it.key.startsWith(TRACKED_READ) }.distinctBy { it.key to it.value }
            .filter { (component, form) ->
                val file = File(rootDir, component.removePrefix(TRACKED_READ))
                if (form.startsWith(ENDINGS)) form != endingsOf(file)
                else form != EnvironmentFingerprint.digest(salt, component, contentOf(file))
            }.mapTo(sortedSetOf()) { it.key.removePrefix(TRACKED_READ) }
        val listed = records.filter { it[TRACKED_READS] == "recorded-all" }
        if (listed.isEmpty()) return TrackedReads(read, emptySet())
        val now = converted(rootDir)?.toSet() ?: return null
        return TrackedReads(
            read,
            listed.flatMapTo(sortedSetOf()) { record ->
                val then = record.keys.filter { it.startsWith(CONVERTED) }.mapTo(hashSetOf()) { it.removePrefix(CONVERTED) }
                (then - now) + (now - then)
            },
        )
    }

    /** The record of each of the map's test JVMs, each once; null when one has none, or they cannot be read. */
    private fun recordsOfTestJvms(mapDir: File): List<Map<String, String>>? {
        val jvms = runCatching { EnvironmentFingerprint.jvmsWithPositions(mapDir) }.getOrNull() ?: return null
        val rows = records.readRows(mapDir) ?: return null
        val blocks = records.readBlocks(mapDir) ?: return null
        return jvms.map { rows[it] ?: return null }.distinct().map { blocks[it] ?: return null }
    }

    /**
     * The files [withBuiltReads] recorded for any test JVM of the map, each to whether its content
     * now differs, or cannot be compared for want of the key it was recorded under; null when some
     * JVM's record holds none, or says they could not be told.
     */
    fun builtReads(mapDir: File, rootDir: File, key: String? = ValueDigests.key()): Map<String, Boolean>? {
        val records = recordsOfTestJvms(mapDir) ?: return null
        val salt = EnvironmentFingerprint.readSalt(mapDir) ?: return null
        val recorded = mutableMapOf<String, MutableSet<String>>()
        for (record in records) {
            if (record[BUILT_READS] != "recorded") return null
            record.filterKeys { it.startsWith(BUILT_READ) }.forEach { (name, value) -> recorded.getOrPut(name.removePrefix(BUILT_READ)) { mutableSetOf() } += value }
        }
        return recorded.mapValues { (path, digests) ->
            digests.size > 1 ||
                ValueDigests.compareFile(digests.first(), salt, key, BUILT_READ + path, contentOf(File(rootDir, path))) != ValueDigests.Match.SAME
        }
    }

    /** How [file]'s lines end, which tells nothing else of it: how many with `\r\n` of how many. */
    private fun endingsOf(file: File): String = ENDINGS + runCatching {
        if (!file.isFile) return@runCatching "absent"
        val text = file.readText(Charsets.ISO_8859_1)
        "${text.windowedSequence(2).count { it == "\r\n" }}/${text.count { it == '\n' }}"
    }.getOrDefault("unreadable")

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
