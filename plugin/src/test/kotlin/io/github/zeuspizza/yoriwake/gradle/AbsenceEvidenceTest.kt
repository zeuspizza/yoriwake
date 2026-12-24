package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.select.AbsenceCheck
import io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope
import io.github.zeuspizza.yoriwake.gradle.change.AbsenceEvidence
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Each condition under which absence of coverage proves nothing, violated on purpose.
class AbsenceEvidenceTest {

    private fun bytesOf(name: String): ByteArray =
        checkNotNull(javaClass.classLoader.getResourceAsStream(name.replace('.', '/') + ".class"))
            .use { it.readBytes() }

    private val logic = "io.github.zeuspizza.yoriwake.gradle.fixtures.HasLogic"
    private val invisible = "io.github.zeuspizza.yoriwake.gradle.fixtures.HasInvisibleAnnotation"
    private val visible = "io.github.zeuspizza.yoriwake.gradle.fixtures.HasVisibleAnnotation"
    private val constant = "io.github.zeuspizza.yoriwake.gradle.fixtures.HasConstant"

    private val compiled = AbsenceEvidence.CompiledClasses { prefix ->
        listOf(prefix to bytesOf(prefix))
    }

    private val namedNowhere = AbsenceEvidence.NamedInResources { emptySet() }

    private val nothingInTestOutput = AbsenceEvidence.TestOutput { false }

    private fun assess(
        prefix: String,
        scopes: List<EffectiveScope> = listOf(EffectiveScope(listOf("io.github.zeuspizza.yoriwake.gradle.fixtures.*"), emptyList())),
        compiled: AbsenceEvidence.CompiledClasses = this.compiled,
        named: AbsenceEvidence.NamedInResources = namedNowhere,
    ) = AbsenceEvidence.assess(listOf(prefix), scopes, compiled, named).getValue(prefix)

    @Test
    fun `a recordable class inside the scope, named nowhere, is provable`() {
        assertTrue(assess(logic).provable)
    }

    @Test
    fun `a scope that could not be established proves nothing`() {
        // Records describe the scope in force when they were captured, not current configuration.
        val verdict = assess(logic, scopes = emptyList())

        assertFalse(verdict.provable)
        assertTrue(verdict.reason!!.contains("could not be established"))
    }

    @Test
    fun `a class the host excluded from instrumentation proves nothing`() {
        // A class the host excludes looks exactly like an untested one.
        val verdict = assess(
            logic,
            scopes = listOf(EffectiveScope(listOf("io.github.zeuspizza.yoriwake.gradle.*"), listOf("io.github.zeuspizza.yoriwake.gradle.fixtures.*"))),
        )

        assertFalse(verdict.provable)
        assertTrue(verdict.reason!!.contains("excluded from instrumentation"))
    }

    @Test
    fun `a class outside the includes proves nothing`() {
        val verdict = assess(logic, scopes = listOf(EffectiveScope(listOf("com.elsewhere.*"), emptyList())))

        assertFalse(verdict.provable)
        assertTrue(verdict.reason!!.contains("outside the instrumentation scope"))
    }

    @Test
    fun `a constant holder proves nothing, whatever else it declares`() {
        // No probe exists to fire, and the value is inlined into consumers whose sources did not
        // change.
        assertFalse(assess(constant).provable)
    }

    @Test
    fun `a sibling class in the same file disqualifies the prefix`() {
        // A Kotlin file's constants live in `Foo$Companion` and its functions in `FooKt`; judging
        // `Foo` alone misses them.
        val bothClasses = AbsenceEvidence.CompiledClasses {
            listOf(logic to bytesOf(logic), constant to bytesOf(constant))
        }

        assertFalse(assess(logic, compiled = bothClasses).provable)
    }

    @Test
    fun `a class named as a string in a resource proves nothing`() {
        // A class named in test-resource YAML and resolved by a registry has no bytecode edge and
        // no coverage record.
        val verdict = assess(logic, named = { names -> names.filter { it == logic }.toSet() })

        assertFalse(verdict.provable)
        assertTrue(verdict.reason!!.contains("named as a string in a resource"))
    }

