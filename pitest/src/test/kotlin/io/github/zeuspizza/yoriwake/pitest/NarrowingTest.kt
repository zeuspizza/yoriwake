package io.github.zeuspizza.yoriwake.pitest

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.pitest.mutationtest.config.ReportOptions
import org.pitest.util.Glob
import java.io.File
import java.util.Properties
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * What an answer makes of PIT's options. The one unforgivable result is a test left out that could kill
 * a mutant, so every answer that cannot rule that out must leave the options alone.
 */
class NarrowingTest {

    private fun test(className: String?, id: String = "[engine:junit-jupiter]/[class:$className]/[method:t()]") =
        """{ "id": "$id", "className": ${className?.let { "\"$it\"" }}, "verdict": "reaches-change", "rules": "" }"""

    private fun answer(
        tests: List<String> = listOf(test("a.FooTest")),
        mutable: String = """"mutableClasses": ["a.Foo", "a.Foo${'$'}Part"],""",
        narrowings: String = """"narrowings": [], "mainOutputs": ["/module/classes"],""",
        version: Int = 1, selectable: Boolean = true, fullRun: Boolean = false, truncated: Boolean = false,
        notInMap: String = "", changedTests: String = "", partly: String = "", alsoRuns: String = "\"tags\": [], \"tagScanIncomplete\": null",
    ) = """
        { "version": $version, "base": "abc", "selectable": $selectable, "fullRun": $fullRun, "reason": "because",
          ${if (fullRun) "" else "\"tests\": [${tests.joinToString()}],"} "truncated": $truncated, $mutable $narrowings
          "alsoRuns": { "notInMapClasses": [$notInMap], "changedTestClasses": [$changedTests], "partlyRecordedClasses": [$partly], $alsoRuns } }
    """.trimIndent()

    private fun options(targetTests: String? = "a.*", fails: Boolean = true) = ReportOptions().apply {
        targetClasses = listOf("a.*")
        codePaths = listOf("/module/classes")
        targetTests?.let { setTargetTests(Glob.toGlobPredicates(listOf(it))) }
        setFailWhenNoMutations(fails)
    }

    private fun ReportOptions.narrowedBy(json: String) = Narrowing.apply(Answer.parse(json), this)

    private fun ReportOptions.runs(name: String) = targetTestsFilter.test(name)

    @Test
    fun `the changed classes are mutated and covered by the tests that can reach them, nested ones through their class`() {
        val options = options()

        val said = options.narrowedBy(
            answer(
                listOf(test("a.FooTest"), test("a.OuterTest${'$'}Inner", "[engine:x]/[method:t()]"), test("a.MemberTest", "[engine:junit-platform-suite]/[suite:a.AllSuite]/[engine:junit-jupiter]/[class:a.MemberTest]/[method:t()]")),
                notInMap = "\"a.NewTest\"", changedTests = "\"a.EditedTest\"", partly = "\"a.MixedTest\"",
            ),
        )

        assertEquals(listOf("a.Foo", "a.Foo${'$'}Part"), options.targetClasses.toList())
        for (name in listOf("FooTest", "OuterTest", "OuterTest${'$'}Inner", "OuterTest${'$'}Other", "MemberTest", "AllSuite", "NewTest", "EditedTest", "MixedTest")) {
            assertTrue(options.runs("a.$name"), name)
        }
        assertFalse(options.runs("a.BarTest"))
        assertFalse(options.runs("a.FooTestHelper"))
        assertTrue(options.shouldFailWhenNoMutations())
        assertContains(said, "PIT mutates 2 classes the change since abc touches (a.Foo, a.Foo${'$'}Part)")
    }

    @Test
    fun `it never adds to what the build configures`() {
        val named = options("a.Foo*").apply { setExcludedClasses(listOf("*${'$'}Part")) }
        named.narrowedBy(answer(listOf(test("a.FooTest"), test("a.BarTest"))))
        assertEquals(listOf("a.Foo"), named.targetClasses.toList())
        assertTrue(named.runs("a.FooTest"))
        assertFalse(named.runs("a.BarTest"))

        // Without targetTests PIT takes the target classes for the tests too: the build's, not the narrowed ones.
        val defaulted = options(targetTests = null)
        defaulted.narrowedBy(answer())
        assertTrue(defaulted.runs("a.FooTest"))

        val excluded = options().apply { setExcludedTestClasses(Glob.toGlobPredicates(listOf("a.Foo*"))) }
        excluded.narrowedBy(answer())
        assertFalse(excluded.runs("a.FooTest"))
    }

