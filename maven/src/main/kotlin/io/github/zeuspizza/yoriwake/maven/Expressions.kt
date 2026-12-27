package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.capture.NamedText

// Decisions about a plugin's configuration that need nothing of Maven, so a unit test can load
// them without Maven on its class path.

internal val POM_EXPRESSION = Regex("""[$@]\{([^}]+)}""")

/**
 * [value] with each `${name}` and `@{name}` replaced by what [lookup] knows of the name, nothing
 * where it knows none; null when nothing but blanks is left.
 */
internal fun resolveExpressions(value: String?, lookup: (String) -> String?): String? =
    value?.let { POM_EXPRESSION.replace(it) { m -> lookup(m.groupValues[1]).orEmpty() } }?.takeIf(String::isNotBlank)

/** A plugin configuration's element, as [canonicalText] reads it. */
internal class ConfigurationNode(
    val name: String,
    val attributes: List<Pair<String, String>>,
    val value: String?,
    val children: List<ConfigurationNode>,
)

/**
 * [node] as text: element and attribute order kept, each value's expressions [resolve]d, as a
 * property the POM sets reaches the fork through them, and its whitespace collapsed. `argLine` is
 * left out: it is compared resolved, its JaCoCo agent's options left out, as yoriwake shapes them.
 *
 * Each value goes by its element's or attribute's name, a `value` also by the `name` or `key` beside
 * it or on the element around it, an element's own text also by its `name` or `key` attribute, a part of it by what [origins] says it was made from, and a `name=value` inside by that name.
 *
 * A parameter of [node] named in [asWritten] keeps its expression, so another value of the property
 * it names is no difference.
 */
internal fun canonicalText(
    node: ConfigurationNode, origins: PomOrigins, asWritten: Set<String> = emptySet(), resolve: (String) -> String,
): NamedText =
    NamedText.Builder().apply {
        element(node, null, asWritten) { value, places, written ->
            val resolved = if (written) value else resolve(value)
            // An expression still in the value, such as a plugin's own default, needs no POM to say so.
            NamedText(resolved, origins.within(value, resolved) + places.flatMap { origins.of(it, resolved) } + NamedText.scanned(resolved).spans)
        }
    }.build()

/** [asWritten] names children of [node] whose values [read] is told to keep as they are, all of them when [written]. */
private fun NamedText.Builder.element(
    node: ConfigurationNode, beside: String?, asWritten: Set<String>, written: Boolean = false, read: (String, List<String>, Boolean) -> NamedText,
) {
    if (node.name == "argLine") return
    append("<" + node.name)
    val named = NAMING.firstNotNullOfOrNull { name -> node.attributes.firstOrNull { it.first == name }?.second }
    node.attributes.forEach { (name, value) ->
        append(" $name=\"").named(listOfNotNull(named.takeIf { name == VALUE }, name)) {
            append(read(value, listOfNotNull(named.takeIf { name == VALUE }, name), written))
        }.append("\"")
    }
    append(">")
    // An element that holds others, such as a target, is not named by its attribute: all of it would go by that name.
    val names = listOfNotNull(beside.takeIf { node.name == VALUE }, named.takeIf { node.children.isEmpty() }, node.name).distinct()
    named(names) {
        if (node.children.isEmpty()) node.value?.let { append(read(it, names, written).collapsed()) }
        val sibling = NAMING.firstNotNullOfOrNull { name -> node.children.firstOrNull { it.name == name }?.value?.trim() }
        node.children.forEach { element(it, sibling ?: named ?: beside.takeIf { node.name in VALUES }, emptySet(), written || it.name in asWritten, read) }
    }
    append("</" + node.name + ">")
}

/** What names the `value` beside it. */
private val NAMING = listOf("name", "key")
private const val VALUE = "value"

/** What stands between a name and its values. */
internal val VALUES = setOf(VALUE, "values")

/** The properties the expressions of [value] name, and those that the values [lookup] gives them name in turn. */
internal fun namedProperties(value: String?, lookup: (String) -> String?): Set<String> {
    val names = mutableSetOf<String>()
    fun visit(text: String?) {
        text?.let { POM_EXPRESSION.findAll(it) }?.map { it.groupValues[1] }?.filter(names::add)?.forEach { visit(lookup(it)) }
    }
    visit(value)
    return names
}

/**
 * Whether Surefire or Failsafe at [version] hands the fork the invocation's user properties:
 * always before 3.4.0, and from then unless `promoteUserPropertiesToSystemProperties`, [value]
 * once resolved, is false. A version that cannot be read counts as before 3.4.0, so the
 * properties are compared rather than left out.
 */
internal fun promotesUserProperties(value: String?, version: String?): Boolean {
    if (!value?.trim().equals("false", ignoreCase = true)) return true
    val parts = version.orEmpty().split('.', '-').map { it.toIntOrNull() ?: 0 }
    val major = parts.getOrElse(0) { 0 }
    return major < 3 || (major == 3 && parts.getOrElse(1) { 0 } < 4)
}

/**
 * [line] without its JaCoCo agent: that agent's argument, quotes and all, and what is left. Null when
 * it loads none.
 */
internal fun splitJacocoAgent(line: String): Pair<String, String>? {
    val argument = RAW_ARGUMENT.findAll(line).firstOrNull { JACOCO_AGENT_ARGUMENT.containsMatchIn(it.value) } ?: return null
    return argument.value to
        listOf(line.take(argument.range.first), line.drop(argument.range.last + 1)).map(String::trim).filter(String::isNotEmpty).joinToString(" ")
}

/** One argument of a command line as it is written: whitespace inside quotes is part of it. */
private val RAW_ARGUMENT = Regex("""(?:"(?:\\.|[^"\\])*"|'[^']*'|[^\s"'])+""")

/**
 * A command line's arguments as Surefire splits an argLine and the `java` launcher splits
 * `JDK_JAVA_OPTIONS`: whitespace outside quotes separates them, and a single- or double-quoted
 * run, anywhere in an argument, keeps its whitespace and loses its quotes, so
 * `destfile="a b"` stays one argument.
 */
internal fun splitArguments(line: String): List<String> {
    val arguments = mutableListOf<String>()
    val current = StringBuilder()
    var quote: Char? = null
    for (c in line) {
        when {
            quote != null -> if (c == quote) quote = null else current.append(c)
            c == '"' || c == '\'' -> quote = c
            c.isWhitespace() -> if (current.isNotEmpty()) arguments += current.toString().also { current.clear() }
            else -> current.append(c)
        }
    }
    if (current.isNotEmpty()) arguments += current.toString()
    return arguments
}