    @Test
    fun `a prefix with no compiled class proves nothing`() {
        assertFalse(assess(logic, compiled = { null }).provable)
        assertFalse(assess(logic, compiled = { emptyList() }).provable)
    }

    @Test
    fun `each refusal carries the check that gave it`() {
        val kotlin = "io.github.zeuspizza.yoriwake.gradle.fixtures.OrdinaryKotlin"
        val elsewhere = listOf(EffectiveScope(listOf("com.elsewhere.*"), emptyList()))
        val leftOut = listOf(EffectiveScope(emptyList(), listOf("$logic*")))
        val unreadable = AbsenceEvidence.CompiledClasses { listOf(it to byteArrayOf(1, 2, 3)) }
        fun annotated(prefix: String, compiled: AbsenceEvidence.CompiledClasses = this.compiled) =
            AbsenceEvidence.unannotated(mapOf(prefix to AbsenceEvidence.Verdict(true, null)), compiled, nothingInTestOutput).getValue(prefix)

        assertEquals(null, assess(logic).check)
        assertEquals(AbsenceCheck.SCOPE_UNRECORDED, assess(logic, scopes = emptyList()).check)
        assertEquals(AbsenceCheck.NO_COMPILED_CLASS, assess(logic, compiled = { null }).check)
        assertEquals(AbsenceCheck.NOT_INSTRUMENTED, assess(logic, scopes = elsewhere).check)
        assertEquals(AbsenceCheck.NOT_INSTRUMENTED, assess(logic, scopes = leftOut).check)
        assertEquals(AbsenceCheck.KOTLIN, assess(kotlin).check)
        assertEquals(AbsenceCheck.CONSTANT, assess(constant).check)
        assertEquals(AbsenceCheck.UNREADABLE, assess(logic, compiled = unreadable).check)
        assertEquals(AbsenceCheck.NAMED_IN_RESOURCE, assess(logic, named = { it.toSet() }).check)
        assertEquals(AbsenceCheck.ANNOTATED, annotated(visible).check)
        assertEquals(AbsenceCheck.UNREADABLE, annotated(logic, unreadable).check)
        assertEquals(AbsenceCheck.NO_COMPILED_CLASS, annotated(logic) { emptyList() }.check)
        assertEquals(AbsenceCheck.NO_PROBE, assess("java.lang.Runnable", listOf(EffectiveScope(emptyList(), emptyList())), { runnable() }).check)
    }

    /** An interface with no code. */
    private fun runnable() = listOf(
        "java.lang.Runnable" to checkNotNull(Runnable::class.java.getResourceAsStream("Runnable.class")).use { it.readBytes() },
    )

    @Test
    fun `an empty include list means JaCoCo was watching everything, not nothing`() {
        // Empty includes is JaCoCo's default and means the whole classpath.
        assertTrue(assess(logic, scopes = listOf(EffectiveScope(emptyList(), emptyList()))).provable)
    }

    @Test
    fun `every prefix gets a verdict`() {
        val verdicts = AbsenceEvidence.assess(
            listOf(logic, constant), listOf(EffectiveScope(emptyList(), emptyList())), compiled, namedNowhere,
        )

        assertEquals(setOf(logic, constant), verdicts.keys)
    }

    @Test
    fun `a class one of the map's scopes was not watching proves nothing`() {
        // A map can hold records captured under more than one scope, e.g. after packages moved;
        // absence from records nobody was watching proves nothing.
        val verdict = assess(
            logic,
            scopes = listOf(
                EffectiveScope(listOf("io.github.zeuspizza.yoriwake.gradle.fixtures.*"), emptyList()),
                EffectiveScope(listOf("com.elsewhere.*"), emptyList()),
            ),
        )

        assertFalse(verdict.provable)
    }

