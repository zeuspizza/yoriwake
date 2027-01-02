package io.github.zeuspizza.yoriwake.gradle.report

import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * Where things are in one JUnit XML report, by byte, so that tests can be added to it and every other byte
 * kept: a parser that writes what it read changes quoting, empty elements and line ends. Read as a stream,
 * since a report holds everything its tests printed.
 */
internal class JUnitXmlScan private constructor(
    val suite: String,
    val hostname: String?,
    /** Each test's class name and name. */
    val tests: Set<Pair<String, String>>,
    private val counts: List<Count>,
    private val insertion: Insertion,
) {
    /** A count of the suite's: [value] at the bytes [from] to [until]. */
    private class Count(val from: Long, val until: Long, val value: Int)

    /** Where tests go: before the suite's own output or its end tag; [alone] where the suite is one empty tag, and [at] its `/`. */
    private class Insertion(val at: Long, val beforeEnd: Boolean, val alone: Boolean)

    /** Copies [from], which this describes, to [to] with [cases] added and counted as skipped. */
    fun copyWith(from: File, to: File, cases: List<String>) {
        val added = when {
            insertion.alone -> cases.joinToString("", prefix = ">\n", postfix = "</testsuite>") { "  $it\n" }
            insertion.beforeEnd -> cases.joinToString("") { "  $it\n" }
            else -> cases.joinToString("") { "$it\n  " }
        }
        val edits = counts.map { Triple(it.from, it.until, (it.value + cases.size).toString()) } +
            Triple(insertion.at, if (insertion.alone) insertion.at + 2 else insertion.at, added)
        from.inputStream().use { input ->
            to.outputStream().buffered().use { out ->
                var at = 0L
                for ((start, end, text) in edits.sortedBy { it.first }) {
                    input.copyTo(out, start - at)
                    out.write(text.toByteArray())
                    input.copyTo(OutputStream.nullOutputStream(), end - start)
                    at = end
                }
                input.copyTo(out)
            }
        }
    }

    private fun InputStream.copyTo(out: OutputStream, length: Long) {
        val buffer = ByteArray(1 shl 16)
        var left = length
        while (left > 0) {
            val read = read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            check(read > 0) { "the report ended while it was read" }
            out.write(buffer, 0, read)
            left -= read
        }
    }

    private class Bytes(private val input: InputStream) {
        private val buffer = ByteArray(1 shl 16)
        private var filled = 0
        private var next = 0

        /** How many bytes were taken. */
        var at = 0L
            private set

        fun take(): Int {
            if (next == filled) {
                filled = input.read(buffer)
                next = 0
                if (filled <= 0) {
                    filled = 0
                    return -1
                }
            }
            at++
            return buffer[next++].toInt() and 0xFF
        }

        fun must(): Int = take().also { check(it >= 0) { "the report ends in the middle" } }

        /** Skips to the end of [end]. */
        fun skipPast(end: String) {
            var last = ""
            while (last != end) last = (last + must().toChar()).takeLast(end.length)
        }

        /** Skips the characters of an element, as CDATA may hold a whole test run's output. */
        fun skipPastCdata() {
            var brackets = 0
            while (true) when (must().toChar()) {
                ']' -> brackets++
                '>' -> if (brackets >= 2) return else brackets = 0
                else -> brackets = 0
            }
        }
    }

    companion object {
        private val ATTRIBUTE = Regex("""([^\s=/]+)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
        private val REFERENCE = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|[a-z]+);")

        /** Throws when [file] is not one `testsuite` in UTF-8, as both build tools write it. */
        fun of(file: File): JUnitXmlScan = file.inputStream().use { scan(Bytes(it)) }

        private fun scan(bytes: Bytes): JUnitXmlScan {
            val tests = LinkedHashSet<Pair<String, String>>()
            var root: Map<String, Attribute>? = null
            var insertion: Insertion? = null
            var depth = 0
            while (true) {
                val byte = bytes.take()
                if (byte < 0) break
                if (byte != '<'.code) continue
                val start = bytes.at - 1
                when (val first = bytes.must().toChar()) {
                    '?' -> {
                        val text = StringBuilder()
                        while (!text.endsWith("?>")) text.append(bytes.must().toChar())
                        val encoding = Regex("""encoding\s*=\s*["']([^"']*)""").find(text)?.groupValues?.get(1)
                        check(encoding == null || encoding.equals("UTF-8", ignoreCase = true)) { "the report is in $encoding" }
                    }
                    '!' -> when (bytes.must().toChar()) {
                        '-' -> bytes.skipPast("-->")
                        '[' -> bytes.skipPastCdata()
                        else -> error("the report has a document type")
                    }
                    '/' -> {
                        bytes.skipPast(">")
                        if (--depth == 0 && insertion == null) insertion = Insertion(start, beforeEnd = true, alone = false)
                    }
                    else -> {
                        val tag = tag(bytes, first)
                        val name = tag.takeWhile { !it.isWhitespace() && it != '/' && it != '>' }
                        val alone = tag.endsWith("/>")
                        if (depth == 0) {
                            check(root == null && name == "testsuite") { "the report is no single test suite" }
                            root = attributes(tag, start + 1)
                            if (alone) insertion = Insertion(bytes.at - 2, beforeEnd = true, alone = true)
                        } else if (depth == 1 && name == "testcase") {
                            val of = attributes(tag, 0)
                            tests += of["classname"]?.value.orEmpty() to of["name"]?.value.orEmpty()
                        } else if (depth == 1 && name == "system-out" && insertion == null) {
                            insertion = Insertion(start, beforeEnd = false, alone = false)
                        }
                        if (!alone) depth++
                    }
                }
            }
            val suite = checkNotNull(root) { "the report holds no test suite" }
            check(depth == 0) { "the report ends in the middle" }
            return JUnitXmlScan(
                suite["name"]?.value.orEmpty(), suite["hostname"]?.value, tests,
                listOf("tests", "skipped").mapNotNull { suite[it] }.map { Count(it.from, it.until, it.value.toInt()) },
                checkNotNull(insertion),
            )
        }

        private class Attribute(val value: String, val from: Long, val until: Long)

        /** A start tag from its name to its end, a byte a character: a value may hold `>`. */
        private fun tag(bytes: Bytes, first: Char): String {
            val tag = StringBuilder().append(first)
            var quote = ' '
            while (true) {
                val char = bytes.must().toChar()
                tag.append(char)
                when {
                    quote != ' ' -> if (char == quote) quote = ' '
                    char == '"' || char == '\'' -> quote = char
                    char == '>' -> return tag.toString()
                }
            }
        }

        private fun attributes(tag: String, at: Long): Map<String, Attribute> = ATTRIBUTE.findAll(tag).associate { match ->
            val value = checkNotNull(match.groups[2] ?: match.groups[3])
            match.groupValues[1] to Attribute(
                unescaped(String(value.value.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)), at + value.range.first, at + value.range.last + 1,
            )
        }

        private fun unescaped(value: String): String = if ('&' !in value) value else REFERENCE.replace(value) { match ->
            val name = match.groupValues[1]
            when {
                name.startsWith("#x") -> String(Character.toChars(name.drop(2).toInt(16)))
                name.startsWith("#") -> String(Character.toChars(name.drop(1).toInt()))
                else -> mapOf("lt" to "<", "gt" to ">", "amp" to "&", "quot" to "\"", "apos" to "'")[name] ?: match.value
            }
        }
    }
}
