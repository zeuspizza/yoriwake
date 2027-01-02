package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.ChangeSet
import io.github.zeuspizza.yoriwake.agent.select.MapReader
import io.github.zeuspizza.yoriwake.agent.select.Selector
import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.report.SettingsTable.Advice
import io.github.zeuspizza.yoriwake.gradle.report.SettingsTable.CanSkip
import io.github.zeuspizza.yoriwake.gradle.report.SettingsTable.On
import io.github.zeuspizza.yoriwake.gradle.report.SettingsTable.Tests
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the table of settings says of maps written by hand, each count the one a selecting run makes of the same map. */
class SettingsTableTest {

    @TempDir
    lateinit var root: File

    private fun id(test: String) = test.split('#').let { (owner, method) -> "[engine:junit-jupiter]/[class:$owner]/[method:$method()]" }

    /** A task's map: its tests, `dev.ATest#a` to the classes each ran, in the order one test JVM ran them unless [jvms] says. */
    private fun map(
        name: String,
        tests: List<Pair<String, Set<String>>>,
        jvms: Map<String, String> = emptyMap(),
        /** Each JVM's first touches: class to the position of the test, from 1; by default each class's first test. */
        touches: Map<String, Map<String, Int>>? = null,
        failed: Set<String> = emptySet(),
        setup: Map<String, Set<String>> = emptyMap(),
        seconds: Double = 60.0,
        isolated: Set<String> = emptySet(),
        framework: String = Audit.TaskFacts.PLATFORM,
        /** Where each test ran, for a map of one test JVM. */
        sequences: List<Int>? = null,
    ): File {
        val dir = File(root, name.trim(':').replace(':', '-')).apply { mkdirs() }
        fun write(file: String, rows: List<String>) = File(dir, file).writeText(rows.joinToString("") { "$it\n" })
        val jvmOf = { test: String -> jvms[test] ?: "1" }
        val positions = HashMap<String, Int>()
        tests.groupBy { jvmOf(it.first) }.values.forEach { ran -> ran.forEachIndexed { i, (test, _) -> positions[test] = sequences?.get(i) ?: (i + 1) } }
        val seen = touches ?: tests.groupBy { jvmOf(it.first) }.mapValues { (_, ran) ->
            val first = LinkedHashMap<String, Int>()
            ran.forEach { (test, classes) -> (classes + test.substringBefore('#')).forEach { first.putIfAbsent(it, positions.getValue(test)) } }
            first
        }
        write(AgentContract.MAP_SCHEMA_VERSION_FILE, listOf("${AgentContract.MAP_SCHEMA_VERSION}"))
        write(AgentContract.CAPTURE_COMMIT_FILE, listOf("a".repeat(40)))
        write(AgentContract.SCOPE_FILE, listOf("dev"))
        write(AgentContract.POSITIONS_FILE, tests.map { (test, _) -> "${jvmOf(test)}\t${positions[test]}\t${id(test)}" })
        write(
            AgentContract.COVERAGE_FILE,
            tests.map { (test, classes) ->
                "${if (test in failed) "FAILED" else "SUCCESSFUL"}\t1000000\t${(classes + test.substringBefore('#')).joinToString(",")}\t${id(test)}"
            } + setup.map { (owner, classes) -> "NONE\t0\t${classes.joinToString(",")}\t[yoriwake:class][engine:junit-jupiter]/[class:$owner]" },
        )
        val touched = seen.flatMap { (jvm, first) -> first.map { (name, at) -> "$jvm\t$at\t$name" } }
        write(AgentContract.FIRST_TOUCH_FILE, touched)
        write(AgentContract.NAMED_TOUCH_FILE, touched)
        write(AgentContract.JVM_MODE_FILE, seen.keys.map { "$it\t${if (it in isolated) "isolated" else "shared"}" })
        write("class-digests", (tests.flatMap { it.second + it.first.substringBefore('#') } + setup.values.flatten()).distinct().map { "$it\tdigest" })
        write("recording-wall", listOf("shared-wall-seconds\t$seconds"))
        write("task-facts", listOf("framework=$framework", "workers=${seen.size}"))
        return dir
    }

    private fun task(name: String, dir: File, on: On = On()) = SettingsTable.Task(name, dir, on)

