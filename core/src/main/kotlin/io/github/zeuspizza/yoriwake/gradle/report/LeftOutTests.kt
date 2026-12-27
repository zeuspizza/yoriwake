package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.gradle.capture.JUnitXmlFailures
import io.github.zeuspizza.yoriwake.gradle.capture.droppedInclude
import io.github.zeuspizza.yoriwake.gradle.capture.readCaptureStamp
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.stream.IntStream

/**
 * After a run of tests somebody named: which other recorded tests ran a class that changed since the
 * map was recorded. A report, which decides nothing. It counts too few wherever it cannot see (a new test,
 * a resource, state shared in a JVM, a test that may be gone), so its line says "at least"; where it cannot tell
 * at all it has no line, and it never says that nothing is left.
 */
internal object LeftOutTests {

    /** [count] tests in [classes], test classes by simple name, the closest to the change first. */
    class Found(val count: Int, val classes: List<String>)

    /**
     * Whether [run] is one to compare: of tests somebody named, that passed, where nothing else ran the task
     * [beside] it. A failure is the news itself, and without a whole journal, as of a task that failed over
     * something else, what ran is not known.
     */
    fun mayTell(run: LastRun.Written, beside: Boolean): Boolean =
        run.status.namesTests && run.whole && !beside && run.outcomes.failures.isEmpty() && run.outcomes.counts.executed > 0

    /** The line for a task that ran named tests; [command] would have yoriwake choose them. */
    fun line(taskPath: String, found: Found, command: String): String {
        val more = found.classes.size - LISTED
        val where = found.classes.take(LISTED).joinToString() + if (more > 0) " and $more more ${if (more == 1) "class" else "classes"}" else ""
        return "[yoriwake] $taskPath: beside the tests that ran here, at least ${found.count} recorded ${if (found.count == 1) "test" else "tests"} " +
            "ran classes that changed since the map was recorded${if (where.isEmpty()) "" else ", in $where"}. " +
            "To let yoriwake choose the tests for the change: $command. Other test tasks are not counted."
    }

    /** [argument] as a shell takes it for one: a project's name may hold a space. */
    fun quoted(argument: String): String =
        if (argument.all { it.isLetterOrDigit() || it in "_.:,-/" }) argument else "'" + argument.replace("'", "'\\''") + "'"

    /** The build as the comparison sees it. */
    class Tree(
        val rootDir: File,
        /** The directories sources are compiled from, beside `src/<set>/<language>`, relative to [rootDir]. */
        val sourceRoots: Collection<String>,
        /** The directories whose untracked files are no change. */
        val buildOutput: Collection<String>,
        /** Where the task's own test classes are compiled to. */
        val testClasses: () -> Set<File>,
    )

    /** What the run says of its tests: the ids of those that ran, and those its report lists as [skipped]; null without a report. */
    class Here(val ran: Set<String>, val skipped: Set<JUnitXmlFailures.Test>?)

    /** Null when there is none, or it cannot be told, within [limitNanos] of asking git. */
    fun find(mapDir: File, tree: Tree, here: Here, limitNanos: Long = LIMIT_NANOS): Found? {
        val from = System.nanoTime()
        val late = { System.nanoTime() - from > limitNanos }
        val changed = changedClasses(mapDir, tree, late)?.takeIf { it.isNotEmpty() } ?: return null
        val rows = Rows.read(File(mapDir, AgentContract.COVERAGE_FILE), changed, late) ?: return null
        val seen = here.ran.mapNotNullTo(HashSet(), Key::of)
        val still = StillThere(changed, tree.testClasses())
        // Classes of which a test may have been skipped here and not be known by its method.
        val unsure = HashSet<String>()
        if (here.skipped == null) seen.mapTo(unsure) { it.type }
        for (test in here.skipped.orEmpty()) {
            val key = Key(test.type, Key.bare(test.name), method = true)
            if (still.has(key.type, key.name)) seen += key else unsure += key.type
        }
        val left = LinkedHashSet<Key>()
        for (row in rows.reached().sortedWith(CLOSEST)) {
            if (late()) return null
            Key.of(row.id)?.takeIf { it !in seen && it !in left && it.type !in unsure && still.holds(it) }?.let(left::add)
        }
        if (left.isEmpty()) return null
        return Found(
            left.size,
            left.map { it.type.substringBefore('$') }.filter(LastRun.CLASS_NAME::matches).distinct().map { it.substringAfterLast('.') },
        )
    }

