package io.github.zeuspizza.yoriwake.agent.select

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.ThrowingSupplier
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.util.function.UnaryOperator
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The query's answer must list every map-known test a selecting run includes, with the row the run
 * records for it: a test it leaves out of the list is one an agent would not run.
 */
class QueryAnswerTest {

    @TempDir
    lateinit var dir: File

    private fun jupiter(cls: String, method: String) = "[engine:junit-jupiter]/[class:$cls]/[method:$method()]"

    private val alpha = jupiter("com.acme.AlphaTest", "alpha")
    private val beta = jupiter("com.acme.BetaTest", "beta")
    private val template = "[engine:junit-jupiter]/[class:com.acme.ParamTest]/[test-template:cases(int)]"
    private val kotest = "[engine:kotest]/[spec:com.acme.KoSpec]/[test:works]"

    private fun answer(vararg properties: Pair<String, String>, ids: List<String>, lines: List<String>): QueryAnswer {
        File(dir, "coverage.tsv").writeText(lines.joinToString("\n", postfix = "\n"))
        writeSoloOrder(dir)
        File(dir, "schema-version").writeText("${AgentContract.MAP_SCHEMA_VERSION}\n")
        val values = mapOf(*properties)
        @Suppress("UNCHECKED_CAST")
        val lookup = UnaryOperator<String?> { values[it!!] } as UnaryOperator<String>
        val decision = FilterRule.decisionFrom(lookup, dir, null)
        return QueryAnswer.of(lookup, decision, ids).also { all ->
            // Asked in one pass, whether any test runs has the answer that judging each one gives.
            val none = QueryAnswer.runsOne(lookup, decision, MapReader.read(dir, null).entries().map { it.testId() }) == null
            val judged = QueryAnswer.of(lookup, decision, MapReader.read(dir, null).entries().map { it.testId() })
            assertEquals(!judged.fullRun && judged.known > 0 && judged.tests.isEmpty(), none, "${judged.tests.map { it.id }}")
        }
    }

    private val records = listOf(
        "SUCCESSFUL\t1000000\tcom.acme.Alpha\t$alpha",
        "SUCCESSFUL\t1000000\tcom.acme.Beta\t$beta",
    )

    /** A build asks this of every test task before it runs; judged one against all, some hundred thousand tests took an hour. */
    @Test
    fun `whether a change runs any test of a large map is told at once`() {
        val ids = (1..200_000).map { jupiter("com.acme.Test${it / 100}", "case$it") }
        File(dir, "coverage.tsv").writeText(ids.joinToString("") { "SUCCESSFUL\t0\tcom.acme.Alpha\t$it\n" })
        writeSoloOrder(dir)
        File(dir, "schema-version").writeText("${AgentContract.MAP_SCHEMA_VERSION}\n")
        fun runsOne(vararg properties: Pair<String, String>): String? {
            val values = mapOf(*properties, AgentContract.ACCOUNTED_PROPERTY to "true")
            @Suppress("UNCHECKED_CAST")
            val lookup = UnaryOperator<String?> { values[it!!] } as UnaryOperator<String>
            val decision = FilterRule.decisionFrom(lookup, dir, null)
            return assertTimeoutPreemptively(Duration.ofSeconds(20), ThrowingSupplier { QueryAnswer.runsOne(lookup, decision, ids) })
        }
        assertNull(runsOne(AgentContract.CHANGED_CLASSES_PROPERTY to ""))
        assertEquals("the change selects 200000 test(s) of the map", runsOne(AgentContract.CHANGED_CLASSES_PROPERTY to "com.acme.Alpha"))
    }