    private fun table(dir: File, on: On = On(), host: Doctor.Host = Doctor.Host.GRADLE) =
        assertNotNull(SettingsTable.of(listOf(task(":test", dir, on)), host, atOnce = 1))

    private fun SettingsTable.Table.row(name: String) = rows.single { it.name == name }

    private fun SettingsTable.Table.now() = (rows.first().tests as Tests.Share).share

    private fun SettingsTable.Table.alone() = (row("isolatedCapture").tests as Tests.AtLeast).share

    /** How many of the map's tests a selecting run runs after an edit inside [name]. */
    private fun selected(dir: File, name: String): Int {
        val map = MapReader.read(dir)
        val ids = File(dir, AgentContract.POSITIONS_FILE).readLines().map { it.split('\t')[2] }.distinct()
        val decision = Selector.decide(map, ChangeSet.of(listOf(name), emptyList()), ids)
        assertFalse(decision.isFullRun, "a full run: ${decision.fullRunReason()}")
        return ids.count { decision.includes(it) }
    }

    /** Ten test classes of one test each, whose first touches every class the others run. */
    private fun oneJvm(name: String = ":test", seconds: Double = 60.0, others: Int = 9) = map(
        name,
        listOf("dev.T0Test#a" to (1..others).map { "dev.C$it" }.toSet()) + (1..others).map { "dev.T${it}Test#a" to setOf("dev.C$it") },
        seconds = seconds,
    )

    @Test
    fun `one test JVM whose first test touches every class runs everything, and a class alone only its own`() {
        val table = table(oneJvm())

        assertEquals(1.0, table.now())
        // The first test and the class's own.
        assertEquals(0.2, table.alone())
        assertEquals(10, table.tests)
        assertEquals(9, table.classes)
        assertEquals(Tests.Words("fewer, no estimate"), table.row("isolatedCaptureBudget=2x").tests)
        assertEquals(Tests.Words("fewer, no estimate"), table.row("mode=optimistic").tests)
    }

    @Test
    fun `the default's share is the one a selecting run makes of the same map`() {
        val maps = listOf(
            oneJvm("plain"),
            // A class first touched as tests are discovered, and one touched half way.
            map("discovery", (1..4).map { "dev.T${it}Test#a" to setOf("dev.C$it") }, touches = mapOf("1" to mapOf("dev.C1" to 0, "dev.C2" to 2, "dev.C3" to 3, "dev.C4" to 4))),
            // Not watched from the third test on.
            map("unwatched", (1..4).map { "dev.T${it}Test#a" to setOf("dev.C$it") }, touches = mapOf("1" to mapOf("dev.C4" to 4, "dev.C1" to 1, "*" to 3))),
            map("failed", (1..4).map { "dev.T${it}Test#a" to setOf("dev.C$it") }, failed = setOf("dev.T1Test#a")),
            map(
                "setup", listOf("dev.T1Test#a" to setOf("dev.C1"), "dev.T1Test#b" to setOf("dev.C2"), "dev.T2Test#a" to setOf("dev.C2")),
                setup = mapOf("dev.T1Test" to setOf("dev.C3")), touches = mapOf("1" to mapOf("dev.C1" to 1, "dev.C2" to 2, "dev.C3" to 2)),
            ),
            // Met only between two tests, in the teardown of the class before.
            map(
                "teardown", listOf("dev.T1Test#a" to setOf("dev.C1"), "dev.T1Test#b" to setOf("dev.C1"), "dev.T2Test#a" to setOf("dev.C2")),
                sequences = listOf(1, 2, 5), setup = mapOf("dev.T3Test" to setOf("dev.C3")),
                touches = mapOf("1" to mapOf("dev.C1" to 1, "dev.C2" to 5, "dev.C3" to 3)),
            ),
            // As above, past a class that never ran, to the last test that passed.
            map(
                "skipped", listOf("dev.T1Test#a" to setOf("dev.C1"), "dev.T2Test#a" to setOf("dev.C2"), "dev.T3Test#a" to setOf("dev.C2")),
                sequences = listOf(1, 2, 5), failed = setOf("dev.T2Test#a"), setup = mapOf("dev.T3Test" to setOf("dev.C3")),
                touches = mapOf("1" to mapOf("dev.C1" to 1, "dev.C2" to 2, "dev.C3" to 3)),
            ),
            map(
                "two", (1..4).map { "dev.T${it}Test#a" to setOf("dev.C${it % 2}", "dev.D$it") },
                jvms = mapOf("dev.T3Test#a" to "2", "dev.T4Test#a" to "2"),
            ),
        )
        for (dir in maps) {
            val classes = File(dir, "class-digests").readLines().map { it.substringBefore('\t') }.filterNot { it.endsWith("Test") }
            val shares = classes.map { selected(dir, it) }.sorted()
            val median = (shares[(shares.size - 1) / 2] + shares[shares.size / 2]) / 2.0
            val table = table(dir)

            assertEquals(classes.size, table.classes, dir.name)
            assertEquals(median / table.tests, table.now(), 1e-9, "${dir.name}: $shares")
        }
    }

