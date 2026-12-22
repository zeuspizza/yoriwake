package io.github.zeuspizza.yoriwake.gradle.change

/**
 * The packages a Scala source declares classes in. Unlike a Java file's, they can be several and
 * nested: `package a` then `package b` is `a.b`, `package a { package b { } }` nests, and
 * `package object b` compiles to `a/b/package.class`.
 */
internal object ScalaPackages {

    /**
     * Every package [source] declares something in, "" for the default one; empty for a file that
     * declares nothing. Null when a clause cannot be read for certain (a quoted name, a package body
     * by indentation, unbalanced braces, a literal left open): a package left out would leave its
     * classes out.
     */
    fun of(source: String): Set<String>? {
        val text = source.removePrefix("\uFEFF")
        val code = Lexer(text).blanked() ?: return null
        val clauses = mutableSetOf<Int>()
        val found = sortedSetOf<String>()
        // One frame per open brace, the file's own first: its package, or null inside any other body.
        val frames = ArrayDeque<String?>(listOf(""))
        // In a package object's header, whose parents are no declaration of the package around it.
        var header = false
        var index = 0
        while (index < code.length) {
            val scope = frames.last()
            val char = code[index]
            if (char == '{') {
                if (scope != null && !header) found += scope
                header = false
                frames.addLast(null)
                index++
                continue
            }
            if (char == '}') {
                frames.removeLast()
                if (frames.isEmpty()) return null
                header = false
                index++
                continue
            }
            if (scope == null || char.isWhitespace() || char == ';') {
                if (char == ';') header = false
                index++
                continue
            }
            if (!isWordPart(char)) {
                if (!header || char == '@') {
                    header = false
                    found += scope
                }
                index++
                continue
            }
            val end = wordEnd(code, index)
            val word = code.substring(index, end)
            when {
                word == "import" -> {
                    header = false
                    index = importEnd(code, end)
                }
                word == "package" -> {
                    clauses += index
                    val clause = CLAUSE.matchAt(code, index) ?: return null
                    val name = clause.groups["name"]!!.value.filterNot(Char::isWhitespace)
                    val declared = if (scope.isEmpty()) name else "$scope.$name"
                    index = clause.range.last + 1
                    header = clause.groups["object"] != null
                    if (header) {
                        found += declared
                    } else {
                        val next = code.indices.firstOrNull { it >= index && !code[it].isWhitespace() }
                        when (next?.let(code::get)) {
                            // A quoted segment, or a body by indentation.
                            ':', '.', '`' -> return null
                            '{' -> {
                                frames.addLast(declared)
                                index = next + 1
                            }
                            else -> frames[frames.lastIndex] = declared
                        }
                    }
                }
                else -> {
                    if (!header || word in DEFINITIONS) {
                        header = false
                        found += scope
                    }
                    index = end
                }
            }
        }
        if (frames.size != 1) return null
        // What looks like a clause but was read as part of a literal, a comment or a body.
        if (LOOKS_LIKE_CLAUSE.findAll(text).any { it.groups["word"]!!.range.first !in clauses }) return null
        return found
    }

    private fun isWordPart(char: Char) = char.isLetterOrDigit() || char == '_' || char == '$' || char == '`'

    private fun wordEnd(code: String, start: Int): Int {
        var end = start
        while (end < code.length && isWordPart(code[end])) end++
        return end
    }

    /** Past an import, whose selectors may be in braces over several lines. */
    private fun importEnd(code: String, start: Int): Int {
        var depth = 0
        var index = start
        while (index < code.length) {
            when (code[index]) {
                '{' -> depth++
                '}' -> if (depth == 0) return index else depth--
                '\n', ';' -> if (depth == 0) return index
            }
            index++
        }
        return index
    }

    private val CLAUSE = Regex(
        """package\s+(?:(?<object>object)\s+)?(?<name>[\p{L}_$][\p{L}\p{N}_$]*(?:\s*\.\s*[\p{L}_$][\p{L}\p{N}_$]*)*)"""
    )

