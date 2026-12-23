package io.github.zeuspizza.yoriwake.agent.select

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * What a teardown is the first of its JVM to read or use runs the tests of its class, which came
 * before it: a moved classpath file, a changed jar, an ignored path, a changed class, and the lines
 * of one. The map cannot tell a teardown from what else runs between two tests, or after the last.
 */
class TeardownSelectionTest {

    @TempDir
    lateinit var dir: File

    private fun jupiter(name: String) = "[engine:junit-jupiter]/[class:com.acme.$name]/[method:t()]"

    private fun vintage(runner: String, test: String) = "[engine:junit-vintage]/[runner:com.acme.$runner]/[test:$test]"

    private val earlier = jupiter("EarlierTest")
    private val tornDown = jupiter("TornDownTest")
    private val next = jupiter("NextTest")

    /** Each change a JVM's teardown can be the first to meet, with the table and row that say so. */
    private enum class Met(val table: String, val row: String, val recorded: String, val rule: Rule, val change: (ChangeSet) -> ChangeSet) {
        FILE(
            AgentContract.RESOURCE_TOUCH_FILE, "${AgentContract.RESOURCE_READ}\tbuild/info.properties",
            "${AgentContract.RESOURCE_RECORDED}\t", Rule.SHARES_JVM_MOVED_CLASSPATH_FILE,
            { it.withMovedFiles(listOf("build/info.properties")) },
        ),
        IGNORED_PATH(
            AgentContract.RESOURCE_TOUCH_FILE, "${AgentContract.RESOURCE_READ}\tdocs/guide.md",
            "${AgentContract.RESOURCE_RECORDED}\t", Rule.SHARES_JVM_IGNORED_PATH, { it.withIgnoredPaths(listOf("docs/guide.md")) },
        ),
        JAR(
            AgentContract.JAR_TOUCH_FILE, "dev.lib:lib-json", AgentContract.JARS_RECORDED, Rule.SHARES_JVM_CHANGED_JAR,
            { it.withChangedJars(listOf("dev.lib:lib-json"), emptyList()) },
        ),
        DIRECTORY(
            AgentContract.MISS_TOUCH_FILE, "META-INF/services", AgentContract.JARS_RECORDED, Rule.SHARES_JVM_CHANGED_JAR,
            { it.withChangedJars(emptyList(), listOf("META-INF/services")) },
        ),
        LINES(
            AgentContract.DEBUG_TOUCH_FILE, "com.acme.Rates", AgentContract.DEBUG_RECORDED, Rule.SHARES_JVM_LINES_OBSERVED,
            { it.withLinesOnly(listOf("com.acme.Rates")) },
        ),
        CLASS(AgentContract.FIRST_TOUCH_FILE, "com.acme.Rates", "", Rule.SHARES_JVM_CHANGED_CLASS, { it }),
    }

    /** One JVM, `j`, that ran [tests] (id to outcome) at 2, 4, 6 and on, and first met [met] at [at]. */
    private fun map(
        met: Met, at: Int, tests: List<Pair<String, String>>,
        /** Where the line-only class arrived, and whether the JVM's stack traces were recorded. */
        arrived: Int = 1, recorded: Boolean = true,
    ): MapReader.Result {
        val covering = "com.acme.Other"
        val rows = tests.map { (id, outcome) -> "$outcome\t1\t${if (outcome == "SKIPPED") "" else covering}\t$id" } +
            // The changed class is known to the map by a test of another JVM, so its absence here forces nothing.
            if (met == Met.CLASS) listOf("SUCCESSFUL\t1\tcom.acme.Rates\t${jupiter("KnowsTest")}") else emptyList()
        fun write(name: String, lines: List<String>) = File(dir, name).writeText(lines.joinToString("") { "$it\n" })
        write(AgentContract.COVERAGE_FILE, rows)
        write(
            AgentContract.POSITIONS_FILE,
            tests.mapIndexed { i, (id, _) -> "j\t${2 * i + 2}\t$id" } + if (met == Met.CLASS) listOf("k\t2\t${jupiter("KnowsTest")}") else emptyList(),
        )
        write(AgentContract.NAMED_TOUCH_FILE, emptyList())
        write(AgentContract.FIRST_TOUCH_FILE, if (met == Met.LINES) listOf("j\t$arrived\tcom.acme.Rates") else emptyList())
        write(AgentContract.JAR_TOUCH_FILE, listOf("j\t0\t${AgentContract.JARS_RECORDED}"))
        write(AgentContract.MISS_TOUCH_FILE, listOf("j\t0\t${AgentContract.JARS_RECORDED}"))
        val header = if (met == Met.LINES) listOf("${AgentContract.DEBUG_TOUCH_STAMP}\tabc\tdef") else emptyList()
        write(met.table, header + (if (met.recorded.isEmpty() || !recorded) emptyList() else listOf("j\t0\t${met.recorded}")) + "j\t$at\t${met.row}")
        write(AgentContract.MAP_SCHEMA_VERSION_FILE, listOf("${AgentContract.MAP_SCHEMA_VERSION}"))
        return MapReader.read(dir)
    }

    private fun change(met: Met) = met.change(
        ChangeSet.of(if (met == Met.CLASS) listOf("com.acme.Rates") else emptyList(), emptyList()).withAccountedFor(true),
    )