    @Test
    fun `a class every recorded scope was watching is still provable`() {
        assertTrue(
            assess(
                logic,
                scopes = listOf(
                    EffectiveScope(listOf("io.github.zeuspizza.yoriwake.gradle.fixtures.*"), emptyList()),
                    EffectiveScope(listOf("io.github.zeuspizza.yoriwake.*"), emptyList()),
                ),
            ).provable
        )
    }

    @Test
    fun `a constants-only fixture in the test output is not exempt from forcing`() {
        // A changed test class need not force only if JUnit discovers it. A constants-only fixture
        // in src/test/java is never discovered, loaded or covered, but is inlined into its readers.
        val verdict = assess(constant)

        assertFalse(verdict.provable)
        assertTrue(verdict.reason!!.contains("compile-time constant"))
    }

    private fun inTestOutput(
        prefix: String,
        compiled: AbsenceEvidence.CompiledClasses = this.compiled,
        inlinesAccountedFor: Boolean = false,
        testOutput: AbsenceEvidence.TestOutput = AbsenceEvidence.TestOutput { it == prefix },
    ) = AbsenceEvidence.assess(
        listOf(prefix), listOf(EffectiveScope(emptyList(), emptyList())), compiled, namedNowhere,
        inlinesAccountedFor, testOutput,
    ).getValue(prefix)

    private val testWithPrivateConstant = "io.github.zeuspizza.yoriwake.gradle.fixtures.TestClassWithPrivateConstant"

    @Test
    fun `a test class of this task whose constants are private is provable`() {
        assertTrue(inTestOutput(testWithPrivateConstant).provable)
        assertFalse(inTestOutput(testWithPrivateConstant, testOutput = nothingInTestOutput).provable, "its tests are not this run's")
    }

    @Test
    fun `a test class whose constant another class could hold is not provable`() {
        for (shape in listOf("TestClassWithSharedConstant", "TestClassWithCachedConstant")) {
            val verdict = inTestOutput("io.github.zeuspizza.yoriwake.gradle.fixtures.$shape")

            assertFalse(verdict.provable, shape)
            assertTrue(verdict.reason!!.contains("compile-time constant"), shape)
        }
    }

    @Test
    fun `a test-output helper with a private constant and no test is not provable`() {
        // Nothing discovers it, so nothing of its own runs in its place.
        val helper = "io.github.zeuspizza.yoriwake.gradle.fixtures.HasReturnedPrivateConstant"
        val verdict = inTestOutput(helper)

        assertFalse(verdict.provable)
        assertTrue(verdict.reason!!.contains("compile-time constant"))
    }

    @Test
    fun `a class beside or nested in a test class keeps the constant refusal, even judged by its own name`() {
        val nested = "$testWithPrivateConstant\$Inner"
        val both = AbsenceEvidence.CompiledClasses {
            listOf(testWithPrivateConstant to bytesOf(testWithPrivateConstant), nested to bytesOf(testWithPrivateConstant))
        }

        assertFalse(inTestOutput(testWithPrivateConstant, both).provable)
        // A second top-level class of the file is not the class the source is named after.
        val second = AbsenceEvidence.CompiledClasses {
            listOf(testWithPrivateConstant to bytesOf(testWithPrivateConstant), "${testWithPrivateConstant}Second" to bytesOf(testWithPrivateConstant))
        }
        assertFalse(inTestOutput(testWithPrivateConstant, second).provable)
        assertFalse(inTestOutput(nested, { listOf(nested to bytesOf(testWithPrivateConstant)) }).provable)
    }

    @Test
    fun `a Kotlin test class with a private constant is refused, its inlined copies accounted for or not`() {
        val kotlin = "io.github.zeuspizza.yoriwake.gradle.fixtures.KotlinTestWithPrivateConstant"

        assertFalse(inTestOutput(kotlin).provable)
        assertFalse(inTestOutput(kotlin, inlinesAccountedFor = true).provable)
    }

