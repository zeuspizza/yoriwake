package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope
import java.io.File
import org.jacoco.core.analysis.Analyzer
import org.jacoco.core.analysis.IClassCoverage
import org.jacoco.core.data.ExecutionDataStore
import org.jacoco.core.internal.data.CRC64
import org.jacoco.core.runtime.WildcardMatcher

/**
 * What the tests of one capture ran of each class of the build, as lines and methods: the union over
 * every test, since the map holds only class names per test and the records with more are cleared by
 * the next run. Read by the changed-coverage report alone. No run selects by it, so it is no part of
 * the map's digest.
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

    /** What the capture knows of one class. A name has more than one where the classpath holds several builds of it. */
    sealed interface Row

    /** Tests ran it: [id] is JaCoCo's id of the bytes, [lines] those that ran, [methods] each `name(descriptor)` and whether a test entered it. */
    data class Executed(val id: Long, val lines: Set<Int>, val methods: Map<String, Boolean>) : Row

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

    /**
     * The table of a capture: [visit] hands over every class of the build, [store] holds what ran,
     * [named] every class the map's records name, and [touched] tells those a test JVM loaded or read. Null when the walk could not finish, which is no table.
     */
    fun of(
        store: ExecutionDataStore,
        named: Set<String>,
        touched: (String) -> Boolean,
        scope: EffectiveScope,
        withoutCoverage: Int,
        unobservedJvm: String?,
        partial: String?,
        visit: ((String, ByteArray) -> Unit) -> Boolean,
    ): Table? {
        val includes = matcher(scope.includes) ?: WildcardMatcher("*")
        val excludes = matcher(scope.excludes)
        val rows = sortedMapOf<String, MutableList<Row>>()
        val seen = HashSet<Long>()
        val finished = visit { name, bytes ->
            val id = idOf(bytes)
            seen += id
            val row = when {
                !includes.matches(name) || excludes?.matches(name) == true -> Outside
                store.get(id)?.hasHits() == true -> runCatching { executed(id, analyze(bytes, name, store)) }.getOrDefault(Unread)
                name in named -> Unread
                touched(name) -> Loaded
                else -> Unexecuted(id)
            }
            rows.getOrPut(name) { mutableListOf() }.let { if (row !in it) it += row }
        }
        // The same class as other bytes: what ran of those is known of no class file.
        store.contents.filter { it.hasHits() && it.id !in seen }.forEach { other ->
            rows[other.name.replace('/', '.')]?.let { if (Unread !in it && Outside !in it) it += Unread }
        }
        return if (finished) Table(rows, withoutCoverage, unobservedJvm, partial) else null
    }

    private fun executed(id: Long, found: IClassCoverage?): Row {
        found ?: return Executed(id, emptySet(), emptyMap())
        val lines = (found.firstLine..found.lastLine).filterTo(sortedSetOf()) { found.getLine(it).instructionCounter.coveredCount > 0 }
        return Executed(id, lines, found.methods.associate { it.name + it.desc to (it.instructionCounter.coveredCount > 0) })
    }

    /** As `AbsenceEvidence` matches: JaCoCo's agent reads dots and slashes as the same text. */
    private fun matcher(patterns: List<String>): WildcardMatcher? =
        if (patterns.isEmpty()) null else WildcardMatcher(patterns.joinToString(":", transform = EffectiveScope::dotted))

    fun write(mapDir: File, table: Table, stamp: String) {
        writeAtomically(
            File(mapDir, TABLE_FILE),
            buildString {
                append("#!$FORMAT\t$stamp\n$WITHOUT_COVERAGE\t${table.withoutCoverage}\n")
                table.unobservedJvm?.let { append("$UNOBSERVED_JVM\t${Tsv.escape(it)}\n") }
                table.partial?.let { append("$PARTIAL\t$it\n") }
                for ((name, rows) in table.rows) for (row in rows) {
                    append(
                        when (row) {
                            is Executed -> Tsv.join(EXECUTED, name, row.id.toString(16), ranges(row.lines).ifEmpty { "-" }) +
                                row.methods.entries.joinToString("") { (method, entered) -> "\t${if (entered) "+" else "-"}${Tsv.escape(method)}" }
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

    /** The table in [mapDir], or null when there is none, it is torn, or [stamp] is not the one it was written with. */
    fun read(mapDir: File, stamp: String?): Table? = runCatching {
        val file = File(mapDir, TABLE_FILE)
        if (stamp == null || !file.isFile) return null
        val text = file.readText()
        if (!text.endsWith("\n$END\n")) return null
        val lines = text.removeSuffix("\n$END\n").split('\n')
        if (lines.first() != "#!$FORMAT\t$stamp") return null
        val without = lines[1].removePrefix("$WITHOUT_COVERAGE\t").toInt()
        fun header(name: String) = lines.take(4).firstOrNull { it.startsWith("$name\t") }?.substringAfter('\t')?.let(Tsv::unescape)
        val rows = HashMap<String, MutableList<Row>>()
        for (line in lines.dropWhile { it.startsWith("#!") }) {
            val parts = line.split('\t')
            rows.getOrPut(Tsv.unescape(parts[1])) { mutableListOf() } += when (parts[0]) {
                EXECUTED -> Executed(
                    parts[2].toLong(16), if (parts[3] == "-") emptySet() else linesOf(parts[3]),
                    parts.drop(4).associate { Tsv.unescape(it.substring(1)) to (it[0] == '+') },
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
