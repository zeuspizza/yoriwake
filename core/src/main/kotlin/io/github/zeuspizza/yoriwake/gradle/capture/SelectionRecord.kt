package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.SelectionRecordFile
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathFiles
import io.github.zeuspizza.yoriwake.gradle.change.DigestMemo
import io.github.zeuspizza.yoriwake.gradle.change.ReadByPath
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.change.TrackedText
import io.github.zeuspizza.yoriwake.gradle.change.TransformedEntries
import io.github.zeuspizza.yoriwake.gradle.report.DoctorGaps
import io.github.zeuspizza.yoriwake.gradle.wiring.AgentJar
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/**
 * `selection.tsv`: the tests a selecting run that narrowed ran to an outcome, stamped with what
 * decided what they exercised. A complement run leaves exactly those tests out, so every doubt about
 * a run's record removes it instead of writing it: a missing record only costs a full run.
 *
 * The stamp is read at the run's start ([Start]) and checked again at its decode: the commit and a
 * clean tree at both ends, then the task, the build, the classpath and the task's configuration. The
 * test JVM adds its own identity to each decision record, and the records must agree.
 */
internal object SelectionRecord {

    /** The stamp read where the run starts, with the run's token; the decode consumes it. */
    const val START_FILE = "selection-start.pending"

    /** What decides what a run's tests exercised, as the daemon sees it. Compared field by field. */
    data class Stamp(
        /** HEAD, or null when git could not say. */
        val commit: String?,
        /** Whether `git status` reported nothing, untracked files included. */
        val clean: Boolean,
        val task: String,
        /** The build's root directory relative to the repository's top level; empty at the top. */
        val buildRoot: String,
        /** The project's path in the build tree, which differs for an included build. */
        val buildPath: String,
        val classpath: String,
        val configuration: String,
        /** What the tests read by path holds, under `buildOutputStrict` ([ReadByPath.stamp]); empty without it. */
        val readByPath: String = "",
        /** What `complementStampStrict` adds; null where it is off. */
        val extended: ExtendedStamp? = null,
    )

    /**
     * The first field in which a run whose stamp is [now] differs from a [recorded] one, as a reader
     * names it, or null when it differs in none. A tree that is not clean now never matches.
     */
    fun mismatch(recorded: Stamp, now: Stamp): String? = when {
        now.commit == null || now.commit != recorded.commit ->
            "the commit: the record is at ${recorded.commit ?: "an unknown commit"}, this run at ${now.commit ?: "an unknown commit"}"
        !now.clean -> "the working tree, which is not clean"
        now.task != recorded.task -> "the task: ${recorded.task} in the record, ${now.task} here"
        now.buildRoot != recorded.buildRoot || now.buildPath != recorded.buildPath ->
            "the build: ${describe(recorded)} in the record, ${describe(now)} here"
        now.classpath != recorded.classpath -> "the test runtime classpath" + (
            unmatchedReason(now.classpath)?.let { ", whose build output this run could not digest: $it" }
                ?: unmatchedReason(recorded.classpath)?.let { ", whose build output the selecting run could not digest: $it" }
                ?: ""
            )
        now.configuration != recorded.configuration ->
            "the task's configuration (its system properties, JVM arguments or test filters)"
        else -> null
    }