    @Test
    fun `a class only a test class's setup reached runs all of its tests, recorded alone too`() {
        val dir = map(
            "setup", listOf("dev.T1Test#a" to emptySet(), "dev.T1Test#b" to emptySet(), "dev.T2Test#a" to emptySet(), "dev.T2Test#b" to emptySet()),
            setup = mapOf("dev.T1Test" to setOf("dev.C")), touches = mapOf("1" to mapOf("dev.C" to 1)),
        )

        assertEquals(0.5, table(dir).alone())
    }

    @Test
    fun `a class alone still runs the tests of its class after the one that reached it`() {
        val dir = map(":test", listOf("dev.T1Test#a" to emptySet(), "dev.T1Test#b" to setOf("dev.C"), "dev.T1Test#c" to emptySet(), "dev.T2Test#a" to emptySet()))

        assertEquals(0.5, table(dir).alone())
    }

    @Test
    fun `a test that failed when recorded, or ran no class, always runs`() {
        val tests = (1..10).map { "dev.T${it}Test#a" to setOf("dev.C$it") }

        assertEquals(0.1, table(map(":test", tests)).alone())
        assertEquals(0.2, table(map(":test", tests, failed = setOf("dev.T1Test#a"))).alone())
        val dir = map(":test", tests)
        File(dir, "coverage.tsv").let { it.writeText(it.readText().replace("dev.C1,dev.T1Test\t", "\t")) }
        assertEquals(0.2, table(dir).alone())
    }

    @Test
    fun `plain JUnit 4 runs everything, is offered its own setting and nothing else`() {
        val dir = map(":test", (1..4).map { "dev.T${it}Test#a" to setOf("dev.C$it") }, framework = Audit.TaskFacts.JUNIT4)

        val table = table(dir)

        assertEquals(1.0, table.now())
        assertEquals(listOf("none, as it is now", "narrowPlainRunners"), table.rows.map { it.name })
        assertEquals(Advice.OFF_THE_PLATFORM, table.advice)
        // Nothing was checked against a run that leaves out whole classes, so no figure is given.
        val on = table(dir, On(setOf("yoriwake.narrowPlainRunners")))
        assertEquals(Advice.CANNOT_TELL, on.advice)
        assertEquals(SettingsTable.Basis.WORDS, on.rows.first().tests.basis)
        assertTrue(on.rows.none { it.tests is Tests.AtLeast }, "${on.rows}")
        val cannot = SettingsTable.of(listOf(SettingsTable.Task("m", dir, judgesPlainRunners = false)), Doctor.Host.MAVEN, 1)!!
        assertEquals(1, cannot.rows.size)
        val testng = table(map(":test", (1..4).map { "dev.T${it}Test#a" to setOf("dev.C$it") }, framework = "TestNG"))
        assertEquals(listOf(1.0, 1), listOf(testng.now(), testng.rows.size))
    }

    @Test
    fun `several test JVMs leave the recording settings in words, and the replay to tell`() {
        val tests = listOf("dev.T0Test#a" to (1..9).map { "dev.C$it" }.toSet()) + (1..9).map { "dev.T${it}Test#a" to setOf("dev.C$it") }
        val table = table(map(":test", tests, jvms = mapOf("dev.T9Test#a" to "2")))

        assertEquals(Tests.Words("fewer, no estimate"), table.row("isolatedCapture").tests)
        assertEquals(Advice.CANNOT_TELL, table.advice)
        assertNull(table.command)
    }

