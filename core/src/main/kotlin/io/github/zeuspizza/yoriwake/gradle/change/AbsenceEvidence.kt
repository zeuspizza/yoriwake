package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.select.AbsenceCheck
import io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope
import io.github.zeuspizza.yoriwake.gradle.bytecode.Recordability
import org.jacoco.core.runtime.WildcardMatcher

/**
 * Decides, per changed class, whether its absence from the coverage map is evidence of anything.
 *
 * Every condition must be established; anything that cannot be established forces a run.
 *
 * These are the conditions that need compiled classes and the resolved classpath. The test JVM adds
 * one more: the class must also be absent from a trustworthy loaded-class union, because a test can
 * load a class and assert on its fields or annotations without executing a line of it.
 *
 * A provable verdict means only: had a test executed this class, a probe would have fired, and
 * nothing else could have depended on it invisibly.
 */
internal object AbsenceEvidence {

    /** What was established for one changed class prefix; a refusal carries its [check], [reason] as prose. */
    data class Verdict(val provable: Boolean, val reason: String?, val check: AbsenceCheck? = null) {
        companion object {
            fun no(check: AbsenceCheck, reason: String) = Verdict(false, reason, check)
        }
    }

    /** Whether every class a prefix compiles to belongs to this task's own test output. */
    fun interface TestOutput {
        fun containsAllOf(prefix: String): Boolean
    }

    /**
     * The compiled classes a changed source file produced.
     *
     * Null (could not be enumerated) and an empty list are both refusals.
     */
    fun interface CompiledClasses {
        fun of(prefix: String): List<Pair<String, ByteArray>>?
    }

    /**
     * Which of these names appear as text in a resource the task can read. Asked once for all
     * names, because each call walks the classpath.
     */
    fun interface NamedInResources {
        fun matching(classNames: Collection<String>): Set<String>
    }

    /**
     * Assesses every changed prefix.
     *
     * @param scopes every scope the map's records were captured under. Empty makes every verdict a
     *   refusal.
     * @param inlinesAccountedFor true when the caller accounts for every inlined copy of these
     *   classes, which waives the refusal of Kotlin classes and nothing else.
     * @param testOutput which prefixes are this task's own test output: a test class there may
     *   declare constants that cannot leave it. See [constantsStayInTestClass].
     */
    fun assess(
        prefixes: Collection<String>,
        scopes: List<EffectiveScope>,
        compiled: CompiledClasses,
        namedInResources: NamedInResources,
        inlinesAccountedFor: Boolean = false,
        testOutput: TestOutput = TestOutput { false },
    ): Map<String, Verdict> {
        if (scopes.isEmpty()) {
            return prefixes.associateWith {
                Verdict.no(AbsenceCheck.SCOPE_UNRECORDED, "the scope JaCoCo was instrumenting under could not be established")
            }
        }
        // JaCoCo's own defaults: everything is included and nothing is excluded unless said.
        val matchers = scopes.map { scope ->
            matcher(scope.includes, default = "*")!! to matcher(scope.excludes, default = null)
        }
        val classesByPrefix = prefixes.associateWith { compiled.of(it) }
        val everyClass = classesByPrefix.values.filterNotNull().flatten().map { it.first }
        val named = namedInResources.matching(everyClass)
        return prefixes.associateWith { prefix ->
            verdictFor(prefix, matchers, classesByPrefix[prefix], named, inlinesAccountedFor, testOutput)
        }
    }

    private fun verdictFor(
        prefix: String,
        matchers: List<Pair<WildcardMatcher, WildcardMatcher?>>,
        classes: List<Pair<String, ByteArray>>?,
        namedInResources: Set<String>,
        inlinesAccountedFor: Boolean,
        testOutput: TestOutput,
    ): Verdict {
        if (classes.isNullOrEmpty()) {
            return Verdict.no(AbsenceCheck.NO_COMPILED_CLASS, "no compiled class could be found for $prefix")
        }
        classes.forEach { (name, bytes) ->
            // Every class the file declares (Kotlin puts top-level code in `FooKt`, constants in
            // `Foo$Companion`), against every scope the records were captured under.
            if (matchers.any { (includes, _) -> !includes.matches(name) }) {
                return Verdict.no(AbsenceCheck.NOT_INSTRUMENTED, "$name was outside the instrumentation scope, so no probe existed")
            }
            if (matchers.any { (_, excludes) -> excludes != null && excludes.matches(name) }) {
                return Verdict.no(AbsenceCheck.NOT_INSTRUMENTED, "$name was excluded from instrumentation, so no probe existed")
            }
            val recordable = Recordability.of(
                bytes, inlinesAccountedFor,
                constantsAccountedFor = constantsStayInTestClass(prefix, name, bytes, testOutput),
            )
            if (!recordable.recordable) {
                return Verdict(false, "$name cannot be recorded: ${recordable.reason}", recordable.check)
            }
            if (name in namedInResources) {
                // A class named as a string in a resource (e.g. a plugin registry in YAML) can be
                // loaded with no bytecode edge and no coverage record.
                return Verdict.no(AbsenceCheck.NAMED_IN_RESOURCE, "$name is named as a string in a resource this task reads")
            }
        }
        return Verdict(true, null)
    }

