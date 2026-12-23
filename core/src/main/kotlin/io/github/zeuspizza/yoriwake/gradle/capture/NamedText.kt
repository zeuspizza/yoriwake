package io.github.zeuspizza.yoriwake.gradle.capture

import java.io.Serializable

/**
 * A text made of several values, such as a task's system properties or a plugin's configuration, and
 * the names some of its parts have: a digest of the whole would hide that a secret is in it.
 */
internal class NamedText(val text: String, val spans: List<Span> = emptyList()) {

    /**
     * The part of a text from [start] to [end], and every name it goes by: a path when it is a
     * [file]'s content. [openEnded] when nothing in the text says where it ends.
     */
    data class Span(
        val start: Int, val end: Int, val names: List<String>, val file: Boolean = false, val openEnded: Boolean = false,
    ) : Serializable {
        private companion object {
            private const val serialVersionUID = 1L
        }
    }

    /** Writes a text, noting the names of the parts it is given with one. */
    class Builder {
        private val text = StringBuilder()
        private val spans = mutableListOf<Span>()

        fun append(plain: String) = apply { text.append(plain) }

        fun append(part: NamedText) = apply {
            part.spans.forEach { spans += it.copy(start = it.start + text.length, end = it.end + text.length) }
            text.append(part.text)
        }

        /** What [write] appends, named [names]. */
        fun named(names: List<String>, file: Boolean = false, write: Builder.() -> Unit) = apply {
            val start = text.length
            write()
            spans += Span(start, text.length, names, file)
        }

        fun build() = NamedText(text.toString(), spans.toList())
    }

    /** As `trim()` and one space for each run of whitespace leave the text. */
    fun collapsed(): NamedText {
        val from = text.indexOfFirst { !it.isWhitespace() }
        if (from < 0) return NamedText("", spans.map { it.copy(start = 0, end = 0) })
        val to = text.indexOfLast { !it.isWhitespace() } + 1
        val out = StringBuilder()
        val at = IntArray(text.length + 1)
        var i = 0
        while (i < text.length) {
            at[i] = out.length
            if (i in from until to) {
                if (text[i] !in COLLAPSED) out.append(text[i])
                else if (text[i - 1] !in COLLAPSED) out.append(' ')
            }
            i++
        }
        at[text.length] = out.length
        return NamedText(out.toString(), spans.map { it.copy(start = at[it.start], end = at[it.end]) })
    }

