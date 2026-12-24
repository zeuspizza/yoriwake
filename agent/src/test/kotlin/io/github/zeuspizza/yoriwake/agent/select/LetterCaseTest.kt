package io.github.zeuspizza.yoriwake.agent.select

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Locale
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Names compared as the project's file system compares them. The answer is handed in, so that each file
 * system is tried on every machine; only the question itself asks the one the test runs on.
 */
class LetterCaseTest {

    @TempDir
    lateinit var dir: File

    private val told = LetterCase.TOLD_APART
    private val ignored = LetterCase.IGNORED

    @Test
    fun `a directory is asked by a name it holds, and tells nothing without one`() {
        fun directory(name: String, vararg files: String) =
            File(dir, name).apply { mkdirs() }.also { files.forEach { file -> File(it, file).writeText("") } }
        File(dir, "probe").writeText("")
        val expected = if (File(dir, "PROBE").exists()) ignored else told

        assertEquals(expected, LetterCase.of(directory("lower", "settings.gradle")))
        assertEquals(expected, LetterCase.of(directory("digits", "123", "A")))
        assertEquals(told, LetterCase.of(directory("empty")))
        assertEquals(told, LetterCase.of(directory("nameless", "123")))
        assertEquals(told, LetterCase.of(File(dir, "missing")))
        // On one that tells them apart both are there; on one that does not, the second write is the first's file.
        assertEquals(expected, LetterCase.of(directory("both", "Notes.md", "notes.md", "a")))
    }

    @Test
    fun `names are one by Unicode's case, whatever the machine's language, and an archive's entry keeps its own`() {
        val before = Locale.getDefault()
        try {
            for (language in listOf("en", "tr")) {
                Locale.setDefault(Locale.forLanguageTag(language))
                for ((one, other) in listOf(
                    "docs/INFO.md" to "Docs/info.md", "\u00e9.md" to "\u00c9.md", "e\u0301.md" to "\u00c9.md",
                    "stra\u00dfe" to "STRASSE", "\u03bf\u03c2" to "\u039f\u03a3", "\u212a" to "k",
                )) {
                    assertEquals(ignored.fold(one), ignored.fold(other), "$one in $language")
                    assertNotEquals(told.fold(one), told.fold(other), "$one in $language")
                }
            }
        } finally {
            Locale.setDefault(before)
        }
        assertEquals(ignored.fold("libs/A.jar!/x/Y"), ignored.fold("LIBS/a.jar!/x/Y"))
        assertNotEquals(ignored.fold("libs/a.jar!/x/Y"), ignored.fold("libs/a.jar!/x/y"))
        assertNotEquals(ignored.fold("docs/news.md"), ignored.fold("docs/new.md"))
    }

    @Test
    fun `a class asked for takes the changed one's spelling, its nested classes too, and an exact name stays`() {
        val spelled = ignored.spelledAs(listOf("com.acme.Rates", "com.acme.Old", "com.acme.OLD"))
        assertEquals("com.acme.Rates", spelled.apply("com.acme.rates"))
        assertEquals("com.acme.Rates\$Row", spelled.apply("com.acme.RATES\$Row"))
        assertEquals("com.acme.Old", spelled.apply("com.acme.Old"))
        assertEquals("com.acme.OLD\$x", spelled.apply("com.acme.OLD\$x"))
        assertEquals("com.acme.ratesOf", spelled.apply("com.acme.ratesOf"))
        assertEquals("com.acme.RatesKt", spelled.apply("com.acme.ratesKt"), "a Kotlin file's class")
        val dotted = ignored.spelledAs(listOf("dev.jvm.Platform_jvm"))
        assertEquals("dev.jvm.Platform_jvm", dotted.apply("dev.jvm.platform.JVM"), "a Kotlin file with a dotted name")
        assertEquals("dev_jvm.platform.jvm", dotted.apply("dev_jvm.platform.jvm"), "another package")
        assertEquals("com.acme.rates", told.spelledAs(listOf("com.acme.Rates")).apply("com.acme.rates"))
    }

    private fun id(name: String) = "[engine:junit-jupiter]/[class:com.acme.$name]/[method:t()]"