    /**
     * A stamp read where a run starts, its classpath digested only when a comparison can read it: a
     * selecting run that starts at an unknown commit or on a tree that is not clean leaves no record,
     * and a complement whose record differs in the commit, the tree, the task or the build refuses on
     * that field whatever the classpath holds. When it is digested, it reads what [classpathDigest]
     * always reads.
     */
    class Reading(
        commit: String?,
        clean: Boolean,
        task: String,
        buildRoot: String,
        buildPath: String,
        configuration: String,
        /** Under `buildOutputStrict`, [ReadByPath.stamp] given what a record says; null without it, and then no record's is compared. */
        private val readByPath: ((recorded: String?) -> String)? = null,
        /** This run's side of [Stamp.extended], asked last, as it reads files; null where `complementStampStrict` is off. */
        private val extended: ExtendedStamp.Source? = null,
        digest: () -> String,
    ) {
        private val fields = Stamp(commit, clean, task, buildRoot, buildPath, "", configuration)
        private val classpath by lazy(digest)

        /** The stamp a selecting run's start stores; [notes] is given what its log says of the extended part. */
        fun forStart(notes: MutableList<String> = mutableListOf()): Stamp = fields.copy(
            extended = if (fields.commit == null || !fields.clean) null else extended?.record(notes),
            classpath = when {
                fields.commit == null -> notDigested("HEAD could not be read where the run started")
                !fields.clean -> notDigested("the tree was not clean where the run started")
                else -> classpath
            },
            readByPath = if (fields.commit == null || !fields.clean) "" else readByPath?.invoke(null).orEmpty(),
        )

        /** [mismatch] of [recorded] and this reading: the same field, in the same words. */
        fun mismatchWith(recorded: Stamp): String? =
            mismatch(recorded, fields.copy(classpath = recorded.classpath, configuration = recorded.configuration))
                ?: mismatch(recorded, fields.copy(classpath = classpath))
                ?: readByPath?.let { ReadByPath.mismatch(recorded.readByPath, if (recorded.readByPath.isEmpty()) "" else it(recorded.readByPath)) }
                ?: when {
                    recorded.extended != null && extended != null -> extended.mismatch(recorded.extended)
                    recorded.extended == null && extended == null -> null
                    else -> "${ExtendedStamp.SETTING}, which is on in one of the two runs only"
                }
    }

    private fun notDigested(reason: String) = unmatched("not digested: $reason")

    private fun describe(stamp: Stamp) = "${stamp.buildRoot.ifEmpty { "the repository's top level" }} (${stamp.buildPath})"

    /**
     * What a selecting run's first action leaves its decode, and [lateConfiguration], the
     * configuration digest its test JVM starts with, after the task's own `doFirst` actions, once
     * the last look added it.
     */
    class Start(val token: String, val stamp: Stamp, val lateConfiguration: String? = null) {
        fun encode(): String = (
            listOf(
                token, stamp.commit.orEmpty(), stamp.clean.toString(), stamp.task, stamp.buildRoot,
                stamp.buildPath, stamp.classpath, stamp.configuration,
            ) + when {
                // Each part only where a setting asks for it, so a start without one reads as it always did.
                stamp.extended != null -> listOf(lateConfiguration.orEmpty(), stamp.readByPath, stamp.extended.salt) +
                    stamp.extended.components.flatMap { listOf(it.key, it.value) }
                stamp.readByPath.isNotEmpty() -> listOf(lateConfiguration.orEmpty(), stamp.readByPath)
                else -> listOfNotNull(lateConfiguration)
            }
            ).joinToString("\n") { Tsv.escape(it) }

        companion object {
            /** Null for anything [encode] did not write. */
            fun decode(text: String?): Start? {
                val fields = text?.split("\n")?.map(Tsv::unescape) ?: return null
                // The tenth is what the tests read by path; from the eleventh on, the extended part: its
                // salt, then each component and its form.
                if (fields.size !in 8..10 && (fields.size < 13 || fields.size % 2 == 0) || fields[0].isEmpty() || fields[2] !in setOf("true", "false")) return null
                if (fields.getOrElse(9) { "" }.let { it.isNotEmpty() && !ReadByPath.isStamp(it) }) return null
                return Start(
                    fields[0],
                    Stamp(
                        fields[1].ifEmpty { null }, fields[2].toBoolean(), fields[3], fields[4], fields[5], fields[6], fields[7], fields.getOrElse(9) { "" },
                        fields.getOrNull(10)?.let { salt -> ExtendedStamp(salt, fields.drop(11).chunked(2).associate { it[0] to it[1] }) },
                    ),
                    fields.getOrNull(8)?.ifEmpty { null },
                )
            }
        }
    }

    sealed interface Outcome {
        data class Written(val tests: Int) : Outcome

        data class Removed(val reason: String) : Outcome
    }

    fun writeStart(mapDir: File, start: Start) {
        mapDir.mkdirs()
        writeAtomically(File(mapDir, START_FILE), start.encode())
    }

    private fun readStart(mapDir: File): Start? =
        Start.decode(File(mapDir, START_FILE).takeIf(File::isFile)?.let { runCatching { it.readText() }.getOrNull() })

    /** The token a selecting run gave its test JVMs, until [afterSelectingRun] consumes its start; null when none is known. */
    fun runToken(mapDir: File): String? = readStart(mapDir)?.token

