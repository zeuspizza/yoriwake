package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.capture.NamedText
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.nio.charset.Charset
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Which part of a value came from which property or variable, told by the POMs as they were written:
 * Maven puts a property's value into a configuration before anything else sees it. A place's value is
 * laid against what the POMs write at a place of that name, so a text that merely holds the same
 * characters as a secret is not taken for it. [lookup] gives a property's or variable's value now, as a
 * plugin's parameter has it; [project] the value the POMs give it, which Maven prefers to a system
 * property's in the POM itself.
 */
internal class PomOrigins(
    poms: List<String>, private val lookup: (String) -> String?, private val project: (String) -> String? = { null },
) : NamedText.Origins {

    /** What the POMs write at each place, its expressions unresolved. */
    private val written: Map<String, Set<String>> by lazy { read(poms) { resolveExpressions(it, lookup) } }

    override fun of(place: String, value: String): List<NamedText.Span> = of(place, value, NESTED, mutableMapOf())

    /** The values [name] can stand for, also without the line break at the end that an argLine drops. */
    private fun valuesOf(name: String): List<String> =
        listOfNotNull(lookup(name), project(name)).flatMap { listOf(it, it.trim()) }.distinct()

    /** [told] keeps each answer of one question, so that properties made from properties are followed once each. */
    private fun of(place: String, value: String, deep: Int, told: MutableMap<Triple<String, String, Int>, List<NamedText.Span>>): List<NamedText.Span> {
        if (deep == 0) return emptyList()
        return told[Triple(place, value, deep)] ?: run {
            val all = written[place].orEmpty().filter { fits(it, value) }
            // `<a>${a}</a>` hands the property of that name on, whose own value is written here too.
            val (handing, own) = all.partition { POM_EXPRESSION.matchEntire(it)?.groupValues?.get(1) == place }
            val each = own.ifEmpty { all }.map { within(it, value, deep, told).toSet() }
            // Still by its name: an argument of an argLine goes by no other.
            val handed = if (own.isEmpty()) emptyList() else handing.flatMap { within(it, value, 1, told) }.map { it.copy(openEnded = true) }
            // Written there more than one way, as `<argument>` is: which one this value is cannot be told,
            // so one withheld here must not pass for a value that only happens to equal the secret's,
            // unless every way leads to the same.
            handed + each.flatMapTo(linkedSetOf()) { it }.map { span -> if (each.all { span in it }) span else span.copy(openEnded = true) }.distinct()
        }.also { told[Triple(place, value, deep)] = it }
    }

    private fun fits(template: String, value: String): Boolean {
        val expressions = POM_EXPRESSION.findAll(template).toList()
        return when {
            expressions.isEmpty() -> template == value.trim()
            // Nothing but expressions nobody can resolve fits any value, and so says nothing of this one.
            POM_EXPRESSION.replace(template, "").isBlank() && expressions.all { valuesOf(it.groupValues[1]).isEmpty() } -> false
            else -> partsOf(template, value) != null
        }
    }

    /** The parts of [value] the expressions of [template] put there; none when it is not made from it. */
    fun within(template: String, value: String): List<NamedText.Span> = within(template, value, NESTED, mutableMapOf())

    private fun within(
        template: String, value: String, deep: Int, told: MutableMap<Triple<String, String, Int>, List<NamedText.Span>>,
    ): List<NamedText.Span> {
        val expressions = POM_EXPRESSION.findAll(template).toList()
        if (expressions.isEmpty()) return emptyList()
        val parts = partsOf(template, value) ?: return emptyList()
        return expressions.indices.filter { i -> valuesOf(expressions[i].groupValues[1]).any(String::isNotEmpty) && !parts[i].isEmpty() }.flatMap { i ->
            val name = expressions[i].groupValues[1]
            val part = parts[i]
            of(name, value.substring(part), deep - 1, told).map { it.copy(start = it.start + part.first, end = it.end + part.first) } +
                NamedText.Span(part.first, part.last + 1, listOf(name, name.removePrefix("env.")).distinct())
        }
    }

    /** [value] laid against [template]: the part each expression put there, null when it does not fit. */
    private fun partsOf(template: String, value: String): List<IntRange>? {
        val text = template.trim()
        var at = 0
        val pieces = mutableListOf<TextFit.Piece>()
        POM_EXPRESSION.findAll(text).forEach { found ->
            pieces += TextFit.Piece(listOf(text.substring(at, found.range.first)), told = false)
            // A value only Maven's model knows, such as a directory, stands for any text.
            pieces += TextFit.Piece(valuesOf(found.groupValues[1]).ifEmpty { null }, told = true)
            at = found.range.last + 1
        }
        pieces += TextFit.Piece(listOf(text.substring(at)), told = false)
        return TextFit.of(pieces, value)
    }

    private companion object {
        private const val serialVersionUID = 1L

        /** How far a property made from a property is followed. */
        private const val NESTED = 8

        private fun read(poms: List<String>, resolve: (String) -> String?): Map<String, Set<String>> {
            val written = mutableMapOf<String, MutableSet<String>>()
            fun write(place: String, value: String) {
                if (place.isBlank() || value.isBlank()) return
                // A name can be made from a property too.
                listOfNotNull(place, resolve(place).takeIf { "{" in place }).forEach { written.getOrPut(it.trim()) { mutableSetOf() } += value.trim() }
            }
            fun childrenOf(element: Element) = (0 until element.childNodes.length).map { element.childNodes.item(it) }.filterIsInstance<Element>()
            fun visit(element: Element) {
                val attributes = (0 until element.attributes.length).map { element.attributes.item(it) }.associate { it.nodeName to it.nodeValue }
                val given = attributes["name"] ?: attributes["key"]
                attributes.forEach { (name, value) -> write(name, value) }
                attributes["value"]?.let { write(given.orEmpty(), it) }
                val children = childrenOf(element)
                children.forEach(::visit)
                val named = children.firstOrNull { it.nodeName == "name" || it.nodeName == "key" }?.textContent ?: given
                fun values(of: List<Element>): List<Element> = of.flatMap { child ->
                    val inner = childrenOf(child)
                    if (child.nodeName == "value" && inner.isEmpty()) listOf(child) else if (child.nodeName in VALUES) values(inner) else emptyList()
                }
                if (named != null) values(children).forEach { write(named, it.textContent) }
                if (children.isNotEmpty()) return
                val text = element.textContent
                if (given != null) write(given, text)
                write(element.nodeName, text)
                // An argLine, or a property one is made from: each argument is a place of its own.
                val arguments = if ('-' in text) splitArguments(text) else emptyList()
                if (arguments.any { it.startsWith("-") }) arguments.forEach { argument ->
                    if (argument.startsWith("-D") && '=' in argument) write(argument.substring(2).substringBefore('='), argument.substringAfter('='))
                    else write(NamedText.ARG_LINE, argument)
                }
            }
            poms.forEach { pom ->
                visit(parsedPom(pom) ?: error("a POM of the module or its parents could not be read, so where its values come from cannot be told"))
            }
            return written
        }
    }
}