    @Test
    fun `a narrowed run lists the tests reaching the change with their rules`() {
        val answer = answer(AgentContract.CHANGED_CLASSES_PROPERTY to "com.acme.Alpha", ids = listOf(alpha, beta), lines = records)

        assertFalse(answer.fullRun)
        assertEquals(listOf(alpha), answer.tests.map { it.id })
        assertEquals(Verdict.REACHES_CHANGE, answer.tests.single().verdict)
        assertEquals("com.acme.AlphaTest", answer.tests.single().className)
        assertTrue("reaches-change" in answer.tests.single().rules, answer.tests.single().rules)
        assertEquals(2, answer.known)
        assertEquals(setOf("com.acme.AlphaTest", "com.acme.BetaTest"), answer.knownClasses)
    }

    @Test
    fun `a daemon refusal is a full run that lists no test`() {
        val answer = answer(
            AgentContract.REFUSED_PROPERTY to "in-JVM parallel execution is enabled",
            AgentContract.REFUSED_KIND_PROPERTY to "in-jvm-parallelism",
            ids = listOf(alpha, beta), lines = records,
        )

        assertTrue(answer.fullRun)
        assertEquals("in-jvm-parallelism", answer.refusalKind)
        assertTrue(answer.tests.isEmpty())
    }

    @Test
    fun `an unmappable path is a full run`() {
        val answer = answer(
            AgentContract.CHANGED_CLASSES_PROPERTY to "",
            AgentContract.UNMAPPABLE_PATHS_PROPERTY to "build.gradle.kts",
            ids = listOf(alpha, beta), lines = records,
        )

        assertTrue(answer.fullRun)
        assertEquals(Selector.Decision.FullRunKind.UNMAPPABLE_PATHS.token(), answer.fullRunKind)
        assertNull(answer.refusalKind)
    }

    @Test
    fun `a pattern pin keeps a test nothing else selects`() {
        val answer = answer(
            AgentContract.CHANGED_CLASSES_PROPERTY to "com.acme.Alpha",
            AgentContract.ALWAYS_RUN_PROPERTY to "com.acme.BetaTest",
            ids = listOf(alpha, beta), lines = records,
        )

        val pinned = answer.tests.single { it.id == beta }
        assertEquals(Verdict.ALWAYS_RUN, pinned.verdict)
        assertTrue("always-run" in pinned.rules, pinned.rules)
    }

    @Test
    fun `a pin names a test by its class and method, a nested class by dots`() {
        val nested = "[engine:junit-jupiter]/[class:com.acme.OuterTest]/[nested-class:Inner]/[method:inner()]"
        val answer = answer(
            AgentContract.CHANGED_CLASSES_PROPERTY to "com.acme.Alpha",
            AgentContract.ALWAYS_RUN_PROPERTY to "com.acme.BetaTest.beta,com.acme.OuterTest.Inner.inner",
            ids = listOf(alpha, beta, nested), lines = records,
        )

        assertEquals(Verdict.ALWAYS_RUN, answer.tests.single { it.id == beta }.verdict)
        assertEquals(Verdict.ALWAYS_RUN, answer.tests.single { it.id == nested }.verdict)
    }

    @Test
    fun `a pin naming a vintage suite's class keeps the tests it holds, as the run does`() {
        val inSuite = "[engine:junit-vintage]/[runner:com.acme.Outer\$AllTests]/[test:Sub]/[test:runs(com.acme.MemberTest)]"
        for (pin in listOf("com.acme.Outer\$AllTests", "com.acme.Outer.AllTests")) {
            val answer = answer(
                AgentContract.CHANGED_CLASSES_PROPERTY to "com.acme.Alpha", AgentContract.ALWAYS_RUN_PROPERTY to pin,
                ids = listOf(alpha, inSuite), lines = records + "SUCCESSFUL\t1000000\tcom.acme.Member\t$inSuite",
            )

            assertEquals(Verdict.ALWAYS_RUN, answer.tests.single { it.id == inSuite }.verdict)
        }
    }