    /**
     * Whether [name] is a top-level class of this task's test output that declares a test and whose
     * constants are all private and stored in no field of its own; discovery runs its tests anyway.
     * javac copies a private constant only into classes of the same file, which share the prefix.
     * groovyc also copies one into another file's class, whose bytes then move with the value: the
     * comparison of compiled classes finds it, and a comparison that did not run forces. A nested
     * class is not covered, under its outer class's prefix or judged under its own name, as a class
     * whose bytes alone moved is.
     */
    private fun constantsStayInTestClass(
        prefix: String,
        name: String,
        bytes: ByteArray,
        testOutput: TestOutput,
    ): Boolean = name == prefix && '$' !in name &&
        Recordability.declaresTestMethod(bytes) &&
        !Recordability.declaresEscapableConstant(bytes) &&
        testOutput.containsAllOf(prefix)

    /**
     * [verdicts] with every provable prefix refused that compiles to a class carrying a
     * class-level annotation. A framework can act on the annotation alone, a Dagger module whose
     * `@Binds` are abstract or a bean a scan registers, so no test need load the class for one to
     * depend on it. One kept in the class file only is refused as [classFileOnlyRefusal] says.
     *
     * A class in this task's test output that declares a test method is exempt: discovery runs it,
     * so it never narrows on absence. A helper beside it, or nested in it, is not. So is a class of
     * [unfound], new since the capture: no test could have found it to read an annotation of.
     *
     * Reflection never returns an annotation kept only in the class file, and whoever opens that file
     * leaves a read the test JVM asks for later. So a class whose class-level annotations are all of that
     * kind passes when [classFileOnlyRefusal] gives no reason against it. A class of the test output never does:
     * the test JVM asks neither for a read nor for a load of one.
     */
    fun unannotated(
        verdicts: Map<String, Verdict>,
        compiled: CompiledClasses,
        testOutput: TestOutput,
        unfound: Set<String> = emptySet(),
        /** Why a class annotated in its class file only is refused all the same, by name and bytes; null when it is not. */
        classFileOnlyRefusal: (String, ByteArray) -> String? = { _, _ -> "a tool that reads class files can act on it" },
    ): Map<String, Verdict> = verdicts.mapValues { (prefix, verdict) ->
        if (!verdict.provable) return@mapValues verdict
        val classes = compiled.of(prefix)
        if (classes.isNullOrEmpty()) {
            return@mapValues Verdict.no(AbsenceCheck.NO_COMPILED_CLASS, "no compiled class could be found for $prefix")
        }
        val discovered = testOutput.containsAllOf(prefix)
        classes.forEach { (name, bytes) ->
            if (name in unfound) return@forEach
            val annotations = Recordability.classAnnotations(bytes)
            val runtime = Recordability.classAnnotations(bytes, runtimeOnly = true)
            if (annotations == null || runtime == null) {
                return@mapValues Verdict.no(AbsenceCheck.UNREADABLE, "the annotations of $name could not be read")
            }
            if (annotations.isEmpty() || (discovered && Recordability.declaresTestMethod(bytes))) {
                return@forEach
            }
            val why = when {
                runtime.isNotEmpty() -> "which a framework can act on without any test loading the class"
                discovered -> "and it is a class of the test output, whose loading is not judged"
                else -> "kept in the class file only, and " + (classFileOnlyRefusal(name, bytes) ?: return@forEach)
            }
            val first = (runtime.ifEmpty { annotations }).first().removePrefix("L").removeSuffix(";").replace('/', '.')
            return@mapValues Verdict.no(AbsenceCheck.ANNOTATED, "$name carries the class-level annotation @$first, $why")
        }
        verdict
    }

    /**
     * JaCoCo's own pattern matcher, so "was this instrumented" is answered exactly as JaCoCo does. Its
     * agent compares patterns and class names with slashes; here both have dots.
     */
    private fun matcher(patterns: List<String>, default: String?): WildcardMatcher? = when {
        patterns.isNotEmpty() -> WildcardMatcher(patterns.joinToString(":", transform = EffectiveScope::dotted))
        default != null -> WildcardMatcher(default)
        else -> null
    }

}