    @Test
    fun `a map recorded with test classes alone has no row for them, and says so`() {
        val tests = (1..3).map { "dev.T${it}Test#a" to setOf("dev.C$it") }
        val table = table(map(":test", tests, jvms = (1..3).associate { "dev.T${it}Test#a" to "$it" }, isolated = setOf("1", "2", "3")))

        assertEquals("as it is now, with isolatedCapture", table.rows.first().name)
        assertEquals(CanSkip.ORDER_DEPENDENT, table.rows.first().canSkip)
        assertTrue(table.rows.none { it.name.startsWith("isolatedCapture") }, "${table.rows}")
        assertEquals(Advice.KEEP, table.advice)
    }

    @Test
    fun `a recording setting this map was not recorded with is said to start with the next full run`() {
        for (on in listOf(On(budget = "2x"), On(isolatedCapture = true))) {
            val table = table(oneJvm(), on)

            assertEquals("none, as it is now", table.rows.first().name)
            assertTrue(table.rows.none { it.name.startsWith("isolatedCapture") }, "${table.rows}")
            assertEquals(Advice.STARTS_NEXT, table.advice)
            // A selecting run records in shared JVMs whatever the setting, on either host.
            assertContains(SettingsTable.lines(table, recording = true).last(), "with the next full run without -Pyoriwake.select.")
            assertContains(
                SettingsTable.lines(table.copy(host = Doctor.Host.MAVEN), recording = true).last(), "with the next full run without -Dyoriwake.select.",
            )
        }
    }

    @Test
    fun `optimistic mode leaves nothing for a recording setting to narrow`() {
        val table = table(oneJvm(), On(optimistic = true))

        assertTrue(table.rows.none { it.name.startsWith("isolatedCapture") }, "${table.rows}")
        assertEquals(Advice.KEEP, table.advice)
        assertFalse("share one Java process" in SettingsTable.lines(table, recording = true).joinToString("\n"))
    }

    @Test
    fun `test JVMs that each ran one class have nothing to separate`() {
        val tests = (1..3).map { "dev.T${it}Test#a" to setOf("dev.C") }
        val table = table(map(":test", tests, jvms = (1..3).associate { "dev.T${it}Test#a" to "$it" }))

        assertEquals("none, as it is now", table.rows.first().name)
        assertTrue(table.rows.none { it.name.startsWith("isolatedCapture") }, "${table.rows}")
        assertEquals(Advice.KEEP, table.advice)
    }

    @Test
    fun `a setting only some modules have is said so, and leaves the rest untold`() {
        val tests = (1..3).map { "dev.other.T${it}Test#a" to setOf("dev.other.C$it") }
        val alone = map("alone", tests, jvms = (1..3).associate { "dev.other.T${it}Test#a" to "$it" }, isolated = setOf("1", "2", "3"))
        val shared = task(":shared:test", oneJvm("shared"), On(setOf(SettingNames.NARROW_DEPENDENCIES)))

        val table = assertNotNull(SettingsTable.of(listOf(task(":alone:test", alone), shared), Doctor.Host.GRADLE, 1))

        assertEquals("as it is now, with isolatedCapture in some modules, narrowDependencies in some modules", table.rows.first().name)
        assertEquals(CanSkip.YES, table.rows.first().canSkip)
        assertEquals(Tests.Words("fewer, no estimate"), table.row("isolatedCapture").tests)
        assertEquals("words", table.row("narrowDependencies").tests.basis.token)
        assertEquals(Advice.CANNOT_TELL, table.advice)
    }

    @Test
    fun `a class whose first touch only read its declarations is met by its next`() {
        val dir = map(":test", (1..4).map { "dev.T${it}Test#a" to setOf("dev.C") }, touches = mapOf("1" to mapOf("dev.C" to 1)))
        assertEquals(1.0, table(dir).now())
        // Run by the last test alone.
        File(dir, "coverage.tsv").let { file ->
            file.writeText(file.readLines().joinToString("") { row -> (if ("dev.T4Test" in row) row else row.replace("dev.C,", "")) + "\n" })
        }
        File(dir, "metadata-first-touch.tsv").writeText("1\t4\tdev.C\n")

        assertEquals(0.25, table(dir).now())
    }

    @Test
    fun `a class only its declarations were read of keeps that first touch`() {
        val dir = map(":test", (1..4).map { "dev.T${it}Test#a" to setOf("dev.C") }, touches = mapOf("1" to mapOf("dev.Seen" to 1)))
        File(dir, "coverage.tsv").let { it.writeText(it.readText().replace("dev.C,", "")) }
        File(dir, "class-digests").writeText("dev.Seen\tdigest\n")
        File(dir, "metadata-first-touch.tsv").writeText("1\t-\tdev.Seen\n")

        assertEquals(1.0, table(dir).now())
    }

