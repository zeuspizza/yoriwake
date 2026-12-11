package io.github.zeuspizza.yoriwake.gradle.report

/**
 * JSON string encoding for `explain.json` and `audit.json`, and a reader for the replay's
 * `replay.json`.
 *
 * Hand-rolled so the plugin adds no dependency to the host build.
 */
internal object Json {

    /** [value] as a JSON string literal, or `null` when there is none. */
    fun string(value: String?): String = if (value == null) "null" else "\"${escape(value)}\""

    /** The values as a one-line JSON array, the layout both files already use for a sample. */
    fun strings(values: Iterable<String>): String = values.joinToString(", ", "[", "]") { string(it) }

    /** RFC 8259 section 7: the quote, the backslash, and every control character below U+0020. */
    fun escape(value: String): String = buildString(value.length) {
        for (c in value) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000c' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u").append(c.code.toString(16).padStart(4, '0')) else append(c)
            }
        }
    }

    /**
     * [text] as maps, lists, strings, numbers (as [Double]), booleans and nulls; throws
     * [IllegalArgumentException] on anything that is not one JSON value.
     */
    fun parse(text: String): Any? {
        val reader = Reader(text)
        val value = reader.value(0)
        reader.space()
        require(reader.at == text.length) { "trailing text at ${reader.at}" }
        return value
    }

    private class Reader(val text: String) {
        var at = 0

        fun space() {
            while (at < text.length && text[at] in " \t\r\n") at++
        }

        fun value(depth: Int): Any? {
            require(depth < 200) { "nested too deep" }
            space()
            require(at < text.length) { "unexpected end" }
            return when (val c = text[at]) {
                '{' -> {
                    at++
                    val map = LinkedHashMap<String, Any?>()
                    space()
                    if (text.getOrNull(at) == '}') { at++; return map }
                    while (true) {
                        space()
                        require(text.getOrNull(at) == '"') { "expected a key at $at" }
                        val key = string()
                        space()
                        expect(':')
                        map[key] = value(depth + 1)
                        space()
                        if (text.getOrNull(at) == ',') { at++; continue }
                        expect('}')
                        return map
                    }
                }
                '[' -> {
                    at++
                    val list = ArrayList<Any?>()
                    space()
                    if (text.getOrNull(at) == ']') { at++; return list }
                    while (true) {
                        list += value(depth + 1)
                        space()
                        if (text.getOrNull(at) == ',') { at++; continue }
                        expect(']')
                        return list
                    }
                }
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> {
                    require(c == '-' || c.isDigit()) { "unexpected '$c' at $at" }
                    val start = at
                    while (at < text.length && (text[at].isDigit() || text[at] in "+-.eE")) at++
                    text.substring(start, at).toDoubleOrNull() ?: throw IllegalArgumentException("bad number at $start")
                }
            }
        }

        private fun expect(c: Char) {
            require(text.getOrNull(at) == c) { "expected '$c' at $at" }
            at++
        }

        private fun literal(word: String, value: Any?): Any? {
            require(text.startsWith(word, at)) { "unexpected text at $at" }
            at += word.length
            return value
        }

        private fun string(): String {
            expect('"')
            val out = StringBuilder()
            while (true) {
                require(at < text.length) { "unterminated string" }
                when (val c = text[at++]) {
                    '"' -> return out.toString()
                    '\\' -> {
                        require(at < text.length) { "unterminated string" }
                        when (val e = text[at++]) {
                            'n' -> out.append('\n')
                            't' -> out.append('\t')
                            'r' -> out.append('\r')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000c')
                            'u' -> {
                                require(at + 4 <= text.length) { "bad escape" }
                                out.append(text.substring(at, at + 4).toInt(16).toChar())
                                at += 4
                            }
                            else -> out.append(e)
                        }
                    }
                    else -> out.append(c)
                }
            }
        }
    }
}