    // A framework acts on a class's annotation without loading it: a Dagger module whose `@Binds`
    // are abstract, or a bean a scan registers from the class file alone.
    @Test
    fun `a class carrying a class-level annotation is not provable by absence`() {
        val verdicts = AbsenceEvidence.unannotated(
            listOf(visible, invisible, logic).associateWith { AbsenceEvidence.Verdict(true, null) },
            compiled,
            nothingInTestOutput,
        )

        assertFalse(verdicts.getValue(visible).provable)
        assertTrue(verdicts.getValue(visible).reason!!.contains("class-level annotation @java.lang.Deprecated"))
        // Class retention: invisible to reflection, not to an annotation processor or a bytecode scan.
        assertFalse(verdicts.getValue(invisible).provable)
        assertTrue(verdicts.getValue(logic).provable)
    }

    @Test
    fun `the caller says whether a class annotated in its class file only is refused, and is asked of no other`() {
        fun judged(prefix: String, testOutput: AbsenceEvidence.TestOutput = nothingInTestOutput, why: (String) -> String?) =
            AbsenceEvidence.unannotated(mapOf(prefix to AbsenceEvidence.Verdict(true, null)), compiled, testOutput) { name, _ -> why(name) }
                .getValue(prefix)

        assertTrue(judged(invisible) { null }.provable)
        val refused = judged(invisible) { "$it was read" }
        assertFalse(refused.provable)
        assertContains(refused.reason!!, "Tagged, kept in the class file only, and $invisible was read")
        assertFalse(judged(visible) { null }.provable)
        assertFalse(judged(invisible, { true }) { null }.provable, "the test JVM asks nobody who loaded a class of the test output")
    }

    // The waiver is for Kotlin alone: the constant gate still refuses with every inlined copy accounted for.
    @Test
    fun `with inlined copies accounted for, a Kotlin class is provable and a Kotlin constant holder is not`() {
        val scopes = listOf(EffectiveScope(listOf("io.github.zeuspizza.yoriwake.gradle.fixtures.*"), emptyList()))
        val ordinary = "io.github.zeuspizza.yoriwake.gradle.fixtures.OrdinaryKotlin"
        val holder = "io.github.zeuspizza.yoriwake.gradle.fixtures.KotlinShapesKt"

        val waived = AbsenceEvidence.assess(listOf(ordinary, holder), scopes, compiled, namedNowhere, inlinesAccountedFor = true)

        assertTrue(waived.getValue(ordinary).provable)
        assertFalse(waived.getValue(holder).provable)
        assertTrue(waived.getValue(holder).reason!!.contains("compile-time constant"))
        assertFalse(AbsenceEvidence.assess(listOf(ordinary), scopes, compiled, namedNowhere).getValue(ordinary).provable)
    }

    @Test
    fun `one annotated class in the file refuses the prefix`() {
        val both = AbsenceEvidence.CompiledClasses {
            listOf(logic to bytesOf(logic), "$logic\$Module" to bytesOf(visible))
        }

        val verdict = AbsenceEvidence.unannotated(mapOf(logic to AbsenceEvidence.Verdict(true, null)), both, nothingInTestOutput)

        assertFalse(verdict.getValue(logic).provable)
    }

    @Test
    fun `classes that cannot be read or found refuse rather than count as unannotated`() {
        val provable = mapOf(logic to AbsenceEvidence.Verdict(true, null))

        assertFalse(AbsenceEvidence.unannotated(provable, { listOf(logic to byteArrayOf(1, 2, 3)) }, nothingInTestOutput).getValue(logic).provable)
        assertFalse(AbsenceEvidence.unannotated(provable, { null }, nothingInTestOutput).getValue(logic).provable)
    }

    @Test
    fun `a refusal already given is kept as it was`() {
        val refused = AbsenceEvidence.Verdict(false, "no compiled class could be found")

        assertEquals(refused, AbsenceEvidence.unannotated(mapOf(visible to refused), compiled, nothingInTestOutput).getValue(visible))
    }