    /** The tests of JVM `j` that run, checked to be named under [Met.rule] as well. */
    private fun ran(met: Met, at: Int, vararg tests: Pair<String, String>): Set<String> {
        val map = map(met, at, tests.toList())
        val decision = Selector.decide(map, change(met), emptyList())
        assertFalse(decision.isFullRun, "$met: ${decision.fullRunReason()}")
        val ran = tests.map { it.first }.filter { decision.includes(it) }.toSet()
        val rules = Selector.rules(map, change(met), true)
        // A skipped test runs whatever is met, by a rule of its own.
        val passed = tests.filter { it.second == "SUCCESSFUL" }.map { it.first }
        val named = passed.filter { met.rule in rules.rulesFor(it, Verdict.SHARES_JVM_WITH_CHANGE) }.toSet()
        assertEquals(ran intersect passed.toSet(), named, "$met: the rules name other tests")
        return ran
    }

    private fun passed(vararg ids: String) = ids.map { it to "SUCCESSFUL" }.toTypedArray()

    @Test
    fun `what is first met between two classes runs the class before it`() {
        for (met in Met.entries) assertEquals(setOf(tornDown, next), ran(met, 5, *passed(earlier, tornDown, next)), "$met")
    }

    @Test
    fun `what is first met after a skipped test runs the class that ran before it`() {
        for (met in Met.entries) {
            val ran = ran(met, 7, *passed(earlier, tornDown), jupiter("SkippedTest") to "SKIPPED", next to "SUCCESSFUL")
            assertEquals(setOf(tornDown, next), ran - jupiter("SkippedTest"), "$met")
        }
    }

    @Test
    fun `what is first met after the JVM's last test runs the last class`() {
        for (met in Met.entries) assertEquals(setOf(tornDown), ran(met, 5, *passed(earlier, tornDown)), "$met")
    }

    @Test
    fun `what is first met during a test, or before the first, adds no class before it`() {
        for (met in Met.entries) {
            assertEquals(setOf(tornDown, next), ran(met, 4, *passed(earlier, tornDown, next)), "$met")
            assertEquals(setOf(earlier, tornDown), ran(met, 1, *passed(earlier, tornDown)), "$met")
        }
    }

    @Test
    fun `lines a teardown could first see once the class arrived, or in a JVM whose traces were not recorded, run its class`() {
        for (recorded in listOf(true, false)) {
            val map = map(Met.LINES, 1, passed(earlier, tornDown, next).toList(), arrived = 5, recorded)
            val decision = Selector.decide(map, change(Met.LINES), emptyList())
            assertEquals(setOf(tornDown, next), listOf(earlier, tornDown, next).filter { decision.includes(it) }.toSet(), "recorded: $recorded")
        }
    }

    @Test
    fun `a class under a JUnit 4 suite is torn down with the suite's outermost runner`() {
        fun under(name: String) = "[engine:junit-vintage]/[runner:com.acme.All]/[runner:com.acme.$name]/[test:a(com.acme.$name)]"
        for (met in Met.entries) assertEquals(setOf(under("One"), under("Two")), ran(met, 7, *passed(earlier, under("One"), under("Two"))), "$met")
    }

    @Test
    fun `a vintage class is found by its runner, inside a suite too`() {
        val suite = "[engine:junit-platform-suite]/[suite:com.acme.All]/"
        for (prefix in listOf("", suite)) {
            val first = prefix + vintage("OldTest", "a(com.acme.OldTest)")
            val second = prefix + vintage("OldTest", "b(com.acme.OldTest)")
            val before = prefix + vintage("EarlierOldTest", "a(com.acme.EarlierOldTest)")
            for (met in Met.entries) assertEquals(setOf(first, second), ran(met, 7, *passed(before, first, second)), "$met $prefix")
        }
    }

    @Test
    fun `a test naming no class and no runner runs with every test of its JVM before the read`() {
        val spec = "[engine:kotest]/[spec:com.acme.RatesSpec]/[test:rounds]"
        for (met in Met.entries) assertEquals(setOf(earlier, spec), ran(met, 5, *passed(earlier, spec)), "$met")
    }

    @Test
    fun `a changed class no test executed forces when a vintage teardown may have touched it`() {
        fun kindAfter(test: String): Selector.Decision.FullRunKind? {
            // One JVM alone, which no map of two captures is.
            map(Met.FILE, 5, passed(earlier, test, next).toList())
            File(dir, AgentContract.FIRST_TOUCH_FILE).writeText("j\t5\tcom.acme.Port\n")
            return Selector.decide(MapReader.read(dir), ChangeSet.of(listOf("com.acme.Port"), emptyList()), emptyList()).fullRunKind()
        }

        assertEquals(Selector.Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED, kindAfter(vintage("OldTest", "a(com.acme.OldTest)")))
        assertEquals(null, kindAfter(tornDown))
    }

    @Test
    fun `the readers of a moved file count the class whose teardown reads it`() {
        val map = map(Met.FILE, 5, passed(earlier, tornDown).toList())

        assertEquals(1, Selector.movedFileReaders(map, listOf("build/info.properties")))
    }
}
