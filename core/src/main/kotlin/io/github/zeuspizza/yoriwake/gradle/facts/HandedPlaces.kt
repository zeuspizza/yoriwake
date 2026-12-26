package io.github.zeuspizza.yoriwake.gradle.facts

import java.io.File
import java.io.Serializable
import java.text.Normalizer

/**
 * Cuts a value a build hands its tests into the paths it may hold.
 *
 * A path ends at any character that can separate two of them, and a directory's own name may hold one: a
 * checkout under `First Last`, a module `a,b`. So the directories known by name are marked before the
 * value is cut, and put back into each part after: the build's root and the modules outside it by their
 * whole path, and every other name of a module's directory, or of one a [changed] file lies in, that
 * holds a separator. A part then means what it says, a jar a jar and a directory a directory.
 *
 * The root counts as given and as the file system resolves its links, in any letter case, with either
 * slash on Windows and more than one in a row, and with the escapes of a URL.
 */
internal class HandedPlaces private constructor(
    private val root: String,
    moduleDirs: Collection<String>,
    changed: Collection<String>,
    /** Whether paths are Windows', with its drives, slashes and path separator. */
    private val windows: Boolean,
) : Serializable {

    constructor(rootDir: File, moduleDirs: Collection<String>, changed: Collection<String> = emptyList()) :
        this(rootDir.absoluteFile.normalize().path, moduleDirs, changed, File.separatorChar == '\\')

    private val modules = moduleDirs.filter { it.isNotEmpty() }
    private val names = (modules + changed.mapTo(linkedSetOf()) { it.substringBeforeLast('/', "") }).flatMap { it.split('/') }
        .filter { name -> name.any(::separates) }.distinct()

    /**
     * [whole] finds a directory marked by its whole path, which [given] has as the build gives it, by the text
     * found as [spelled] writes it; [names] finds a name inside a path.
     */
    private class Marks(val whole: Regex?, val given: Map<String, String>, val names: Regex?)

    // Built when a value is first cut, and never stored.
    @Transient
    private var known: Marks? = null

    private fun marks(): Marks = known ?: run {
        fun canonical(path: String) = runCatching { File(path).canonicalPath }.getOrDefault(path)
        // Where neither a separator nor a link stands in its path, one outside the root is found as it is.
        val outside = modules.map { File(it) }.filter { it.isAbsolute || it.startsWith("..") }.map { File(root).resolve(it).normalize().path }
            .distinct().filter { path -> path.any { separates(it) && !(windows && it == ':') } || canonical(path) != path }
        val spellings = (outside + root).flatMap { given -> listOf(canonical(given), given).flatMap(::accents).map { it to given } }
            .filterNot { (spelling, _) -> spelling.all(::isSlash) }.distinctBy { it.first }
        Marks(
            anyOf(spellings.map { it.first }, ::wholePath),
            // The directory's own path last, which wins over another's that a link gives it.
            spellings.sortedBy { (spelling, given) -> spelling == given }.associate { (spelling, given) -> spelled(spelling) to given },
            anyOf(names.flatMap(::accents).distinct()) { "$START${Regex.escape(it)}$STOP" },
        )
    }.also { known = it }

    /**
     * The parts of [value], whatever separates them; with [coarse], also those a command line has: cut at
     * the path separator, `=` and `,` alone, and at blanks as well. More parts than paths only reach more
     * modules, which keeps more.
     */
    fun parts(value: String, coarse: Boolean = true): Set<String> = readings(value).flatMapTo(linkedSetOf()) { cut(it, coarse && it == value) }

    private fun cut(value: String, coarse: Boolean): Set<String> {
        val marks = marks()
        // What each mark stands for: the text found, and the directory it names as the build gives it.
        val found = mutableListOf<Pair<String, String>>()
        fun mark(kind: Char, text: String, given: String) = "$kind${found.size}$END".also { found += text to given }
        val parts = linkedSetOf<String>()
        fun takeAs(path: String) {
            if (path.isEmpty()) return
            fun restored(by: (Pair<String, String>) -> String) =
                MARK.replace(path) { mark -> found.getOrNull(mark.groupValues[1].toInt())?.let(by) ?: mark.value }
            parts += restored { it.first }
            parts += restored { it.second }
        }
        // A word alone is a path only as a command line has it: `fix(core): ...` names no directory `core`.
        fun takePath(path: String) {
            if (path.any { it == WHOLE || isSlash(it) }) takeAs(path)
        }
        fun take(part: String) {
            val path = part.trim().trim('"', '\'')
            // A list's brackets are no part of its first and last path; those of a name such as `web [1]` are.
            val bare = path.trim(*BRACKETS)
            if (bare == path) return takeAs(path)
            takePath(bare)
            if (path.count { it in "[{" } == path.count { it in "]}" } && !(path.first() in "[{" && path.last() in "]}")) takeAs(path)
        }
        val whole = marks.whole?.replace(value) { mark(WHOLE, it.value, marks.given[spelled(it.value)] ?: it.value) } ?: value
        val pathSeparator = if (windows) ';' else ':'
        if (coarse) {
            // With its blanks as well: a directory the build does not know by name may have one.
            whole.split(pathSeparator, '=', ',').forEach(::take)
            whole.split(pathSeparator, '=', ',', ' ', '\t', '\n').forEach(::take)
        }
        everyPart(marks.names?.replace(whole) { mark(NAME, it.value, it.value) } ?: whole).forEach { takePath(it.trim()) }
        return parts
    }

    private fun slashes() = if (windows) charArrayOf('/', '\\') else charArrayOf('/')

    private fun isSlash(c: Char) = c == '/' || windows && c == '\\'

    /** [path] as every spelling of it that [wholePath] finds is written: in one letter case, its accents and slashes alike. */
    private fun spelled(path: String) = anyCase(path.split(*slashes()).filter { it.isNotEmpty() }.joinToString("/"))

    /** Finds [path] where a path starts, so not `/repo` in `/data/repo`. */
    private fun wholePath(path: String): String {
        val between = if (windows) "[/\\\\]+" else "/+"
        val names = path.split(*slashes()).filter { it.isNotEmpty() }
        val fromSlash = isSlash(path[0])
        return "(?<![\\p{L}\\p{N}._" + (if (fromSlash) "/\\\\" else "") + "-])" +
            (if (fromSlash) between else "") + names.joinToString(between, transform = Regex::escape)
    }

    /**
     * [text] cut at everything that [separates], but for the colon of a Windows drive, and before each whole
     * path. What stands before a pattern, as `libs/` does in `libs/{a,b}`, hands over that whole directory.
     */
    private fun everyPart(text: String): List<String> {
        val parts = mutableListOf<String>()
        var start = 0
        for (at in text.indices) {
            if (text[at] == WHOLE) {
                parts += text.substring(start, at)
                start = at
            }
            if (!separates(text[at]) || text[at] == ':' && isDrive(text, start, at)) continue
            parts += text.substring(start, at)
            start = at + 1
        }
        return parts + text.substring(start)
    }

    private fun isDrive(text: String, start: Int, colon: Int) =
        windows && colon > start && text[colon - 1].isLetter() && (start until colon - 1).all { isSlash(text[it]) } &&
            colon + 1 < text.length && isSlash(text[colon + 1])

    companion object {
        private const val serialVersionUID = 1L

        /** Places of Windows paths or others', whatever the system: [root] is taken as it is written. */
        internal fun ofText(root: String, moduleDirs: Collection<String>, windows: Boolean) = HandedPlaces(root, moduleDirs, emptyList(), windows)

        // Characters for private use, which no path is expected to hold.
        private const val WHOLE = '\uE000'
        private const val NAME = '\uE001'
        private const val END = '\uE002'
        private val MARK = Regex("[$WHOLE$NAME]([0-9]{1,9})$END")

        /** Before and after a whole name, so not `lib` in `my-lib` or `libs`. */
        private const val START = "(?<![\\p{L}\\p{N}._-])"
        private const val STOP = "(?![\\p{L}\\p{N}._-])"

        private val ESCAPES = Regex("(?:%[0-9a-fA-F]{2})+")

        private val BRACKETS = charArrayOf('[', ']', '{', '}')

        /** Whether [c] can stand between two paths, or around one, in a list, a map, a query or a text. */
        private fun separates(c: Char) = c.isWhitespace() || c in "=,;:|[]{}()<>\"'`&?#"

        /** [name] as it is, and with each accented letter as one character and as two. */
        private fun accents(name: String) =
            listOf(name, Normalizer.normalize(name, Normalizer.Form.NFC), Normalizer.normalize(name, Normalizer.Form.NFD))

        /** Finds any of [texts], each as [pattern] writes it, the longest first: one may begin another. */
        private fun anyOf(texts: List<String>, pattern: (String) -> String): Regex? =
            if (texts.isEmpty()) null
            else Regex(texts.sortedByDescending(String::length).joinToString("|", transform = pattern), RegexOption.IGNORE_CASE)

        /** [value], and what it says once a URL's escapes are decoded, or its bytes are read as UTF-8 where a file's were taken one by one. */
        private fun readings(value: String): Set<String> {
            val read = linkedSetOf(value)
            if ('%' in value) read += ESCAPES.replace(value) { found ->
                String(ByteArray(found.value.length / 3) { found.value.substring(3 * it + 1, 3 * it + 3).toInt(16).toByte() }, Charsets.UTF_8)
            }
            if (value.any { it > '\u007F' } && value.all { it <= '\u00FF' }) read += String(value.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
            return read
        }
    }
}