    @Test
    fun `a test on an engine that runs every spec always runs`() {
        val dir = map(":test", (1..4).map { "dev.T${it}Test#a" to setOf("dev.C$it") })
        for (file in listOf("positions.tsv", "coverage.tsv")) File(dir, file).let { it.writeText(it.readText().replace("engine:junit-jupiter", "engine:kotest")) }

        assertEquals(1.0, table(dir).now())
        assertEquals(Advice.KEEP, table(dir).advice)
    }

    @Test
    fun `a setting that is on has no row and the first row names it`() {
        val on = On(setOf(SettingNames.NARROW_DEPENDENCIES, SettingNames.LOOSE_SOURCES_UNREAD), optimistic = true)
        val table = table(oneJvm(), on)

        assertEquals("as it is now, with mode=optimistic, narrowDependencies, looseSourcesUnread", table.rows.first().name)
        assertEquals(CanSkip.YES, table.rows.first().canSkip)
        assertEquals(SettingsTable.Basis.WORDS, table.rows.first().tests.basis)
        assertEquals(
            listOf("narrowLineOnlyChanges", "testWrittenPathsUnread"),
            table.rows.drop(1).map { it.name },
        )
        assertContains(SettingsTable.lines(table, recording = true).joinToString("\n"), "1 more, for rare cases")
    }

    @Test
    fun `two tasks add up, and one that never reached the class counts none of its tests`() {
        val a = oneJvm("a")
        val b = map("b", (1..10).map { "dev.other.U${it}Test#a" to emptySet() })

        val table = assertNotNull(SettingsTable.of(listOf(task(":a:test", a), task(":b:test", b)), Doctor.Host.GRADLE, 1))

        assertEquals(20, table.tests)
        assertEquals(0.5, table.now())
        // What always runs does there too.
        val failed = map("b", (1..10).map { "dev.other.U${it}Test#a" to emptySet() }, failed = setOf("dev.other.U1Test#a"))
        assertEquals(0.55, SettingsTable.of(listOf(task(":a:test", a), task(":b:test", failed)), Doctor.Host.GRADLE, 1)!!.now())
        assertEquals(120.0, table.seconds)
        assertEquals(9, table.classes)
    }

    @Test
    fun `under thirty seconds of tests nothing is recommended`() {
        assertEquals(Advice.SMALL, table(oneJvm(seconds = 29.0)).advice)
        assertEquals(Advice.TRY_BUDGET, table(oneJvm(seconds = 30.0)).advice)
        assertEquals(Advice.MEASURE, table(oneJvm(seconds = 30.0), host = Doctor.Host.MAVEN).advice)
    }

    @Test
    fun `a setting is worth trying from twenty-five points on`() {
        assertTrue(SharedJvmAdvice.clearlyFewer(1.0, 0.75))
        assertTrue(SharedJvmAdvice.clearlyFewer(0.35, 0.1))
        assertFalse(SharedJvmAdvice.clearlyFewer(1.0, 0.76))
        // Of a hundred tests, alone, the first and [own] more: 75 are worth it, 76 are not.
        for ((own, advice) in listOf(74 to Advice.MEASURE, 75 to Advice.KEEP)) {
            val tests = (1..100).map { "dev.T${it}Test#a" to if (it <= own + 1) setOf("dev.C") else emptySet() }
            assertEquals(advice, table(map(":test", tests), host = Doctor.Host.MAVEN).advice)
        }
        // Every class runs its own test alone already.
        val apart = map(":test", (1..4).map { "dev.T${it}Test#a" to setOf("dev.C") })
        assertEquals(Advice.KEEP, table(apart).advice)
    }

    @Test
    fun `the command names test only where that task records, else the task with the most tests`() {
        fun command(vararg tasks: Pair<String, File>) =
            assertNotNull(SettingsTable.of(tasks.map { task(it.first, it.second) }, Doctor.Host.GRADLE, 1)).command

        val a = oneJvm("a")
        val b = oneJvm("b", others = 12)
        assertEquals("./gradlew test --rerun -Pyoriwake.isolatedCaptureBudget=2x", command(":a:test" to a, ":b:test" to b))
        assertEquals("./gradlew :b:jvmTest --rerun -Pyoriwake.isolatedCaptureBudget=2x", command(":a:test" to a, ":b:jvmTest" to b))
    }

