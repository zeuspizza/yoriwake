package io.github.zeuspizza.yoriwake.maven

/**
 * A text laid against pieces that are each one of a few texts, or any text. A regular expression
 * answers the same, but steps back over every way to share the text out among the pieces: five of any
 * text against a value of a thousand characters took minutes. Here no piece is tried twice at one
 * place, so the work grows with the pieces times the text's length, whatever a POM says.
 */
internal object TextFit {

    /** One of [texts], in that order, any text, the shortest first, when null; [told] when its place is wanted. */
    class Piece(val texts: List<String>?, val told: Boolean)

    /** Where each told piece of [pieces] lies in [value], spaces around the whole left out; null when they do not fit. */
    fun of(pieces: List<Piece>, value: String): List<IntRange>? {
        val blankFrom = value.indexOfLast { !it.isSpace() } + 1
        val firstText = value.indexOfFirst { !it.isSpace() }.let { if (it < 0) value.length else it }
        // Where each piece starts, and after the last one where it ends; how many ends each was tried with.
        val starts = IntArray(pieces.size + 1)
        val tried = IntArray(pieces.size)
        val failed = Array(pieces.size) { java.util.BitSet() }
        // Any text failed from one place on fails from every later one, whose ends it had tried.
        val failedFrom = IntArray(pieces.size) { value.length + 1 }

        /** The next end of piece [at], null when it has none left. */
        fun nextEnd(at: Int): Int? {
            val from = starts[at]
            if (failed[at][from]) return null
            val texts = pieces[at].texts
            if (texts == null) return (from + tried[at]++).takeIf { it < failedFrom[at] }
            while (tried[at] < texts.size) texts[tried[at]++].let { if (value.startsWith(it, from)) return from + it.length }
            return null
        }

        fun fits(start: Int): Boolean {
            var at = 0
            starts[0] = start
            tried[0] = 0
            while (at >= 0) {
                if (at == pieces.size) {
                    if (starts[at] >= blankFrom) return true
                    at--
                    continue
                }
                val end = nextEnd(at)
                if (end == null) {
                    if (pieces[at].texts == null) failedFrom[at] = minOf(failedFrom[at], starts[at])
                    failed[at].set(starts[at])
                    at--
                } else {
                    starts[++at] = end
                    if (at < pieces.size) tried[at] = 0
                }
            }
            return false
        }
        // The spaces before are the pieces' own only when they cannot fit without.
        if ((firstText downTo 0).none(::fits)) return null
        return pieces.indices.filter { pieces[it].told }.map { starts[it] until starts[it + 1] }
    }

    /** What `\s` matches. */
    private fun Char.isSpace() = this in " \t\n\u000B\u000C\r"
}