    /**
     * The changed classes, from the paths alone: a source that differs from the commit the map was recorded
     * at, unless it already did when the map was recorded, and one that differed then and moved since. A
     * file whose state at the recording is not known is left out. Null when the map or git cannot say.
     *
     * Fewer names than the selector takes: a nested type gives it a name another class may have, which
     * only runs more there, and here would count tests that ran nothing changed.
     */
    internal fun changedClasses(mapDir: File, tree: Tree, late: () -> Boolean = { false }): Set<String>? {
        if (!SettingsTable.currentSchema(mapDir) || droppedInclude(mapDir) != null) return null
        val stamp = readCaptureStamp(mapDir) ?: return null
        val snapshot = File(mapDir, WorkingTree.SNAPSHOT_FILE).takeIf(File::isFile)?.let { WorkingTree.parse(it.readText()) } ?: return null
        // Both at once: each is a process of its own, and somebody waits for the build.
        val git = ChangeDetection.directRunner(tree.rootDir)
        val untracked = CompletableFuture.supplyAsync { ChangeDetection.untrackedPaths(git, tree.buildOutput) }
        val tracked = ChangeDetection.trackedPaths(git, tree.rootDir, stamp)
        val paths = (tracked ?: return null) + (untracked.join() ?: return null)
        val then = snapshot.entries.filterKeys { ChangeDetection.pathName(it, tree.sourceRoots) != null }
        val known = then.filterValues { it is WorkingTree.Present || it === WorkingTree.Absent }
        val moved = WorkingTree.moved(tree.rootDir, WorkingTree.Snapshot(snapshot.takenMillis, known), emptyList())
        return (paths.filter { it !in then } + moved).flatMapTo(HashSet()) { path ->
            if (late()) return null
            val own = ChangeDetection.pathName(path, tree.sourceRoots) ?: return@flatMapTo emptyList()
            val change = ChangeDetection.split(listOf(path), tree.rootDir, tree.sourceRoots)
            val declared = change.classPrefixes + change.codeLess.values.flatten() - own
            if (declared.isEmpty()) listOf(own) else {
                val text = runCatching { File(tree.rootDir, path).readText() }.getOrDefault("")
                declared.filter { atTopLevel(it.substringAfterLast('.'), text) } + own
            }
        }
    }

    /** Whether [text] declares [type] on a line that is not indented, as a nested one is. */
    private fun atTopLevel(type: String, text: String) =
        Regex("""(?m)^[^\s*/].*?\b(?:class|interface|object|record|enum|trait)\s+${Regex.escape(type)}\b|^(?:class|interface|object|record|enum|trait)\s+${Regex.escape(type)}\b""")
            .containsMatchIn(text)

    /**
     * A test as its class declares it: whichever suite or engine runs it, and once for all invocations and
     * overloads of a method, since their numbers and parameters may differ now.
     */
    internal data class Key(
        /** The binary name of its class. */
        val type: String,
        val name: String,
        /** Whether [name] is a method's, which the compiled class tells of. */
        val method: Boolean,
    ) {
        companion object {
            private val CLASSES = setOf("class", "class-template")
            private val NESTED = setOf("nested-class", "nested-class-template")
            private val METHODS = setOf("method", "test-template", "test-factory")

            /** Null for an id that names no class, such as Cucumber's: whether that test is still there cannot be told. */
            fun of(id: String): Key? {
                val segments = FilterRule.segments(id)
                val runner = segments.lastOrNull { it[0] == "runner" }
                if (runner != null) {
                    // JUnit 4 describes a test as `name(class)`, or `name[row](class)`.
                    val test = segments.last().takeIf { it[0] == "test" && it[1].endsWith(")") }?.get(1) ?: return null
                    return Key(test.substringAfterLast('(').removeSuffix(")"), bare(test.substringBeforeLast('(')), method = true)
                }
                val at = segments.indexOfLast { it[0] in CLASSES || it[0] == "spec" }
                if (at < 0) return null
                val beneath = segments.drop(at + 1).filterNot { it[0] == "class-template-invocation" }
                val nested = beneath.takeWhile { it[0] in NESTED }
                val type = (listOf(segments[at]) + nested).joinToString("$") { it[1] }
                val test = beneath.drop(nested.size).ifEmpty { return null }
                return if (test[0][0] in METHODS) Key(type, bare(test[0][1]), method = true)
                else Key(type, FilterRule.segments(LastRun.templateAbove(id) ?: id).drop(at + 1).joinToString("/") { it[1] }, method = false)
            }

            /** A method's name without its parameters or the row of its data. */
            fun bare(method: String) = method.substringBefore('(').substringBefore('[')
        }
    }