    @Test
    fun `the replay takes at least a full run per commit and per recording, side by side where the build may`() {
        val tasks = listOf(task(":a:test", oneJvm("a", seconds = 60.0)), task(":b:test", oneJvm("b", seconds = 90.0)))
        fun seconds(host: Doctor.Host, atOnce: Int) = SettingsTable.of(tasks, host, atOnce)!!.replayAtLeastSeconds

        assertEquals(13 * 150L, seconds(Doctor.Host.GRADLE, 1))
        assertEquals(12 * 150L, seconds(Doctor.Host.MAVEN, 1))
        // Never below the longest task.
        assertEquals(13 * 90L, seconds(Doctor.Host.GRADLE, 8))
        // It asks once its ten steps take two hours, not its other runs.
        fun last(minutes: Int) = SettingsTable.lines(table(oneJvm(seconds = minutes * 60.0)), recording = true).last()
        assertTrue(last(11).endsWith("at least 2 hours)"), last(11))
        assertTrue(last(12).endsWith("at least 2 hours, and it asks before going on past two)"), last(12))
    }

    @Test
    fun `a task without a readable map is left out by name, and no map is no table`() {
        val missing = task(":b:test", File(root, "missing"))
        val old = oneJvm("old").also { File(it, "schema-version").writeText("1\n") }

        val table = assertNotNull(SettingsTable.of(listOf(task(":a:test", oneJvm("a")), missing, task(":old:test", old)), Doctor.Host.GRADLE, 1))

        assertEquals(listOf(":b:test", ":old:test"), table.leftOut)
        assertContains(SettingsTable.lines(table, recording = true).joinToString("\n"), "Not counted, as no map of it can be read: :b:test, :old:test")
        assertNull(SettingsTable.of(listOf(missing), Doctor.Host.GRADLE, 1))
    }

    @Test
    fun `the work stops at its deadline`() {
        assertThrows<SettingsTable.TooLong> {
            SettingsTable.of(listOf(task(":test", oneJvm())), Doctor.Host.GRADLE, 1, deadline = System.nanoTime() - 1)
        }
        val lines = SettingsTable.afterRecording(
            listOf(SettingsTable.Recorded(task(":test", oneJvm()), true)), emptyList(), Doctor.Host.GRADLE, 1, mostSeconds = 0.0,
        )
        assertEquals(listOf("First recording done. The table of what each setting would change could not be worked out here; see ./gradlew yoriwakeDoctor"), lines)
    }

    private fun afterRecording(vararg tasks: Pair<SettingsTable.Task, Boolean>, host: Doctor.Host = Doctor.Host.GRADLE) =
        SettingsTable.afterRecording(tasks.map { (task, first) -> SettingsTable.Recorded(task, first) }, emptyList(), host, 1)

    @Test
    fun `only a first recording of more than half of the tests is told of`() {
        val small = task(":small:test", oneJvm("small", others = 2))
        val large = task(":large:test", oneJvm("large", others = 9))

        assertContains(afterRecording(large to true).first(), "First recording done: this full test run (10 tests, 1 min) is what yoriwake learns from.")
        assertEquals(emptyList(), afterRecording(small to true), "beside the map of the large one")
        assertEquals(emptyList(), afterRecording(large to false))
        assertContains(afterRecording(small to false, large to true).first(), "(13 tests, 2 min)")
        assertEquals(emptyList(), afterRecording(small to true, large to false))
    }

    @Test
    fun `a small suite gets one line that names the doctor`() {
        val task = task(":test", oneJvm(seconds = 3.0))

        assertEquals(
            listOf("First recording done: 10 tests, 3 s. That is too little to gain from a setting; keep the defaults. The settings: ./gradlew yoriwakeDoctor"),
            afterRecording(task to true),
        )
        assertTrue(afterRecording(task to true, host = Doctor.Host.MAVEN).single().endsWith("The settings: mvn package -DskipTests yoriwake:doctor"))
    }

    @Test
    fun `a map that cannot be worked out costs one line, with nothing of the machine in it`() {
        val dir = oneJvm()
        File(dir, "coverage.tsv").writeText("not a record\n")

        val lines = afterRecording(task(":test", dir) to true)

        assertEquals(listOf("First recording done. The table of what each setting would change could not be worked out here; see ./gradlew yoriwakeDoctor"), lines)
    }