    private val LOOKS_LIKE_CLAUSE = Regex("""(?m)(?:^|[;{}])[^\S\n]*(?<word>package)\s""")

    /** What starts a declaration, and so ends a package object's header when it has no body. */
    private val DEFINITIONS = setOf(
        "abstract", "case", "class", "def", "enum", "export", "extension", "final", "given", "implicit", "infix",
        "inline", "lazy", "object", "opaque", "open", "override", "private", "protected", "sealed", "trait",
        "transparent", "type", "val", "var",
    )

    /** Blanks a source's comments and literals, keeping every other character at its index. */
    private class Lexer(private val text: String) {
        private val out = StringBuilder(text)

        fun blanked(): String? = if (code(0, nested = false) < 0) null else out.toString()

        private fun blank(from: Int, to: Int) {
            for (index in from until to) if (out[index] != '\n') out[index] = ' '
        }

        /**
         * Reads code from [start] to the end of the text or, when [nested] in an interpolated
         * string, past the brace that closes it; -1 when something in it is left open.
         */
        private fun code(start: Int, nested: Boolean): Int {
            var index = start
            var depth = 0
            while (index < text.length) {
                val char = text[index]
                index = when {
                    text.startsWith("//", index) -> text.indexOf('\n', index).let { if (it < 0) text.length else it }.also { blank(index, it) }
                    text.startsWith("/*", index) -> comment(index)
                    char == '"' -> string(index)
                    char == '\'' -> character(index)
                    char == '`' -> quotedName(index)
                    nested && char == '{' -> { depth++; index + 1 }
                    nested && char == '}' -> if (depth-- == 0) return index + 1 else index + 1
                    else -> index + 1
                }
                if (index < 0) return -1
            }
            return if (nested) -1 else index
        }

        private fun comment(start: Int): Int {
            var depth = 0
            var index = start
            while (index < text.length) {
                when {
                    text.startsWith("/*", index) -> { depth++; index += 2 }
                    text.startsWith("*/", index) -> { depth--; index += 2 }
                    else -> index++
                }
                if (depth == 0) return index.also { blank(start, it) }
            }
            return -1
        }

        /** A string, whose `${ }` holds code when a name, its interpolator, stands before it. */
        private fun string(start: Int): Int {
            val interpolated = start > 0 && isWordPart(text[start - 1])
            val raw = text.startsWith("\"\"\"", start)
            var index = start + if (raw) 3 else 1
            while (index < text.length) {
                val char = text[index]
                index = when {
                    interpolated && text.startsWith("$$", index) -> index + 2
                    interpolated && text.startsWith("\${", index) -> code(index + 2, nested = true).also { if (it < 0) return -1 }
                    raw && text.startsWith("\"\"\"", index) -> {
                        // A raw string may end in quotes: its last three close it.
                        var end = index + 3
                        while (end < text.length && text[end] == '"') end++
                        blank(start, end)
                        return end
                    }
                    raw -> index + 1
                    char == '\\' -> index + 2
                    char == '\n' -> return -1
                    char == '"' -> return (index + 1).also { blank(start, it) }
                    else -> index + 1
                }
            }
            return -1
        }

        /** A character literal; a quote that opens none is a symbol's, or a quoted expression's. */
        private fun character(start: Int): Int {
            val end = when {
                text.startsWith("'\\", start) -> text.indexOf('\'', start + 3)
                text.getOrNull(start + 2) == '\'' -> start + 2
                else -> return start + 1
            }
            if (end < 0) return -1
            blank(start, end + 1)
            return end + 1
        }

        /** A name in backticks, its content made plain so that no brace or keyword is read in it. */
        private fun quotedName(start: Int): Int {
            val end = text.indexOf('`', start + 1)
            if (end < 0 || text.substring(start, end).contains('\n')) return -1
            for (index in start..end) out[index] = '`'
            return end + 1
        }
    }
}