    /**
     * After a run that selected: writes the record from this run's decision records, or removes any
     * record when one of them is not this run's, was cut short, or disagrees on the test JVM, when the
     * run did not narrow, or when HEAD or the tree moved or was not clean, an untracked path
     * [buildState] holds aside. Consumes the start reading.
     */
    fun afterSelectingRun(
        mapDir: File,
        rootDir: File,
        ranEverything: Boolean,
        buildState: (String) -> Boolean = { false },
    ): Outcome {
        val start = readStart(mapDir).also { runCatching { File(mapDir, START_FILE).delete() } }
            ?: return remove(mapDir, "the run's start was not recorded")
        if (ranEverything) return remove(mapDir, "the run ran every test")
        val merged = when (val merge = merge(mapDir, start.token)) {
            is Merge.Refused -> return remove(mapDir, merge.reason)
            is Merge.Merged -> merge
        }
        if (!merged.narrowed) return remove(mapDir, "the run did not narrow")
        val git = ChangeDetection.directRunner(rootDir)
        val head = ChangeDetection.head(git)
        val status = ChangeDetection.status(git, buildState)
        when {
            start.stamp.commit == null -> return remove(mapDir, "HEAD could not be read when the run started")
            head != start.stamp.commit -> return remove(mapDir, "HEAD moved during the run")
            !start.stamp.clean -> return remove(mapDir, "the working tree was not clean when the run started")
            status == null -> return remove(mapDir, "git could not say whether the working tree is clean")
            status.isNotEmpty() -> return remove(mapDir, "the working tree was not clean when the run ended (${status.size} paths)")
        }
        val written = runCatching { write(mapDir, start.stamp, start.lateConfiguration, merged.identity, merged.ran) }
        written.exceptionOrNull()?.let { return remove(mapDir, "it could not be written ($it)") }
        return Outcome.Written(merged.ran.size)
    }

    /** After a run asked to select that declined: it ran everything, so no record describes it. */
    fun afterDeclinedRun(mapDir: File): Outcome = remove(mapDir, "the run declined to select")

    /** After a selecting run beside another build's: the start may be the other's, or hold what its last look added. */
    fun afterOverlappedRun(mapDir: File): Outcome {
        File(mapDir, START_FILE).delete()
        return remove(mapDir, "another build ran the test task meanwhile")
    }

    fun read(text: String?): SelectionRecordFile.Result = SelectionRecordFile.read(text)

    /** What a complement run's test JVMs noted: the tests they left out and ran, or why one ran all. */
    class Complemented(val leftOut: Int, val ran: Int, val mismatch: String?) {
        /** The decode's one line about the run. */
        fun line(taskPath: String, commit: String?): String {
            val untouched = "nothing was captured, and the map and ${AgentContract.SELECTION_FILE} are as they were"
            return if (mismatch != null) {
                "[yoriwake] $taskPath: every test ran, because $mismatch; $untouched."
            } else {
                "[yoriwake] $taskPath complemented the selecting run at ${commit?.take(12) ?: "its commit"}: " +
                    "$leftOut tests left out as already run, $ran run; $untouched."
            }
        }
    }

    /** The refusals under which a complement run ran every test. */
    private val FORCED_COMPLEMENT =
        setOf(
            AgentContract.COMPLEMENT_RECORD_MISMATCH_KIND, RefusalKind.LATE_TASK_ACTION.token, RefusalKind.JAVA_AGENT.token,
            RefusalKind.LISTENERS_DEACTIVATED.token, RefusalKind.WRAPPED_TASK_ACTIONS.token,
        )

    fun complemented(mapDir: File): Complemented {
        var leftOut = 0
        var ran = 0
        var mismatch: String? = null
        decisionParts(mapDir).forEach { part ->
            val notes = runCatching { part.readLines() }.getOrDefault(emptyList())
                .filter { it.startsWith(AgentContract.NOTE_PREFIX) }
                .map { Tsv.split(it.removePrefix(AgentContract.NOTE_PREFIX)) }
                .associate { it[0] to it.drop(1) }
            notes[AgentContract.COMPLEMENT_NOTE]?.let { counts ->
                leftOut += counts.getOrNull(0)?.toIntOrNull() ?: 0
                ran += counts.getOrNull(1)?.toIntOrNull() ?: 0
            }
            if (notes[AgentContract.REFUSAL_KIND_NOTE]?.firstOrNull() in FORCED_COMPLEMENT) {
                mismatch = notes[AgentContract.FULL_RUN_REASON_NOTE]?.firstOrNull() ?: "the selection record did not match"
            }
        }
        return Complemented(leftOut, ran, mismatch)
    }