    companion object {
        /** The place of an argument that is no system property. */
        const val ARG_LINE = "argLine"

        /** What `\s` matches. */
        private const val COLLAPSED = " \t\n\u000B\u000C\r"

        /**
         * The text with the parts [secret] names replaced by what [take] gives for each, with its name.
         * A part inside a replaced one goes with it; of two over the same text the later one written,
         * which holds the other, is asked first. [left] gets every part that stays in the text, but none
         * inside one it answered true for: a name found there may be a piece of that part's value.
         */
        fun mask(
            text: String,
            spans: List<Span>,
            secret: (Span) -> String?,
            left: (Span) -> Boolean = { false },
            take: (Span, String, String) -> String,
        ): String {
            val out = StringBuilder()
            var at = 0
            val kept = mutableListOf<Span>()
            val taken = mutableListOf<IntRange>()
            val order = compareBy<IndexedValue<Span>> { it.value.start }.thenByDescending { it.value.end }.thenByDescending { it.index }
            spans.withIndex().filter { it.value.end > it.value.start }.sortedWith(order).forEach { (_, span) ->
                if (span.end <= at) return@forEach
                val name = secret(span)
                if (name == null) {
                    kept += span
                    return@forEach
                }
                val start = maxOf(span.start, at)
                out.append(text, at, start).append(take(span, name, text.substring(start, span.end)))
                at = span.end
                taken += start until span.end
            }
            kept.forEach { span ->
                if (taken.none { span.start in it && span.end - 1 in it } && left(span)) taken += span.start until span.end
            }
            return out.append(text, at, text.length).toString()
        }

        // `password=x` in an agent's options, `-Dpassword=x` or `--password=x` in a command.
        private val ASSIGNMENT = Regex("""(?<![\p{L}\p{N}_.-])(-[DP]|--?)?([\p{L}\p{N}_][\p{L}\p{N}_.-]*)=""")

        /** Where a value ends: before the next assignment or option, so one that holds a comma or a space is whole. */
        private val NEXT = Regex("""[\s,;:&|]+(?=-{0,2}[\p{L}\p{N}_][\p{L}\p{N}_.-]*=)|\s+(?=-)""")

        private val SEPARATOR = Regex("""[\s,;:&|]""")

        /**
         * A value nothing in it can end: any other may run into text that is not its own, as the host
         * does in `token=x@host/path`. An `=` only pads its end, as Base64's does.
         */
        private val WHOLE = Regex("""[\p{L}\p{N}_.-]*={0,2}""")

        /** Where the quoted run that starts at [start] of [text] ends, its closing quote included; null when nothing closes it. */
        private fun endOfQuoted(text: String, start: Int): Int? {
            val quote = text.getOrNull(start)?.takeIf { it == '"' || it == '\'' } ?: return null
            var at = start + 1
            while (at < text.length) {
                if (text[at] == quote) return at + 1
                at += if (text[at] == '\\') 2 else 1
            }
            return null
        }

        /** [text] with each `name=value` in it named. */
        fun scanned(text: String): NamedText {
            if ('=' !in text) return NamedText(text)
            return NamedText(text, ASSIGNMENT.findAll(text).map { found ->
                val start = found.range.last + 1
                // A quoted value ends at its quote, unless something is written right after it.
                val quoted = endOfQuoted(text, start)?.takeIf { it == text.length || SEPARATOR.matches(text[it].toString()) }
                // Separators that end the text are not part of the value: nothing follows them.
                val end = quoted ?: NEXT.find(text, start)?.range?.first
                    ?: maxOf(start, text.indexOfLast { !SEPARATOR.matches(it.toString()) } + 1)
                val name = found.groupValues[2]
                // `-Password=x` is not the property `assword`.
                val names = listOf(name, found.groupValues[1].removePrefix("-").removePrefix("-") + name).distinct()
                Span(start, end, names, openEnded = quoted == null && !WHOLE.matches(text.substring(start, end)))
            }.toList())
        }

        /** [text], the value of [place], with each `name=value` in it named, and what [origins] says it was made from. */
        fun read(text: String, origins: Origins = Origins.None, place: String? = null): NamedText =
            NamedText(text, (place?.let { origins.of(it, text) }.orEmpty()) + scanned(text).spans)

        /** As [read] for the value of the system property [name], which the whole `-D` argument may have been made with. */
        fun ofProperty(name: String, value: String, origins: Origins = Origins.None): NamedText {
            val before = "-D$name="
            val whole = origins.of(ARG_LINE, before + value).filter { it.end > before.length }
                .map { it.copy(start = maxOf(it.start - before.length, 0), end = it.end - before.length) }
            return read(value, origins, name).let { NamedText(it.text, whole + it.spans) }
        }

        /** A test JVM's [arguments], joined: a system property's value by its name, and what [read] finds in each. */
        fun ofArguments(arguments: List<String>, origins: Origins = Origins.None): NamedText = Builder().apply {
            arguments.forEachIndexed { i, argument ->
                if (i > 0) append("\u0000")
                if (argument.startsWith("-D") && '=' in argument) {
                    val name = argument.substring(2).substringBefore('=')
                    append("-D$name=").named(listOf(name)) { append(ofProperty(name, argument.substringAfter('='), origins)) }
                } else {
                    append(read(argument, origins, ARG_LINE))
                }
            }
        }.build()
    }

    /**
     * What a value was made from, where the host can tell: the parts of the text at a place, which is
     * the name of a property, or of an element or attribute of a configuration, that were put there
     * from another property or a variable, by its names.
     */
    interface Origins : Serializable {
        fun of(place: String, value: String): List<Span>

        object None : Origins {
            private const val serialVersionUID = 1L
            override fun of(place: String, value: String): List<Span> = emptyList()
            private fun readResolve(): Any = None
        }
    }
}
