package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.agent.select.QueryAnswer

/** What a recorded test id is called in the reports of the map: its class, and the method a developer edits. */
internal object TestNames {

    /**
     * [type] is the test class's binary name, null for an id that names none, as a Cucumber scenario's;
     * [name] is empty for a class itself, which a failed set-up is recorded under.
     */
    data class Method(val type: String?, val name: String) {
        val label: String get() = listOfNotNull(type, name.ifEmpty { null }).joinToString(".")
    }

    private val CLASSES = setOf("class", "class-template", "runner", "spec")
    private val NESTED = setOf("nested-class", "nested-class-template")
    private val METHODS = setOf("method", "test-template", "test-factory")

    /** Segments a test has only once its container runs, which no source names; `invoc` is TestNG's. */
    private val INVOCATIONS =
        setOf("test-template-invocation", "class-template-invocation", "dynamic-test", "dynamic-container", "iteration", "invoc")

    private val ENGINES = setOf("engine", "suite")

    /**
     * The method [id] is a test of: every invocation of a parameterized test, a factory or a class
     * template has the same. An id of another shape is named by what follows its class.
     */
    fun of(id: String): Method {
        val segments = FilterRule.segments(id)
        if (segments.isEmpty()) return Method(null, id)
        describedByJUnit4(segments)?.let { return it }
        val type = typeOf(segments)
        val spec = segments.any { it[0] == "spec" }
        segments.firstOrNull { it[0] in METHODS || spec && it[0] == "feature" }?.let { (_, method) ->
            // Gradle's and Surefire's plain JUnit 4 name each row of a parameterized test, `one[0]`.
            val plain = segments.first()[1] == "junit4" && method.endsWith("]") && method.indexOf('[') > 0
            return Method(type, QueryAnswer.undeclared(if (plain) method.substringBefore('[') else method))
        }
        val rest = segments.filter { it[0] !in ENGINES && it[0] !in CLASSES && it[0] !in NESTED && it[0] != "fq-nested-class" }
        val named = rest.filter { it[0] !in INVOCATIONS }.ifEmpty { if (type != null) emptyList() else rest.ifEmpty { segments.takeLast(1) } }
        return Method(type, named.joinToString(" > ") { it[1] })
    }

    /** [of]'s label, with the invocation where [id] is one. */
    fun labelOf(id: String): String {
        val segments = FilterRule.segments(id)
        val invocations = segments.filter { it[0] in INVOCATIONS }.map { it[1] }
        val method = of(id)
        // A JUnit 4 parameter is part of the test's own name.
        val name = when {
            segments.any { it[0] == "runner" } -> segments.lastOrNull { it[0] == "test" }?.let { it[1].substringBeforeLast('(') }
            segments.firstOrNull()?.get(1) == "junit4" -> segments.lastOrNull { it[0] == "method" }?.get(1)
            else -> null
        } ?: method.name
        return Method(method.type, name).label + if (invocations.isEmpty()) "" else " [${invocations.joinToString(", ")}]"
    }

    /** The binary names of the classes a class-scoped record was written for. */
    fun ownersOf(recordId: String): Set<String> =
        recordId.removePrefix(AgentContract.CLASS_SCOPED_RECORD_PREFIX).split('|')
            .mapNotNullTo(LinkedHashSet()) { typeOf(FilterRule.segments(it)) }

    /** The class a change names: [className] without what is nested in it. */
    fun outermost(className: String): String {
        // A name may start with the sign itself.
        val at = className.indexOf('$', className.lastIndexOf('.') + 2)
        return if (at < 0) className else className.substring(0, at)
    }

    /** As [QueryAnswer.classOf], and the class of a class template, which selection has its own reading of. */
    private fun typeOf(segments: List<Array<String>>): String? = segments.fold(null as String?) { found, (kind, value) ->
        when {
            kind in CLASSES -> value
            found == null -> null
            kind in NESTED -> "$found$$value"
            // By the declaring class's binary name, which the test does not run under.
            kind == "fq-nested-class" -> "$found$${value.substringAfterLast('$')}"
            else -> found
        }
    }

    /** `[test:name[parameters](Class)]` as the Vintage engine writes it: the class is the test's own, not its suite's. */
    private fun describedByJUnit4(segments: List<Array<String>>): Method? {
        if (segments.none { it[0] == "runner" }) return null
        val described = segments.lastOrNull { it[0] == "test" }?.get(1) ?: return null
        val open = described.lastIndexOf('(')
        if (open <= 0 || !described.endsWith(")")) return null
        val name = described.substring(0, open)
        val bracket = name.indexOf('[')
        return Method(
            described.substring(open + 1, described.length - 1),
            if (bracket > 0 && name.endsWith("]")) name.substring(0, bracket) else name,
        )
    }
}