    @Test
    fun `a pin names a vintage test by its class and method, in a suite too`() {
        val vintage = "[engine:junit-vintage]/[runner:com.acme.OldTest]/[test:works(com.acme.OldTest)]"
        val inSuite = "[engine:junit-vintage]/[runner:com.acme.AllTests]/[test:com.acme.MemberTest]/[test:runs(com.acme.MemberTest)]"
        val parameterized = "[engine:junit-vintage]/[runner:com.acme.CasesTest]/[test:%5B0%5D]/[test:checks%5B0%5D(com.acme.CasesTest)]"
        val answer = answer(
            AgentContract.CHANGED_CLASSES_PROPERTY to "com.acme.Alpha",
            AgentContract.ALWAYS_RUN_PROPERTY to "com.acme.OldTest.works,com.acme.MemberTest.runs,com.acme.CasesTest.checks",
            ids = listOf(alpha, vintage, inSuite, parameterized),
            lines = records + "SUCCESSFUL\t1000000\tcom.acme.Old\t$vintage" + "SUCCESSFUL\t1000000\tcom.acme.Member\t$inSuite" +
                "SUCCESSFUL\t1000000\tcom.acme.Cases\t$parameterized",
        )

        assertEquals(Verdict.ALWAYS_RUN, answer.tests.single { it.id == vintage }.verdict)
        assertEquals(Verdict.ALWAYS_RUN, answer.tests.single { it.id == inSuite }.verdict)
        assertEquals(Verdict.ALWAYS_RUN, answer.tests.single { it.id == parameterized }.verdict)
    }

    @Test
    fun `a pin names a vintage test inside a Platform Suite by its class and method`() {
        val member = "[engine:junit-platform-suite]/[suite:com.acme.PlatformSuite]/[engine:junit-vintage]/" +
            "[runner:com.acme.AllTests]/[test:com.acme.MemberTest]/[test:runs(com.acme.MemberTest)]"
        val answer = answer(
            AgentContract.CHANGED_CLASSES_PROPERTY to "com.acme.Alpha",
            AgentContract.ALWAYS_RUN_PROPERTY to "com.acme.MemberTest.runs",
            ids = listOf(alpha, member),
            lines = records + "SUCCESSFUL\t1000000\tcom.acme.Member\t$member",
        )

        assertEquals(Verdict.ALWAYS_RUN, answer.tests.single { it.id == member }.verdict)
    }

    @Test
    fun `a pin naming a suite keeps the tests it holds, those of a suite inside it included`() {
        val platform = "[engine:junit-platform-suite]/[suite:com.acme.Outer\$AllTests]/[engine:junit-platform-suite]/" +
            "[suite:com.acme.InnerSuite]/[engine:junit-jupiter]/[class:com.acme.MemberTest]/[method:runs()]"
        val vintage = "[engine:junit-vintage]/[runner:com.acme.Outer\$AllTests]/[test:com.acme.InnerSuite]/" +
            "[test:com.acme.MemberTest]/[test:runs(com.acme.MemberTest)]"
        val listedTwice = vintage.replace("InnerSuite]", "InnerSuite%5B1%5D]")
        for (member in listOf(platform, vintage, listedTwice)) {
            fun kept(pin: String) = answer(
                AgentContract.CHANGED_CLASSES_PROPERTY to "com.acme.Alpha", AgentContract.ALWAYS_RUN_PROPERTY to pin,
                ids = listOf(alpha, member), lines = records + "SUCCESSFUL\t1000000\tcom.acme.Member\t$member",
            ).tests.filter { it.verdict == Verdict.ALWAYS_RUN }.map { it.id }

            for (pin in listOf("com.acme.Outer\$AllTests", "com.acme.Outer.AllTests", "*InnerSuite")) {
                assertEquals(listOf(member), kept(pin), pin)
            }
            assertEquals(emptyList(), kept("com.acme.OtherSuite"))
        }
    }