    @Test
    fun `the lines after a first recording on Gradle`() {
        assertEquals(
            """
            First recording done: this full test run (10 tests, 2 min 39 s) is what yoriwake learns from. What each
            setting would change here, estimated from it, for a typical edit to one class:
              Setting                    Tests run per edit    Can it miss a failing test?        What it costs
              none, as it is now         100%                  no, except known limits (see docs) -
              isolatedCaptureBudget=2x   fewer, no estimate    only one relying on test order     this full run takes about twice as long, at times much more
              isolatedCapture            20%, or far more      only one relying on test order     this full run usually takes several times as long
              mode=optimistic            fewer, no estimate    YES                                no extra time
              narrowDependencies         cannot be estimated   YES                                no extra time; for library version changes only
              narrowLineOnlyChanges      cannot be estimated   YES                                no extra time; for comments and blank lines only
              2 more, for rare cases     cannot be estimated   YES                                no extra time; see ./gradlew yoriwakeDoctor
            Worth trying: isolatedCaptureBudget=2x. Your tests share one Java process, through which an edit may affect any of them, so nearly all run.
            This gives the test classes that gain most a process of their own while recording. You may skip many more tests, or hardly
            any: only trying shows it. Do this full run once more with it, then run with -Pyoriwake.select as usual; each of
            those runs says how many tests it ran:
                ./gradlew :okio:jvmTest --rerun -Pyoriwake.isolatedCaptureBudget=2x
            To measure instead of trying: ./gradlew yoriwakeDoctor --replay  (your last 10 commits with each setting; at least 30 minutes)
            """.trimIndent(),
            afterRecording(task(":okio:jvmTest", oneJvm(seconds = 159.0)) to true).joinToString("\n"),
        )
    }

    @Test
    fun `the lines after a first recording on Maven`() {
        assertEquals(
            """
            First recording done: this full test run (10 tests, 34 s) is what yoriwake learns from. What each
            setting would change here, estimated from it, for a typical edit to one class:
              Setting                    Tests run per edit    Can it miss a failing test?        What it costs
              none, as it is now         100%                  no, except known limits (see docs) -
              isolatedCapture            20%, or far more      only one relying on test order     this full run usually takes several times as long
              mode=optimistic            fewer, no estimate    YES                                no extra time
              narrowDependencies         cannot be estimated   YES                                no extra time; for library version changes only
              narrowLineOnlyChanges      cannot be estimated   YES                                no extra time; for comments and blank lines only
              2 more, for rare cases     cannot be estimated   YES                                no extra time; see mvn package -DskipTests yoriwake:doctor
            Your tests share one Java process, through which an edit may affect any of them, so nearly all run.
            Which setting helps, this recording cannot tell. Keep the defaults, or measure it once:
                mvn package -DskipTests yoriwake:doctor -Dyoriwake.replay
            It runs your last 10 commits with each setting and takes at least 6 minutes.
            """.trimIndent(),
            afterRecording(task("lib surefire:test (default-test)", oneJvm(seconds = 34.0)) to true, host = Doctor.Host.MAVEN).joinToString("\n"),
        )
    }

    @Test
    fun `the doctor names every setting, and doctor json holds each row as data`() {
        val table = table(oneJvm())

        val lines = SettingsTable.lines(table, recording = false).joinToString("\n")
        assertContains(lines, "estimated from the last full test run that recorded\n(10 tests, 1 min), for a typical edit to one class:")
        assertContains(lines, "testWrittenPathsUnread")
        assertContains(lines, "the full run takes about twice as long")
        assertFalse("for rare cases" in lines, lines)

        val json = Json.parse(SettingsTable.json(table)) as Map<*, *>
        assertEquals(10.0, json["tests"])
        assertEquals("isolatedCaptureBudget=2x", json["recommended"])
        val rows = (json["rows"] as List<*>).map { it as Map<*, *> }
        assertEquals(table.rows.map { it.name }, rows.map { it["name"] })
        assertEquals(listOf("number", "words", "at-least"), rows.take(3).map { it["basis"] })
        assertEquals(listOf(1.0, null, 0.2), rows.take(3).map { it["share"] })
        assertNull(rows.first()["line"])
        assertEquals(listOf("no", "order-dependent", "order-dependent", "yes"), rows.take(4).map { it["canSkip"] })
        assertTrue(rows.drop(1).all { it["line"] is String }, "$rows")
    }