    /**
     * Whether a recorded test is still there to run: its class is compiled, and where that or one it inherits
     * from changed, still has its method and has not switched it off. What cannot be told is not there, so "at
     * least" stays true.
     */
    private class StillThere(private val changed: Set<String>, private val roots: Set<File>) {
        private class Compiled(val parents: List<String>, val off: Boolean, val methods: Set<String>)

        private val compiled = HashMap<String, Compiled?>()

        fun holds(key: Key): Boolean {
            val own = of(key.type) ?: return false
            val line = lineOf(key.type)
            // A parent of another module among them, whose methods cannot be read here.
            if ((line.keys + line.values.flatMap { it.parents }).none { it.substringBefore('$') in changed }) return true
            return key.method && !own.off && line.values.any { key.name in it.methods }
        }

        /** Whether [type] has a method [name], as far as the task's own test classes tell. */
        fun has(type: String, name: String): Boolean = lineOf(type).values.any { name in it.methods }

        /** [type] and all it inherits from, as far as the task's own test classes hold them. */
        private fun lineOf(type: String): Map<String, Compiled> {
            val line = LinkedHashMap<String, Compiled>()
            val pending = ArrayDeque(listOf(type))
            while (pending.isNotEmpty()) {
                val name = pending.removeFirst()
                if (name in line) continue
                val read = of(name) ?: continue
                line[name] = read
                pending += read.parents
            }
            return line
        }

        // Not `getOrPut`, which asks again for a class that is not there, as most parents are.
        private fun of(type: String): Compiled? = if (type in compiled) compiled[type] else
            roots.firstNotNullOfOrNull { root -> File(root, type.replace('.', '/') + ".class").takeIf(File::isFile) }?.let(::read)
                .also { compiled[type] = it }

