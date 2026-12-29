package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope
import io.github.zeuspizza.yoriwake.gradle.bytecode.LeftByException
import java.io.File
import org.jacoco.core.analysis.Analyzer
import org.jacoco.core.analysis.IClassCoverage
import org.jacoco.core.data.ExecutionData
import org.jacoco.core.data.ExecutionDataStore
import org.jacoco.core.internal.data.CRC64
import org.jacoco.core.runtime.WildcardMatcher

/**
 * What the tests of one capture ran of each class of the build, as lines and methods: the union over
 * every test, since the map holds only class names per test and the records with more are cleared by
 * the next run. Read by the changed-coverage report alone. No run selects by it, but a build may fail
 * by the report: the map's digest covers it where a map has one.
 */
internal object LineTable {

    const val TABLE_FILE = "line-coverage.tsv"

    private const val FORMAT = "yoriwake-line-coverage 1"
    private const val WITHOUT_COVERAGE = "#!records-without-coverage"
    private const val UNOBSERVED_JVM = "#!unobserved-jvm"
    private const val PARTIAL = "#!partial"
    private const val END = "#end"

    private const val EXECUTED = "executed"
    private const val UNEXECUTED = "unexecuted"
    private const val LOADED = "loaded"
    private const val OUTSIDE = "outside"
    private const val UNREAD = "unread"

    /** [MAYBE]: nothing of the method was seen to run, and an exception from its first lines would leave it so. */
    enum class Entered(val mark: Char) { YES('+'), NO('-'), MAYBE('?') }

    /** What the capture knows of one class. A name has more than one where the classpath holds several builds of it. */
    sealed interface Row

    /** Tests ran it: [id] is JaCoCo's id of the bytes, [lines] those that ran, [methods] each `name(descriptor)` and whether a test entered it. */
    data class Executed(val id: Long, val lines: Set<Int>, val methods: Map<String, Entered>) : Row

    /** It was there, instrumented, and no test JVM loaded or read it. */
    data class Unexecuted(val id: Long) : Row

    /** As [Unexecuted], but a test JVM loaded or read it, so code of it may have run and left no mark. */
    object Loaded : Row

    /** The recording did not instrument it, so nothing tells whether a test ran it. */
    object Outside : Row

    /** Tests ran it as bytes no class file on the classpath has; some of them beside bytes one has, where there is a row for those. */
    object Unread : Row

    /**
     * [withoutCoverage] counts the records that ran code the map cannot name, [unobservedJvm] says what ran
     * the project's code in a process nobody records, and [partial] why the recording may not hold every
     * test of its task: [FILTERED] or [INTEGRATION].
     */
    class Table(val rows: Map<String, List<Row>>, val withoutCoverage: Int, val unobservedJvm: String?, val partial: String? = null)

    /** The build left some tests out by a filter of its own, whose tests may run elsewhere. */
    const val FILTERED = "filtered"

    /** Integration tests, which commonly drive an application in another process. */
    const val INTEGRATION = "integration"

    /** JaCoCo's id of a class: what the agent names the bytes it instrumented by. */
    fun idOf(bytes: ByteArray): Long = CRC64.classId(bytes)

    /** JaCoCo's analysis of [bytes] against what [store] holds of it; null for a class with no code of its own. */
    fun analyze(bytes: ByteArray, name: String, store: ExecutionDataStore = ExecutionDataStore()): IClassCoverage? {
        var found: IClassCoverage? = null
        Analyzer(store) { found = it }.analyzeClass(bytes, name)
        return found
    }

    /** The classes of the build a capture ran on, and what about the run hides some of them. */
    class MainClasses(
        /** A library on the test classpath that runs project code in a JVM nobody records, or null. */
        val unobservedJvm: String?,
        /** Hands over every class but the task's test output; false when it could not finish. */
        val visit: ((String, ByteArray) -> Unit) -> Boolean,
    )

    /** What every record of one capture ran, together. */
    class Capture(private val classes: MainClasses) {
        private val store = ExecutionDataStore()
        private var consistent = true

        /** How many records ran code the map cannot name. */
        var withoutCoverage = 0

        /** Whether a test started a process, whose code no record holds. */
        var childProcess = false

        fun add(data: ExecutionData) {
            // Two JVMs ran different probes of the same bytes: none of them can be told apart.
            runCatching { store.put(data) }.onFailure { consistent = false }
        }

        /**
         * The table: [named] holds every class the map's records name, and [touched] tells those a test JVM
         * loaded or read. Null when the scope is unknown or a class could not be read, which is no table.
         */
        fun table(named: Set<String>, touched: (String) -> Boolean, scope: EffectiveScope?, partial: String?): Table? = runCatching {
            if (!consistent || scope == null) return null
            val instrumented = instrumentedIn(scope)
            val ran = store.contents.filter { it.hasHits() }
            val names = named + ran.map { it.name.replace('/', '.') }
            val rows = sortedMapOf<String, MutableList<Row>>()
            val seen = HashSet<Long>()
            val finished = classes.visit { name, bytes ->
                val id = idOf(bytes)
                seen += id
                val row = when {
                    !instrumented(name) -> Outside
                    store.get(id)?.hasHits() == true -> runCatching { executed(id, bytes, analyze(bytes, name, store)) }.getOrDefault(Unread)
                    name in names -> Unread
                    touched(name) -> Loaded
                    else -> Unexecuted(id)
                }
                rows.getOrPut(name) { mutableListOf() }.let { if (row !in it) it += row }
            }
            // The same class as other bytes: what ran of those is known of no class file.
            ran.filter { it.id !in seen }.forEach { other ->
                rows[other.name.replace('/', '.')]?.let { if (Unread !in it && Outside !in it) it += Unread }
            }
            if (!finished) return null
            Table(rows, withoutCoverage, classes.unobservedJvm ?: AgentContract.CHILD_PROCESS_STARTED.takeIf { childProcess }, partial)
        }.getOrNull()
    }