    private fun decisionParts(mapDir: File): List<File> = mapDir.listFiles { file ->
        file.name.startsWith("${AgentContract.DECISIONS_FILE}.") && file.name.endsWith(AgentContract.DECISIONS_PART_SUFFIX)
    }.orEmpty().sortedBy(File::getName)

    /** The daemon's stamp of a usable record. */
    fun stampOf(record: SelectionRecordFile.Result): Stamp {
        val notes = record.notes()
        return Stamp(
            notes[AgentContract.STAMP_COMMIT_NOTE], clean = true,
            task = notes[AgentContract.STAMP_TASK_NOTE].orEmpty(),
            buildRoot = notes[AgentContract.STAMP_BUILD_ROOT_NOTE].orEmpty(),
            buildPath = notes[AgentContract.STAMP_BUILD_PATH_NOTE].orEmpty(),
            classpath = notes[AgentContract.STAMP_CLASSPATH_NOTE].orEmpty(),
            configuration = notes[AgentContract.STAMP_CONFIGURATION_NOTE].orEmpty(),
            readByPath = notes[AgentContract.STAMP_READ_BY_PATH_NOTE].orEmpty(),
            extended = notes[AgentContract.STAMP_EXTENDED_SALT_NOTE]?.let { salt ->
                ExtendedStamp(
                    salt,
                    notes.filterKeys { it.startsWith(AgentContract.STAMP_EXTENDED_NOTE_PREFIX) }
                        .mapKeys { it.key.removePrefix(AgentContract.STAMP_EXTENDED_NOTE_PREFIX) },
                )
            },
        )
    }

    /** The configuration digest a usable record's test JVM started with, or null when it names none. */
    fun lateConfigurationOf(record: SelectionRecordFile.Result): String? =
        record.notes()[AgentContract.STAMP_LATE_CONFIGURATION_NOTE]?.takeIf { it.isNotEmpty() }

    /** The test JVM's identity a usable record was written under. */
    fun identityOf(record: SelectionRecordFile.Result): Map<String, String> =
        record.notes().filterKeys { it.startsWith(AgentContract.JVM_NOTE_PREFIX) }
            .mapKeys { it.key.removePrefix(AgentContract.JVM_NOTE_PREFIX) }