    @Test
    fun `a change to no class PIT mutates mutates nothing and passes`() {
        val options = options()

        val said = options.narrowedBy(answer(mutable = "\"mutableClasses\": [\"b.Other\"],"))

        assertTrue(options.targetClasses.isEmpty())
        assertFalse(options.targetClassesFilter.test("a.Foo"))
        assertFalse(options.shouldFailWhenNoMutations())
        assertContains(said, "failWhenNoMutations is off for this run")
    }

    private fun assertUntouched(reason: String, json: String, options: ReportOptions = options()) {
        val said = options.narrowedBy(json)
        assertContains(said, "PIT runs as configured: ")
        assertContains(said, reason)
        assertEquals(listOf("a.*"), options.targetClasses.toList())
        assertTrue(options.runs("a.BarTest"))
        assertTrue(options.shouldFailWhenNoMutations())
    }

    @Test
    fun `an answer that may leave out a test leaves PIT as configured`() {
        assertUntouched("version 2", answer(version = 2))
        assertUntouched("every test: because", answer(fullRun = true))
        assertUntouched("every test: because", answer(selectable = false))
        assertUntouched("does not list every test", answer(truncated = true))
        assertUntouched("sets optimistic", answer(narrowings = "\"narrowings\": [\"optimistic\"], \"mainOutputs\": [],"))
        assertUntouched("are not of the same version", answer(narrowings = ""))
        assertUntouched("are not of the same version", answer(mutable = ""))
        assertUntouched("the tag yoriwake-always-run", answer(alsoRuns = "\"tags\": [\"yoriwake-always-run\"], \"tagScanIncomplete\": null"))
        assertUntouched("the tag yoriwake-always-run", answer(alsoRuns = "\"tags\": [], \"tagScanIncomplete\": \"too big\""))
        assertUntouched("no class holds", answer(listOf(test(null, "[engine:cucumber]/[feature:a]/[scenario:1]"))))
    }

    @Test
    fun `what the run only judges of files leaves the answer usable`() {
        // A pin by pattern is listed with the tests; a declared file is no class PIT mutates.
        val judged = "\"tags\": [\"yoriwake-depends-on:\"], \"tagScanIncomplete\": null, \"alwaysRunPatterns\": [\"a.Pinned\"], \"scopedDependsOn\": [\"/docker/**{*IT}\"]"

        assertContains(options().narrowedBy(answer(alsoRuns = judged)), "PIT mutates 2 classes")
    }

    @Test
    fun `classes of another module that PIT mutates leave it as configured`() {
        assertUntouched("PIT mutates /other/classes too", answer(), options().apply { codePaths = listOf("/module/classes", "/other/classes") })
        assertUntouched("not told which directories", answer(), options().apply { codePaths = emptyList() })
    }

    @Test
    fun `an answer that is missing or cut short is no answer`(@TempDir dir: File) {
        assertContains(assertNotNull(Answer.read(File(dir, "query.json")).unusable), "the query did not run in this build")
        val cut = File(dir, "cut.json").apply { writeText(answer().dropLast(3)) }
        assertContains(assertNotNull(Answer.read(cut).unusable), "cannot be read")
        val odd = File(dir, "odd.json").apply { writeText(answer(mutable = "\"mutableClasses\": [1],")) }
        assertContains(assertNotNull(Answer.read(odd).unusable), "cannot be read")
    }

    @Test
    fun `the plugin is on by default and says so when nothing was handed over`() {
        val updater = YoriwakeConfigurationUpdater()
        val options = options().apply { setFreeFormProperties(Properties()) }

        updater.updateConfig(null, options)

        assertTrue(updater.provides().isOnByDefault)
        assertEquals(listOf("a.*"), options.targetClasses.toList())
    }

    @Test
    fun `PIT's own configuration is read before the system properties`(@TempDir dir: File) {
        val file = File(dir, "query.json").apply { writeText(answer()) }
        val options = options().apply {
            setFreeFormProperties(Properties().apply { setProperty(Handover.ANSWER, file.path) })
        }

        YoriwakeConfigurationUpdater().updateConfig(null, options)

        assertEquals(2, options.targetClasses.size)
    }
}