    private fun executed(id: Long, bytes: ByteArray, found: IClassCoverage?): Row {
        found ?: return Executed(id, emptySet(), emptyMap())
        val lines = (found.firstLine..found.lastLine).filterTo(sortedSetOf()) { found.getLine(it).instructionCounter.coveredCount > 0 }
        val left = LeftByException.lines(bytes, lines)
        return Executed(id, lines, found.methods.associate { method ->
            val key = method.name + method.desc
            key to when {
                method.instructionCounter.coveredCount > 0 -> Entered.YES
                left[key].isNullOrEmpty() -> Entered.NO
                else -> Entered.MAYBE
            }
        })
    }

    /** Whether JaCoCo's agent instruments a class of the build, by its binary name, under [scope]. */
    fun instrumentedIn(scope: EffectiveScope): (String) -> Boolean {
        val includes = matcher(scope.includes) ?: WildcardMatcher("*")
        val excludes = matcher(scope.excludes)
        return { name -> includes.matches(name) && excludes?.matches(name) != true }
    }

    /** As `AbsenceEvidence` matches: JaCoCo's agent reads dots and slashes as the same text. */
    private fun matcher(patterns: List<String>): WildcardMatcher? =
        if (patterns.isEmpty()) null else WildcardMatcher(patterns.joinToString(":", transform = EffectiveScope::dotted))

    fun write(mapDir: File, table: Table, stamp: String) {
        writeAtomically(
            File(mapDir, TABLE_FILE),
            buildString {
                append("${firstLine(stamp)}\n$WITHOUT_COVERAGE\t${table.withoutCoverage}\n")
                table.unobservedJvm?.let { append("$UNOBSERVED_JVM\t${Tsv.escape(it)}\n") }
                table.partial?.let { append("$PARTIAL\t$it\n") }
                for ((name, rows) in table.rows) for (row in rows) {
                    append(
                        when (row) {
                            is Executed -> Tsv.join(EXECUTED, name, row.id.toString(16), ranges(row.lines).ifEmpty { "-" }) +
                                row.methods.entries.joinToString("") { (method, entered) -> "\t${entered.mark}${Tsv.escape(method)}" }
                            is Unexecuted -> Tsv.join(UNEXECUTED, name, row.id.toString(16))
                            Loaded -> Tsv.join(LOADED, name)
                            Outside -> Tsv.join(OUTSIDE, name)
                            Unread -> Tsv.join(UNREAD, name)
                        },
                    ).append('\n')
                }
                append(END).append('\n')
            },
        )
    }

    /** Whether [mapDir] holds a table written with [stamp], by its first line alone. */
    fun isCurrent(mapDir: File, stamp: String?): Boolean =
        stamp != null && runCatching { File(mapDir, TABLE_FILE).useLines { it.firstOrNull() } == firstLine(stamp) }.getOrDefault(false)

    private fun firstLine(stamp: String) = "#!$FORMAT\t$stamp"

    /** The table in [mapDir], or null when there is none, it is torn, or [stamp] is not the one it was written with. */
    fun read(mapDir: File, stamp: String?): Table? = runCatching {
        val file = File(mapDir, TABLE_FILE)
        if (stamp == null || !file.isFile) return null
        val text = file.readText()
        if (!text.endsWith("\n$END\n")) return null
        val lines = text.removeSuffix("\n$END\n").split('\n')
        if (lines.first() != firstLine(stamp)) return null
        val without = lines[1].removePrefix("$WITHOUT_COVERAGE\t").toInt()
        fun header(name: String) = lines.take(4).firstOrNull { it.startsWith("$name\t") }?.substringAfter('\t')?.let(Tsv::unescape)
        val rows = HashMap<String, MutableList<Row>>()
        for (line in lines.dropWhile { it.startsWith("#!") }) {
            val parts = line.split('\t')
            rows.getOrPut(Tsv.unescape(parts[1])) { mutableListOf() } += when (parts[0]) {
                EXECUTED -> Executed(
                    parts[2].toLong(16), if (parts[3] == "-") emptySet() else linesOf(parts[3]),
                    parts.drop(4).associate { Tsv.unescape(it.substring(1)) to Entered.values().first { of -> of.mark == it[0] } },
                )
                UNEXECUTED -> Unexecuted(parts[2].toLong(16))
                LOADED -> Loaded
                OUTSIDE -> Outside
                UNREAD -> Unread
                else -> return null
            }
        }
        Table(rows, without, header(UNOBSERVED_JVM), header(PARTIAL))
    }.getOrNull()

    /** [lines] as `3-5,9`. */
    fun ranges(lines: Collection<Int>): String = spans(lines).joinToString(",") { if (it.first == it.last) "${it.first}" else "${it.first}-${it.last}" }

    fun spans(lines: Collection<Int>): List<IntRange> {
        val spans = mutableListOf<IntRange>()
        for (line in lines.toSortedSet()) {
            val last = spans.lastOrNull()
            if (last != null && line == last.last + 1) spans[spans.size - 1] = last.first..line else spans += line..line
        }
        return spans
    }

    private fun linesOf(ranges: String): Set<Int> = ranges.split(',').flatMapTo(HashSet()) { range ->
        val (first, last) = range.split('-').let { it.first().toInt() to it.last().toInt() }
        first..last
    }
}