    @Test
    fun `a pin that matches only the text a vintage container is given keeps nothing, as in the run`() {
        val inText = "[engine:junit-vintage]/[runner:com.acme.AllTests]/[test:checkout tests]/[test:runs(com.acme.MemberTest)]"
        val answer = answer(
            AgentContract.CHANGED_CLASSES_PROPERTY to "com.acme.Alpha", AgentContract.ALWAYS_RUN_PROPERTY to "*checkout*",
            ids = listOf(alpha, inText), lines = records + "SUCCESSFUL\t1000000\tcom.acme.Member\t$inText",
        )

        assertEquals(emptyList(), answer.tests.filter { it.id == inText })
    }

    @Test
    fun `a Kotest test always runs`() {
        val answer = answer(
            AgentContract.CHANGED_CLASSES_PROPERTY to "com.acme.Alpha",
            ids = listOf(alpha, kotest),
            lines = records + "SUCCESSFUL\t1000000\tcom.acme.Other\t$kotest",
        )

        assertEquals(Verdict.ENGINE_RUNS_EVERYTHING, answer.tests.single { it.id == kotest }.verdict)
    }

    @Test
    fun `recorded invocations are listed once, as the template the filter decides`() {
        val invocations = (1..3).map { "$template/[test-template-invocation:#$it]" }
        val answer = answer(
            AgentContract.CHANGED_CLASSES_PROPERTY to "com.acme.Param",
            ids = invocations + alpha,
            lines = records + invocations.map { "SUCCESSFUL\t1000000\tcom.acme.Param\t$it" },
        )

        assertEquals(listOf(template), answer.tests.map { it.id })
        assertEquals(Verdict.REACHES_CHANGE, answer.tests.single().verdict)
        assertEquals(2, answer.known)
    }

    @Test
    fun `a nested class is named by its binary name`() {
        val nested = "[engine:junit-jupiter]/[class:com.acme.OuterTest]/[nested-class:Inner]/[method:works()]"

        assertEquals("com.acme.OuterTest\$Inner", QueryAnswer.classOf(nested))
        assertEquals("Inner.works", FilterRule.nameOf(nested))
    }

    @Test
    fun `an inherited nested class is named under the class that runs it`() {
        val inherited = "[engine:junit-jupiter]/[class:com.acme.PgTest]/[fq-nested-class:com.acme.Shared\$Contract\$Save]"

        assertEquals("com.acme.PgTest\$Save", QueryAnswer.classOf("$inherited/[method:works()]"))
        assertEquals("com.acme.PgTest\$Save\$Deep", QueryAnswer.classOf("$inherited/[nested-class:Deep]/[method:works()]"))
        assertEquals("com.acme.PgTest\$Save.works", QueryAnswer.ranAs("$inherited/[method:works()]"))
        assertEquals("Save.works", QueryAnswer.inheritedNameOf("$inherited/[method:works()]"))
        assertEquals(null, QueryAnswer.inheritedNameOf(alpha))
    }

    @Test
    fun `a pin of an inherited nested class reaches its test, and the class that runs it is known`() {
        val inherited = "[engine:junit-jupiter]/[class:com.acme.PgTest]/[fq-nested-class:com.acme.Contract\$Save]/[method:works()]"
        for (pin in listOf("com.acme.PgTest\$Save", "Save.works")) {
            val answer = answer(
                AgentContract.CHANGED_CLASSES_PROPERTY to "com.acme.Alpha", AgentContract.ALWAYS_RUN_PROPERTY to pin,
                ids = listOf(alpha, beta, inherited), lines = records,
            )
            assertEquals(Verdict.ALWAYS_RUN, answer.tests.single { it.id == inherited }.verdict, pin)
            assertTrue(answer.knownClasses.containsAll(listOf("com.acme.PgTest", "com.acme.PgTest\$Save")), "${answer.knownClasses}")
        }
    }

