package io.github.zeuspizza.yoriwake.gradle.report

import java.math.BigDecimal
import java.math.MathContext

/** What the map's reports are written with. A test's name is the build's own text, and may hold anything. */
internal object Markdown {
    private const val LONGEST = 200
    private val THOUSAND = BigDecimal(1000)

    /** [text] as code within a table's cell. */
    fun code(text: String): String {
        val line = text.map { if (it.isISOControl() || it == '\u2028' || it == '\u2029') ' ' else it }.joinToString("").trim()
        val short = (if (line.length <= LONGEST) line else line.take(LONGEST) + "…").replace("|", "\\|")
        if (short.isEmpty()) return "(no name)"
        val fence = "`".repeat((Regex("`+").findAll(short).maxOfOrNull { it.value.length } ?: 0) + 1)
        return if (fence.length == 1) "$fence$short$fence" else "$fence $short $fence"
    }

    /** The first [top] of [rows], and how many more the JSON holds. */
    fun <T> table(heads: List<String>, rows: List<T>, top: Int, cells: (T) -> List<String>): String = buildString {
        append(heads.joinToString(" | ", "| ", " |\n")).append("|---".repeat(heads.size)).append("|\n")
        rows.take(top).forEach { append(cells(it).joinToString(" | ", "| ", " |\n")) }
        if (rows.size > top) append("\n${rows.size - top} more are in the JSON file.\n")
    }

    /** A duration to two significant figures, which is more than two runs of one test agree on. */
    fun seconds(nanos: Long?): String {
        if (nanos == null) return "no duration"
        val milliseconds = BigDecimal(nanos).movePointLeft(6).round(MathContext(2))
        return when {
            nanos < 1_000_000 -> "under 1 ms"
            milliseconds < THOUSAND -> "${milliseconds.stripTrailingZeros().toPlainString()} ms"
            else -> "${milliseconds.movePointLeft(3).stripTrailingZeros().toPlainString()} s"
        }
    }
}