    /** One JVM that ran three tests at 2, 4 and 6; [rows] are what it did at 4, by table. */
    private fun map(vararg rows: Pair<String, String>): MapReader.Result {
        fun write(name: String, vararg lines: String) = File(dir, name).writeText(lines.joinToString("") { "$it\n" })
        val tests = listOf("EarlierTest", "AskingTest", "LaterTest").map(::id)
        write(AgentContract.COVERAGE_FILE, *tests.map { "SUCCESSFUL\t1\tcom.acme.Other\t$it" }.toTypedArray())
        write(AgentContract.POSITIONS_FILE, *tests.mapIndexed { index, test -> "j\t${2 * index + 2}\t$test" }.toTypedArray())
        write(AgentContract.FIRST_TOUCH_FILE)
        write(AgentContract.NAMED_TOUCH_FILE)
        write(AgentContract.RESOURCE_TOUCH_FILE, "j\t0\t${AgentContract.RESOURCE_RECORDED}\t${AgentContract.RESOURCE_RECORDED_SOURCES}")
        write(AgentContract.LISTING_TOUCH_FILE, "j\t0\t${AgentContract.LISTINGS_RECORDED}\t")
        rows.forEach { (table, row) -> File(dir, table).appendText("j\t4\t$row\n") }
        write(AgentContract.MAP_SCHEMA_VERSION_FILE, "${AgentContract.MAP_SCHEMA_VERSION}")
        return MapReader.read(dir)
    }

    /** The tests that run, which the rules must name alike. */
    private fun ran(map: MapReader.Result, change: ChangeSet): List<String> {
        val decision = Selector.decide(map, change, emptyList())
        assertFalse(decision.isFullRun, decision.fullRunReason())
        val ran = map.entries().map { it.testId() }.filter(decision::includes)
        val rules = Selector.rules(map, change, true)
        assertEquals(ran, map.entries().map { it.testId() }.filter { rules.rulesFor(it, Verdict.SHARES_JVM_WITH_CHANGE).isNotEmpty() })
        return ran
    }

    private fun changed(vararg classes: String) = ChangeSet.of(classes.toList(), emptyList()).withAccountedFor(true)

    @Test
    fun `a file asked for in vain and added in another letter case runs the tests from there on, where the file system ignores case`() {
        fun read(path: String) = AgentContract.RESOURCE_TOUCH_FILE to "${AgentContract.RESOURCE_READ}\t$path"
        fun listed(path: String) = AgentContract.LISTING_TOUCH_FILE to "${AgentContract.LISTING_DIRECTORY}\t$path"
        val fromThere = listOf(id("AskingTest"), id("LaterTest"))
        val cases = listOf(
            read("docs/NEWS.md") to changed().withIgnoredPaths(listOf("docs/news.md")),
            read("DOCS") to changed().withIgnoredPaths(listOf("docs/news.md")),
            read("docs/news.md") to changed().withIgnoredPaths(listOf("Docs/News.md")),
            read("build/Fixture/stamp.txt") to changed().withMovedFiles(listOf("build/fixture/stamp.txt")),
            read("build/Libs/a.jar!/x") to changed().withMovedFiles(listOf("build/libs/a.jar")),
            listed("SRC/test") to changed().withMovedFiles(listOf("./", "src/", "src/test/")),
            (AgentContract.LISTING_TOUCH_FILE to "${AgentContract.LISTING_ARCHIVE}\tBuild/Tests.jar") to changed().withMovedFiles(listOf("./", "build/tests.jar!/")),
            (AgentContract.FIRST_TOUCH_FILE to "com.acme.newtest") to
                changed("com.acme.NewTest").withOwnTestClasses(listOf("com.acme.NewTest")),
            (AgentContract.FIRST_TOUCH_FILE to "com.acme.new.JVM") to
                changed("com.acme.New_jvm").withOwnTestClasses(listOf("com.acme.New_jvm")),
        )
        for ((row, change) in cases) {
            assertEquals(fromThere, ran(map(row), change.withLetterCase(ignored)), "$row")
            assertEquals(emptyList(), ran(map(row), change.withLetterCase(told)), "$row, two files")
            assertEquals(emptyList(), ran(map(row), change), "$row, not said")
        }
        // A name asked for as a resource counts in any letter case, and here in any form the file system takes for it.
        fun asked(name: String) = map(AgentContract.LISTING_TOUCH_FILE to "${AgentContract.LISTING_NAME}\tacme/$name")
        val added = changed().withMovedFiles(listOf("/\u00c9tat.class"))
        for (letterCase in LetterCase.entries) assertEquals(fromThere, ran(asked("\u00e9tat.class"), added.withLetterCase(letterCase)), "$letterCase")
        assertEquals(fromThere, ran(asked("e\u0301tat.class"), added.withLetterCase(ignored)))
        // Another entry of the archive, by letter case alone, is another entry on any file system.
        val entry = map(read("build/libs/a.jar!/X"))
        assertEquals(emptyList(), ran(entry, changed().withMovedFiles(listOf("build/libs/a.jar!/x")).withLetterCase(ignored)))
    }