    /** The run's filter reads the declaring class from the test's source, and from its containers'. */
    @Test
    fun `a pin of the class that declares an inherited nested class reaches its test`() {
        val save = "[engine:junit-jupiter]/[class:com.acme.PgTest]/[fq-nested-class:com.acme.Contract\$Save]"
        val works = "$save/[method:works()]"
        val deep = "$save/[nested-class:Deep]/[method:sinks()]"
        val other = "$save/[fq-nested-class:com.acme.Shared\$Far]/[method:drifts()]"
        fun pinned(pin: String) = pinned(pin, works, deep, other)

        for (pin in listOf("com.acme.Contract", "com.acme.Contract\$Save", "com.acme.Contract.Save")) {
            assertEquals(setOf(works, deep, other), pinned(pin), pin)
        }
        assertEquals(setOf(works), pinned("com.acme.Contract.Save.works"))
        assertEquals(setOf(deep), pinned("com.acme.Contract\$Save\$Deep"))
        assertEquals(setOf(other), pinned("com.acme.Shared"))
        assertEquals(emptySet(), pinned("com.acme.Contra"))
        // Before 5.14.5 the id says nothing of the declaring class, so the query cannot know of it.
        assertEquals(emptySet(), pinned("com.acme.Contract", "[engine:junit-jupiter]/[class:com.acme.PgTest]/[nested-class:Save]/[method:works()]"))
    }

    /** The tests of [ids] the answer lists as pinned by [pin]. */
    private fun pinned(pin: String, vararg ids: String): Set<String> = answer(
        AgentContract.CHANGED_CLASSES_PROPERTY to "com.acme.Alpha", AgentContract.ALWAYS_RUN_PROPERTY to pin,
        ids = listOf(alpha, beta, *ids), lines = records,
    ).tests.filter { it.verdict == Verdict.ALWAYS_RUN }.map { it.id }.toSet()

    @Test
    fun `a pin by binary name reaches the tests of every class nested in it, and one of a method an inherited one`() {
        val outer = "[engine:junit-jupiter]/[class:com.acme.OuterTest]"
        val deep = "$outer/[nested-class:Inner]/[nested-class:Deep]/[method:sinks()]"
        val save = "$outer/[nested-class:Inner]/[fq-nested-class:com.acme.Contract\$Save]/[method:com.other.Base%23works()]"

        assertEquals(setOf(deep, save), pinned("com.acme.OuterTest\$Inner", deep, save))
        assertEquals(setOf(save), pinned("com.acme.Contract.Save.works", deep, save))
        assertEquals(setOf(save), pinned("com.acme.OuterTest\$Inner\$Save.works", deep, save))
        // Kotlin lets a method's own name hold the sign.
        val named = "$outer/[method:closes #12()]"
        assertEquals(setOf(named), pinned("com.acme.OuterTest.closes #12", deep, save, named))
    }

    @Test
    fun `a pin reaches the tests of a class template by the class that declares it, and not by the one around it`() {
        val save = "[engine:junit-jupiter]/[class:com.acme.PgTest]/[fq-nested-class:com.acme.Contract\$Save]"
        val deep = "$save/[nested-class-template:Deep]/[method:sinks()]"
        val template = "[engine:junit-jupiter]/[class:com.acme.PgTest]/[fq-nested-class-template:com.acme.Contract\$All]/[method:works()]"

        assertEquals(setOf(deep), pinned("com.acme.Contract.Save.Deep.sinks", deep, template))
        assertEquals(emptySet(), pinned("com.acme.Contract.Save.sinks", deep, template))
        assertEquals(setOf(template), pinned("com.acme.Contract.All", deep, template))
    }

    @Test
    fun `a Spock iteration is lifted to its feature`() {
        val feature = "[engine:spock]/[spec:com.acme.MathSpec]/[feature:\$spock_feature_0_0]"

        assertEquals(feature, QueryAnswer.discoveryLevel("$feature/[iteration:2]"))
        assertEquals(alpha, QueryAnswer.discoveryLevel(alpha))
    }

    @Test
    fun `a percent-encoded value is decoded`() {
        assertEquals("com.acme.T.m", FilterRule.nameOf("[engine:junit-jupiter]/[class:com.acme.T]/[method:m(java.lang.String%5B%5D)]"))
    }
}
