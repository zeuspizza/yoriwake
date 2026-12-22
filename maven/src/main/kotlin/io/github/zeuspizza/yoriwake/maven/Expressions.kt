package io.github.zeuspizza.yoriwake.maven

// Decisions about a plugin's configuration that need nothing of Maven, so a unit test can load
// them without Maven on its class path.

private val EXPRESSION = Regex("""[$@]\{([^}]+)}""")

/**
 * [value] with each `${name}` and `@{name}` replaced by what [lookup] knows of the name, nothing
 * where it knows none; null when nothing but blanks is left.
 */
internal fun resolveExpressions(value: String?, lookup: (String) -> String?): String? =
    value?.let { EXPRESSION.replace(it) { m -> lookup(m.groupValues[1]).orEmpty() } }?.takeIf(String::isNotBlank)

/** The properties the expressions of [value] name, and those that the values [lookup] gives them name in turn. */
internal fun namedProperties(value: String?, lookup: (String) -> String?): Set<String> {
    val names = mutableSetOf<String>()
    fun visit(text: String?) {
        text?.let { EXPRESSION.findAll(it) }?.map { it.groupValues[1] }?.filter(names::add)?.forEach { visit(lookup(it)) }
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