    @Test
    fun `the doctor says how yoriwake-action records nightly where the table offers isolatedCapture`() {
        val ci = listOf(Doctor.CiFile(".github/workflows/ci.yml", github = true, runsBuild = false, cachesMap = true, viaAction = true))
        val offered = table(oneJvm())
        fun said(table: SettingsTable.Table, where: SettingsTable.Where = SettingsTable.Where.HERE) =
            "isolated-capture: nightly" in SettingsTable.lines(table, recording = false, where, ci).joinToString("\n")

        assertTrue(said(offered))
        val tried = setOf(Advice.TRY_BUDGET, Advice.MEASURE, Advice.CANNOT_TELL)
        for (advice in Advice.entries) assertEquals(advice in tried, said(offered.copy(advice = advice)), "$advice")
        assertFalse(said(offered.copy(rows = offered.rows.filter { it.name != "isolatedCapture" })))
        assertFalse(said(offered, SettingsTable.Where.INCLUDED_BUILD))
        assertEquals(SettingsTable.lines(offered, recording = false), SettingsTable.lines(offered, recording = false, ci = emptyList()))
    }

    @Test
    fun `a trial's lines and an included build's give no command that would not work there`() {
        val recorded = listOf(SettingsTable.Recorded(task(":test", oneJvm()), true))
        fun lines(where: SettingsTable.Where) = SettingsTable.afterRecording(recorded, emptyList(), Doctor.Host.GRADLE, 1, where)

        val trial = lines(SettingsTable.Where.TRIAL)
        assertTrue(trial.none { "gradlew" in it || "Worth trying" in it }, "$trial")
        assertContains(trial.last(), "once yoriwake is in the build")
        val included = lines(SettingsTable.Where.INCLUDED_BUILD)
        assertEquals("These tests are an included build's: run ./gradlew yoriwakeDoctor in its own directory for what to try.", included.last())
        assertTrue(included.none { "Worth trying" in it }, "$included")
    }

    @Test
    fun `the copies of the plugin in one build share one board, read by the last to leave`() {
        val on = On(setOf(SettingNames.NARROW_DEPENDENCIES, SettingNames.LOOSE_SOURCES_UNREAD), isolatedCapture = true, budget = "1.5x", optimistic = true)
        val one = SettingsTableBoard.join(root)
        val other = SettingsTableBoard.join(root)
        one.recorded(SettingsTable.Task(":a:test", File(root, "a b"), on), first = true)
        other.recorded(task(":b:test", File(root, "b")), first = false)
        other.recordedNothing(task(":c:test", File(root, "c")))
        other.looked(task(":b:test", File(root, "b")))
        var noted: SettingsTableBoard.Noted? = null

        one.leave { noted = it }
        assertNull(noted)
        other.leave { noted = it }

        val all = assertNotNull(noted)
        assertEquals(listOf(":a:test" to true, ":b:test" to false), all.recorded.map { it.task.name to it.first })
        assertEquals(on, all.recorded.first().task.on)
        assertEquals("a b", all.recorded.first().task.mapDir.name)
        assertEquals(listOf(":c:test"), all.without.map { it.name })
        assertEquals(listOf(":b:test"), all.looked.map { it.name })
        assertFalse(all.measured || all.printed)
        // The next build starts with none of it.
        SettingsTableBoard.join(root).leave { noted = it }
        assertEquals(emptyList(), noted!!.recorded)
    }

    @Test
    fun `the root doctor json takes the table where a replay measured nothing`() {
        val file = File(root, "doctor.json").apply { writeText("{\n  \"version\": 3,\n  $NO_TABLE_YET\n}\n") }

        SettingsTable.addTo(file, table(oneJvm()))

        assertEquals(10.0, ((Json.parse(file.readText()) as Map<*, *>)["settingsTable"] as Map<*, *>)["tests"])
        SettingsTable.addTo(File(root, "missing.json"), table(oneJvm()))
        assertFalse(File(root, "missing.json").exists())
        assertEquals(listOf("recommended", "no-set"), DoctorReplay.State.entries.filter { it.measured }.map { it.token })
    }
}