    @Test
    fun `a class asked for under another letter case is not proven untested, nor dated by that touch`() {
        fun decide(asked: String, letterCase: LetterCase): Selector.Decision {
            val map = map(AgentContract.FIRST_TOUCH_FILE to asked).let {
                File(dir, AgentContract.LOADED_FILE).writeText("com.acme.Other\n")
                File(dir, AgentContract.LOADED_PROVENANCE_FILE).writeText("full\n")
                File(dir, AgentContract.LOADED_SCOPE_FILE).writeText("com.acme\n")
                MapReader.read(dir)
            }
            val change = changed("com.acme.New").withAbsenceProvable(listOf("com.acme.New")).withLetterCase(letterCase)
            assertEquals(
                Selector.decide(map, change, emptyList()).isFullRun,
                Selector.rules(map, change, true).forcingKinds() != AgentContract.RULE_NONE,
            )
            return Selector.decide(map, change, emptyList())
        }
        assertTrue(decide("com.acme.new", ignored).isFullRun)
        assertEquals(AbsenceCheck.LOADED_OR_READ, decide("com.acme.new", ignored).uncovered()["com.acme.New"], "the check named")
        assertEquals(0, decide("com.acme.new", told).selectedCount())
        assertEquals(0, decide("com.acme.newer", ignored).selectedCount())
    }

    @Test
    fun `startup coverage no touch names exactly forces, under another letter case too`() {
        map(AgentContract.FIRST_TOUCH_FILE to "com.acme.startup")
        File(dir, AgentContract.COVERAGE_FILE).appendText("NONE\t0\tcom.acme.Startup\t${AgentContract.UNATTRIBUTED_RECORD_ID}\n")
        // Another JVM, without which the windows would select every test and so run them all too.
        File(dir, AgentContract.COVERAGE_FILE).appendText("SUCCESSFUL\t1\tcom.acme.Other\t${id("ElsewhereTest")}\n")
        File(dir, AgentContract.POSITIONS_FILE).appendText("k\t2\t${id("ElsewhereTest")}\n")
        val map = MapReader.read(dir)
        for (letterCase in LetterCase.entries) {
            val change = changed("com.acme.Startup").withLetterCase(letterCase)
            assertTrue(Selector.decide(map, change, emptyList()).isFullRun, "$letterCase")
            assertContains(Selector.rules(map, change, true).forcingKinds(), "startup", message = "$letterCase")
        }
    }

    @Test
    fun `a class changed in its lines alone and asked for in another letter case runs the tests from there on`() {
        map(AgentContract.FIRST_TOUCH_FILE to "com.acme.rates")
        File(dir, AgentContract.DEBUG_TOUCH_FILE).writeText(
            "${AgentContract.DEBUG_TOUCH_STAMP}\tabc\tdef\nj\t0\t${AgentContract.DEBUG_RECORDED}\nj\t4\tcom.acme.rates\n",
        )
        val change = changed().withLinesOnly(listOf("com.acme.Rates"))
        assertEquals(listOf(id("AskingTest"), id("LaterTest")), ran(MapReader.read(dir), change.withLetterCase(ignored)))
        assertEquals(emptyList(), ran(MapReader.read(dir), change.withLetterCase(told)))
    }

    @Test
    fun `the change set file says that the file system ignores case`() {
        map(AgentContract.RESOURCE_TOUCH_FILE to "${AgentContract.RESOURCE_READ}\tdocs/NEWS.md")
        fun selected(ignoresCase: String?): Int {
            val file = File(dir, "change-set").apply {
                writeText(
                    listOfNotNull(
                        "${AgentContract.CHANGED_CLASSES_PROPERTY}=", "${AgentContract.IGNORED_PATHS_PROPERTY}=docs/news.md\\t**/*.md",
                        ignoresCase?.let { "${AgentContract.IGNORES_CASE_PROPERTY}=$it" }, AgentContract.CHANGE_SET_END,
                    ).joinToString("") { "$it\n" },
                )
            }
            val set = mapOf(AgentContract.CHANGE_SET_FILE_PROPERTY to file.path, AgentContract.ACCOUNTED_PROPERTY to "true", AgentContract.SELECT_PROPERTY to "true")
            return FilterRule.decisionFrom(FilterRule.resolveInputs { set[it] }, dir).selectedCount()
        }
        assertEquals(2, selected("true"))
        assertEquals(0, selected(null))
        assertContains(FilterRule.INPUTS.toList(), AgentContract.IGNORES_CASE_PROPERTY, "a recorded decision is made again without it")
    }
}