/** The root element of [pom], null when it is no XML. */
internal fun parsedPom(pom: String): Element? = runCatching {
    val factory = DocumentBuilderFactory.newInstance().apply {
        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
    }
    factory.newDocumentBuilder().apply { setErrorHandler(null) }.parse(InputSource(StringReader(pom))).documentElement
}.getOrNull()

private val XML_ENCODING = Regex("""^\s*<\?xml[^>]*?\sencoding\s*=\s*["']([\w.:-]+)["']""")

/** The text of an XML file's [bytes], by its byte order mark or its declaration, as Maven reads a POM; without the mark. */
internal fun xmlText(bytes: ByteArray): String {
    fun starts(vararg mark: Int) = bytes.size >= mark.size && mark.indices.all { bytes[it] == mark[it].toByte() }
    fun after(mark: Int, charset: Charset) = String(bytes, mark, bytes.size - mark, charset)
    return when {
        starts(0xEF, 0xBB, 0xBF) -> after(3, Charsets.UTF_8)
        starts(0xFE, 0xFF) -> after(2, Charsets.UTF_16BE)
        starts(0xFF, 0xFE) -> after(2, Charsets.UTF_16LE)
        else -> {
            val declared = XML_ENCODING.find(String(bytes, 0, minOf(bytes.size, 256), Charsets.ISO_8859_1))?.groupValues?.get(1)
            after(0, declared?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8)
        }
    }
}