    /**
     * A digest of [files] in order, each named relative to [rootDir] or [gradleUserHome] when under
     * one, so the same resolution on another machine digests alike. A file under one of
     * [readOnlyHomes] is named as its copy in [gradleUserHome] would be, wherever that cache lies.
     *
     * A file or directory outside [rootDir] is digested by its content too, unless it is in Gradle's
     * module cache, whose paths name their content. One in Gradle's transform cache is named and
     * read as the classpath-files table names and reads it, wherever the Gradle user home lies:
     * a snapshot in a local repository or an included
     * build elsewhere can change at the same path between two runs at one commit, and so can what
     * its manifest `Class-Path` names, which is on the test JVM's class path too. What is under
     * [rootDir] is digested by the content of each file of a directory and each entry of a jar,
     * never a jar whole: the commit and a clean tree do not fix a file generated from git state, a
     * property or the clock, and a jar the build rebuilds need not come out byte for byte alike.
     * Under its `.gradle`, which that walk leaves out, each entry is named and read by content, a
     * jar entry by entry: a tool the build fetches there can be replaced in place. The plugin's own
     * agent jar there is named only, and a Gradle user home kept there is read as one elsewhere.
     * When that walk cannot vouch for every file, a manifest names a file that cannot be told or
     * directories of more files than a walk may read, a file or directory from outside the build
     * cannot be read or listed, or the root itself is on the classpath, the digest is one no other
     * run produces, carrying why.
     */
    fun classpathDigest(
        files: Iterable<File>,
        rootDir: File,
        gradleUserHome: File,
        /** Which copies of tracked text files git wrote with `\r\n`; shared within one Maven execution. */
        text: TrackedText = TrackedText(rootDir),
        /** The running build's digests of transformed jars; see [ClasspathFiles.table]. */
        digests: DigestMemo? = null,
        /** The file budget, shared as [ClasspathFiles.table] shares it. */
        maxFiles: Int = ClasspathFiles.MAX_FILES,
        /**
         * Read-only caches laid out as part of [gradleUserHome]: each root, with the path below
         * [gradleUserHome] its files take. On Gradle, the read-only dependency cache's module cache.
         */
        readOnlyHomes: Map<File, String> = ClasspathFiles.readOnlyModuleCache()?.let { mapOf(it to "caches/modules-2") }.orEmpty(),
    ): String {
        val transforms = TransformedEntries(digests ?: DigestMemo()).apply { readAhead(files.toList()) }
        val transformed = mutableListOf<TransformedEntries.Transformed>()
        // The files read in directories from outside the build: any directory may be put there.
        var outside = 0
        val built = mutableListOf<File>()
        // Each entry digested by its content, with its name, for what its manifest's `Class-Path` names.
        val read = mutableListOf<Pair<String, File>>()
        val named = files.map { file ->
            // The walk reads only what is beneath the root, so the root itself would be named only.
            if (file.absoluteFile == rootDir.absoluteFile) return unmatched("the build's root directory is on it")
            val inHome = (sequenceOf(gradleUserHome to "") + readOnlyHomes.entries.asSequence().map { it.toPair() })
                .firstNotNullOfOrNull { (home, prefix) ->
                    file.relativeToOrNull(home)?.takeUnless { it.path.startsWith("..") }?.invariantSeparatorsPath
                        ?.let { if (prefix.isEmpty() || it.isEmpty()) prefix + it else "$prefix/$it" }
                }
            // Before the root, as the classpath-files table does, for a Gradle user home kept in the checkout.
            inHome?.let { transforms.of(file, it) }?.let { entry ->
                val digest = transforms.digest(entry)
                if (digest == ClasspathFiles.UNREADABLE) return unmatched("gradle:$inHome could not be read")
                transformed += entry
                return@map "gradle:${entry.key} $digest"
            }
            file.relativeToOrNull(rootDir)?.takeUnless { it.path.startsWith("..") }?.invariantSeparatorsPath?.let {
                // The walk leaves out the root's `.gradle`, so what the build keeps there is read here;
                // the plugin's own agent jar is told by its path, as a build's jar may share its name.
                if (it.startsWith(".gradle/") && !it.endsWith("/${AgentJar.DIRECTORY}/${AgentJar.RESOURCE}")) when {
                    inHome == null -> {
                        val digest = ClasspathFiles.contentDigest(file)
                        if (digest == ClasspathFiles.UNREADABLE) return unmatched("$it could not be read")
                        read += "root:$it" to file
                        return@map "root:$it " + digest
                    }
                    // A Gradle user home kept there: as with the home outside the root.
                    !inHome.startsWith("caches/modules-2/") -> {
                        read += "root:$it" to file
                        val digest = runCatching { contentDigest(file) { false } }.getOrNull()
                            ?: return unmatched("root:$it could not be read")
                        return@map "root:$it $digest"
                    }
                }
                built += file
                return@map "root:$it"
            }
            if (inHome != null && inHome.startsWith("caches/modules-2/")) return@map "gradle:$inHome"
            val name = inHome?.let { "gradle:$it" } ?: file.invariantSeparatorsPath
            read += name to file
            val digest = runCatching { contentDigest(file) { inHome == null && ++outside > maxFiles } }
                .getOrElse { return unmatched("$name could not be read") }
                ?: return unmatched(ClasspathFiles.outsideBudgetSpent(maxFiles).reason)
            "$name $digest"
        }
        val following = ClasspathFiles.classPathRows(read, files.toList(), gradleUserHome, maxFiles, outside)
            ?: return unmatched(ClasspathFiles.namedBudgetSpent(maxFiles).reason)
        val followed = following.rows
        val beside = transforms.beside(transformed).map { (key, digest) -> "gradle:$key $digest" }
        val content = when (val walk = runCatching {
            ClasspathFiles.walk(built, emptyList(), rootDir, classes = true, text = text, gradleUserHome = gradleUserHome, maxFiles = maxFiles, spent = following.files)
        }
            .getOrElse { ClasspathFiles.Walk.Refused(it.toString()) }) {
            is ClasspathFiles.Walk.Refused -> return unmatched(walk.reason)
            is ClasspathFiles.Walk.Found -> walk.digests
        }
        (followed.entries + content.entries).firstOrNull { it.value == ClasspathFiles.UNREADABLE }
            ?.let { return unmatched("${it.key} could not be read") }
        // Under lineEndingsStrict, what a test may read by its path too: the commit and a clean tree fix
        // a tracked file but for how this checkout writes its line endings.
        val converted = if (!text.byBytes) emptyList() else DoctorGaps.convertedText(ChangeDetection.directRunner(rootDir), listOf(""))
            ?.map { "converted $it" }
            ?: return unmatched("git could not say which files this checkout converts")
        return sha256(converted + named + beside + followed.map { (key, digest) -> "$key $digest" } + content.map { (path, digest) -> "built $path $digest" })
    }