        private fun read(file: File): Compiled {
            var off = false
            val methods = HashSet<String>()
            val reader = ClassReader(file.readBytes())
            reader.accept(object : ClassVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                    if (descriptor in SWITCHES_OFF) off = true
                    return null
                }

                override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?): MethodVisitor {
                    methods += name
                    return object : MethodVisitor(Opcodes.ASM9) {
                        override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                            if (descriptor in SWITCHES_OFF) methods -= name
                            return null
                        }
                    }
                }
            }, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
            return Compiled((listOfNotNull(reader.superName) + reader.interfaces).map { it.replace('/', '.') }, off, methods)
        }

        private companion object {
            val SWITCHES_OFF = setOf("Lorg/junit/jupiter/api/Disabled;", "Lorg/junit/Ignore;")
        }
    }

    private class Row(val id: String, val passed: Boolean, val classes: Int, val nanos: Long, val hit: Boolean)

    /** As the lookup orders them: one that did not pass may have stopped early, and one that touched little is about what it touched. */
    private val CLOSEST = compareBy<Row> { !it.passed }.thenBy { it.classes }.thenBy { it.nanos }.thenBy { it.id }

    /** The records of a map's coverage, read as bytes: it can be tens of megabytes, of which few names matter. */
    private class Rows(changed: Set<String>) {
        /** The names a class of a changed source has, up to its first `$`. */
        private val names = changed.flatMapTo(HashSet()) { listOf(it, it + "Kt") }
        private val maybe = BooleanArray(1 shl 16).also { flags -> names.forEach { flags[slot(it.toByteArray().fold(0, ::hash))] = true } }
        private val rows = ArrayList<Row>()
        private val setUps = HashSet<String>()

        /** The tests that ran one of the names, or whose class ran one in its set-up. */
        fun reached(): List<Row> = rows.filter { it.hit || setUps.isNotEmpty() && beneathASetUp(it.id) }

        private fun beneathASetUp(id: String): Boolean {
            var slash = id.lastIndexOf("/[")
            while (slash > 0) {
                if (id.substring(0, slash) in setUps) return true
                slash = id.lastIndexOf("/[", slash - 1)
            }
            return false
        }

        /** Reads the lines that start from [from] on and before [until]; false as [Companion.read] answers null. */
        private fun part(file: File, from: Long, until: Long, late: () -> Boolean): Boolean = RandomAccessFile(file, "r").use { input ->
            // One byte before, so that a line that starts at [from] is told by the line's end there.
            input.seek(maxOf(0, from - 1))
            var skipping = from > 0
            // Where in the file the buffer starts.
            var at = maxOf(0, from - 1)
            var buffer = ByteArray(1 shl 20)
            var filled = 0
            while (true) {
                val read = input.read(buffer, filled, buffer.size - filled)
                if (read < 0) break
                if (late()) return false
                var start = 0
                for (end in filled until filled + read) {
                    if (buffer[end] != LINE) continue
                    if (!skipping) {
                        if (at + start >= until) return true
                        if (!row(buffer, start, end)) return false
                    }
                    skipping = false
                    start = end + 1
                }
                filled += read - start
                at += start
                buffer.copyInto(buffer, 0, start, start + filled)
                if (filled == buffer.size) buffer = buffer.copyOf(2 * filled)
            }
            skipping || at >= until || row(buffer, 0, filled)
        }

        /** Takes the line from [start] to [end]; false when it is none a map holds. */
        private fun row(line: ByteArray, start: Int, end: Int): Boolean {
            if (start == end) return true
            val outcomeEnd = tab(line, start, end)
            val nanosEnd = tab(line, outcomeEnd + 1, end)
            var at = nanosEnd + 1
            var classes = 0
            var hit = false
            while (at < end && line[at] != TAB) {
                val name = at
                var hash = 0
                while (at < end && line[at] != TAB && line[at] != COMMA && line[at] != DOLLAR) hash = hash(hash, line[at++])
                classes++
                if (!hit && maybe[slot(hash)] && String(line, name, at - name, Charsets.UTF_8) in names) hit = true
                while (at < end && line[at] != TAB && line[at] != COMMA) at++
                if (at < end && line[at] == COMMA) at++
            }
            if (at >= end) return false
            val id = Tsv.split(String(line, at + 1, end - at - 1, Charsets.UTF_8)).singleOrNull() ?: return false
            val outcome = String(line, start, outcomeEnd - start, Charsets.UTF_8)
            when {
                id == AgentContract.UNATTRIBUTED_RECORD_ID -> {}
                // One between two classes does not say whose set-up it was.
                id.startsWith(AgentContract.CLASS_SCOPED_RECORD_PREFIX) ->
                    if (hit && '|' !in id) setUps += id.removePrefix(AgentContract.CLASS_SCOPED_RECORD_PREFIX)
                outcome == AgentContract.OUTCOME_NOT_A_TEST || outcome == AgentContract.OUTCOME_SKIPPED -> {}
                else -> {
                    val nanos = String(line, outcomeEnd + 1, nanosEnd - outcomeEnd - 1, Charsets.UTF_8).toLongOrNull() ?: return false
                    rows += Row(id, outcome == AgentContract.OUTCOME_SUCCESSFUL, classes, nanos, hit)
                }
            }
            return true
        }

        private fun tab(line: ByteArray, from: Int, end: Int): Int {
            var at = from
            while (at < end && line[at] != TAB) at++
            return at
        }

        private fun hash(so: Int, byte: Byte) = 31 * so + byte

        private fun slot(hash: Int) = (hash xor (hash ushr 16)) and 0xFFFF

        companion object {
            /** Null when [file] is not there, cannot be read whole before it is [late], or holds a line that is no record. */
            fun read(file: File, changed: Set<String>, late: () -> Boolean): Rows? {
                if (!file.isFile) return null
                // Several at once: a build tool's first build has not compiled this loop yet.
                val size = file.length()
                val count = (size / PART).toInt().coerceIn(1, minOf(MOST_PARTS, Runtime.getRuntime().availableProcessors()))
                val parts = (0 until count).map { Rows(changed) }
                val whole = IntStream.range(0, count).parallel()
                    .allMatch { parts[it].part(file, size * it / count, if (it == count - 1) Long.MAX_VALUE else size * (it + 1) / count, late) }
                if (!whole) return null
                return parts.first().also { all -> parts.drop(1).forEach { all.rows += it.rows; all.setUps += it.setUps } }
            }

            /** What is worth a thread, and how many are. */
            private const val PART = 1L shl 19
            private const val MOST_PARTS = 8
        }
    }

    private const val LISTED = 3
    /** Ten times what a large map takes, for a slow machine. */
    private val LIMIT_NANOS = TimeUnit.SECONDS.toNanos(3)
    private const val LINE = '\n'.code.toByte()
    private const val TAB = '\t'.code.toByte()
    private const val COMMA = ','.code.toByte()
    private const val DOLLAR = '$'.code.toByte()
}