    // Discovery runs a test class whatever the map holds, so its annotations cost nothing; a
    // configuration nested in it runs no test of its own and still refuses.
    @Test
    fun `an annotated test class discovery runs is exempt, and a helper beside it is not`() {
        val testClass = "io.github.zeuspizza.yoriwake.gradle.fixtures.AnnotatedTestClass"
        val provable = mapOf(testClass to AbsenceEvidence.Verdict(true, null))
        val everyPrefix = AbsenceEvidence.TestOutput { true }

        assertTrue(AbsenceEvidence.unannotated(provable, compiled, everyPrefix).getValue(testClass).provable)
        assertFalse(AbsenceEvidence.unannotated(provable, compiled, nothingInTestOutput).getValue(testClass).provable)

        val withHelper = AbsenceEvidence.CompiledClasses {
            listOf(testClass to bytesOf(testClass), "$testClass\$Config" to bytesOf(visible))
        }
        assertFalse(AbsenceEvidence.unannotated(provable, withHelper, everyPrefix).getValue(testClass).provable)
    }

    @Test
    fun `waiving the Kotlin refusal for inlined copies accounted for waives nothing else`() {
        val kotlin = "io.github.zeuspizza.yoriwake.gradle.fixtures.OrdinaryKotlin"
        val inScope = listOf(EffectiveScope(listOf("io.github.zeuspizza.yoriwake.gradle.fixtures.*"), emptyList()))
        val elsewhere = listOf(EffectiveScope(listOf("com.elsewhere.*"), emptyList()))
        fun waived(prefix: String, scopes: List<EffectiveScope> = inScope) =
            AbsenceEvidence.assess(listOf(prefix), scopes, compiled, namedNowhere, inlinesAccountedFor = true)
                .getValue(prefix)

        assertFalse(assess(kotlin).provable, "a Kotlin class is refused unless its inlined copies are accounted for")
        assertTrue(waived(kotlin).provable)
        assertFalse(waived(kotlin, elsewhere).provable, "a class outside the scope had no probe to fire")
        assertFalse(waived(constant).provable, "a constant is copied into consumers whatever the inliners say")
    }

    @Test
    fun `patterns with slashes match the classes JaCoCo's agent matches`() {
        val fixtures = "io.github.zeuspizza.yoriwake.gradle.fixtures"
        fun scope(includes: List<String>, vararg excludes: String) = listOf(EffectiveScope(includes, excludes.toList()))
        for (pattern in listOf("$fixtures.*", "$fixtures.**").flatMap { listOf(it, it.replace('.', '/')) } + "io/github.zeuspizza/**") {
            assertTrue(assess(logic, scopes = scope(listOf(pattern))).provable, pattern)
            assertTrue(assess(logic, scopes = scope(listOf("com.elsewhere.*", pattern))).provable, pattern)
            val excluded = assess(logic, scopes = scope(emptyList(), "com.elsewhere.*", pattern))
            assertFalse(excluded.provable, pattern)
            assertContains(excluded.reason!!, "excluded from instrumentation")
        }
        // A wildcard before the name, as builds exclude one class in any package.
        assertFalse(assess(logic, scopes = scope(listOf("io/**"), "**/HasLog*")).provable)
        assertFalse(assess(logic, scopes = scope(listOf("com/elsewhere/**"))).provable)
        assertFalse(assess(logic, scopes = scope(listOf("io/github/zeuspizza/yoriwake/gradle/fixtures"))).provable)
    }

    @Test
    fun `a nested class is matched by its binary name, with slashes too`() {
        val nested = "$logic\$Nested"
        val file = AbsenceEvidence.CompiledClasses { listOf(logic to bytesOf(logic), nested to bytesOf(logic)) }
        fun provable(include: String, vararg excludes: String) =
            assess(logic, scopes = listOf(EffectiveScope(listOf(include), excludes.toList())), compiled = file).provable

        assertTrue(provable("io/github/**"))
        assertFalse(provable("io/github/**", "**/HasLogic$*"))
        assertFalse(provable(logic.replace('.', '/')))
    }
}