    // The reason rides in the digest so that a complement refusing over it can say why.
    private fun unmatched(reason: String) = "$UNMATCHED${UUID.randomUUID()} $reason"

    /** Why [digest] is one no run matches, or null when it is a digest of content. */
    private fun unmatchedReason(digest: String) = digest.takeIf { it.startsWith(UNMATCHED) }?.substringAfter(' ', "")

    private const val UNMATCHED = "unmatched:"

    /**
     * A file's bytes, or a directory's files by relative path and bytes; `absent` when neither.
     * Null once [overBudget] says so, asked per file of a directory before anything is read.
     * Throws when a directory in it cannot be listed or a file cannot be read.
     */
    private fun contentDigest(file: File, overBudget: () -> Boolean): String? {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        fun add(each: File) = each.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        when {
            file.isFile -> add(file)
            file.isDirectory -> {
                val found = mutableListOf<Pair<String, File>>()
                for (each in file.walkTopDown().onFail { _, failure -> throw failure }.filter(File::isFile)) {
                    if (overBudget()) return null
                    found += each.relativeTo(file).invariantSeparatorsPath to each
                }
                found.sortedBy { it.first }
                    .forEach { (path, each) -> digest.update(path.toByteArray(Charsets.UTF_8)); digest.update(0); add(each) }
            }
            else -> return "absent"
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * A digest of what a task's configuration decides about its tests: its system properties and JVM
     * arguments other than the plugin's own, its include and exclude patterns, and its framework's
     * filters, each as text. A record travels without its map, so no salt keeps a value in it from
     * being guessed: one [protection] hides is replaced before the digest is made, wherever it
     * stands ([origins] as in [NamedText.read]), and with none hidden the digest is as it always was.
     */
    fun configurationDigest(
        systemProperties: Map<String, Any?>,
        jvmArgs: List<String>,
        patterns: List<String>,
        frameworkFilter: String?,
        protection: ValueDigests.Protection = ValueDigests.Protection.NONE,
        origins: NamedText.Origins = NamedText.Origins.None,
    ): String = sha256(
        systemProperties.filterKeys { !it.startsWith("yoriwake.") }.toSortedMap()
            .map { (key, value) -> "property $key=${recordedValue(protection, key, value.toString(), origins)}" } +
            jvmArgs.map { "jvmArg " + recorded(protection, NamedText.ofArguments(listOf(it), origins)) } + patterns + listOfNotNull(frameworkFilter?.let { "framework $it" })
    )

    /** The [value] of [name] as a configuration's text holds it. */
    fun recordedValue(protection: ValueDigests.Protection, name: String, value: String, origins: NamedText.Origins = NamedText.Origins.None): String =
        recorded(protection, NamedText.Builder().named(listOf(name)) { append(NamedText.ofProperty(name, value, origins)) }.build())

    private fun recorded(protection: ValueDigests.Protection, text: NamedText): String =
        NamedText.mask(text.text, text.spans, { protection.secretName(it.names) }) { span, name, value -> protection.inRecord(name, value, span.openEnded) }

    private fun sha256(lines: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        lines.forEach { digest.update(it.toByteArray(Charsets.UTF_8)); digest.update(0) }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun remove(mapDir: File, reason: String): Outcome {
        File(mapDir, AgentContract.SELECTION_FILE).delete()
        return Outcome.Removed(reason)
    }

    private sealed interface Merge {
        class Merged(val ran: Map<String, String>, val identity: Map<String, String>, val narrowed: Boolean) : Merge

        class Refused(val reason: String) : Merge
    }

    /**
     * Every decision record this run wrote, with their ran lines. A record without this run's token,
     * cut short, or naming another test JVM identity refuses the whole merge; a test JVM that wrote no
     * record only leaves its tests out.
     */
    private fun merge(mapDir: File, token: String): Merge {
        val parts = decisionParts(mapDir)
        if (parts.isEmpty()) return Merge.Refused("no test JVM wrote a decision record")
        val ran = sortedMapOf<String, String>()
        var identity: Map<String, String>? = null
        var narrowed = false
        var fullRun = false
        for (part in parts) {
            val lines = runCatching { part.readLines() }.getOrNull()
                ?: return Merge.Refused("${part.name} could not be read")
            val notes = mutableMapOf<String, String>()
            var rows = 0
            for (line in lines) {
                when {
                    line.startsWith(AgentContract.NOTE_PREFIX) -> {
                        val fields = Tsv.split(line.removePrefix(AgentContract.NOTE_PREFIX))
                        notes[fields[0]] = fields.getOrElse(1) { "" }
                    }
                    line.startsWith(AgentContract.RAN_LINE_PREFIX) -> {
                        val fields = Tsv.split(line.removePrefix(AgentContract.RAN_LINE_PREFIX))
                        if (fields.size == 2) ran[fields[0]] = fields[1]
                    }
                    line.isNotBlank() && !line.startsWith("#") -> rows++
                }
            }
            if (notes[AgentContract.RUN_TOKEN_NOTE] != token) {
                return Merge.Refused("${part.name} was not written by this run")
            }
            if (notes[AgentContract.ROWS_NOTE] != rows.toString()) {
                return Merge.Refused("${part.name} was cut short")
            }
            val own = notes.filterKeys { it.startsWith(AgentContract.JVM_NOTE_PREFIX) }
                .mapKeys { it.key.removePrefix(AgentContract.JVM_NOTE_PREFIX) }
            if (identity != null && identity != own) {
                return Merge.Refused("the test JVMs ran on different runtimes or platforms")
            }
            identity = own
            when (notes[AgentContract.OUTCOME_NOTE]) {
                AgentContract.RUN_NARROWED -> narrowed = true
                AgentContract.RUN_FULL -> fullRun = true
            }
        }
        return Merge.Merged(ran, identity.orEmpty(), narrowed && !fullRun)
    }

    private fun write(
        mapDir: File,
        stamp: Stamp,
        lateConfiguration: String?,
        identity: Map<String, String>,
        ran: Map<String, String>,
    ) {
        val notes = linkedMapOf(
            AgentContract.VERSION_NOTE to AgentContract.SELECTION_VERSION,
            AgentContract.STAMP_COMMIT_NOTE to stamp.commit.orEmpty(),
            AgentContract.STAMP_TASK_NOTE to stamp.task,
            AgentContract.STAMP_BUILD_ROOT_NOTE to stamp.buildRoot,
            AgentContract.STAMP_BUILD_PATH_NOTE to stamp.buildPath,
            AgentContract.STAMP_CLASSPATH_NOTE to stamp.classpath,
            AgentContract.STAMP_CONFIGURATION_NOTE to stamp.configuration,
        )
        if (stamp.readByPath.isNotEmpty()) notes[AgentContract.STAMP_READ_BY_PATH_NOTE] = stamp.readByPath
        lateConfiguration?.let { notes[AgentContract.STAMP_LATE_CONFIGURATION_NOTE] = it }
        stamp.extended?.let { extended ->
            notes[AgentContract.STAMP_EXTENDED_SALT_NOTE] = extended.salt
            extended.components.forEach { (component, form) -> notes[AgentContract.STAMP_EXTENDED_NOTE_PREFIX + component] = form }
        }
        identity.forEach { (key, value) -> notes[AgentContract.JVM_NOTE_PREFIX + key] = value }
        notes[AgentContract.ROWS_NOTE] = ran.size.toString()
        val text = buildString {
            append("# test\toutcome\n")
            notes.forEach { (key, value) -> append(AgentContract.NOTE_PREFIX).append(Tsv.join(key, value)).append('\n') }
            ran.forEach { (test, outcome) -> append(Tsv.join(test, outcome)).append('\n') }
        }
        writeAtomically(File(mapDir, AgentContract.SELECTION_FILE), text)
    }
}
