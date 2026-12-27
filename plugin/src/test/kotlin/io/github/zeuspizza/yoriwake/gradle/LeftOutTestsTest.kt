package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.Selector
import io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope
import io.github.zeuspizza.yoriwake.gradle.capture.JUnitXmlFailures
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import io.github.zeuspizza.yoriwake.gradle.report.LeftOutTests
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Which other tests a run of named ones left out, from a map, its commit and its snapshot of the tree. */
class LeftOutTestsTest {

    @TempDir
    lateinit var root: File

    private val mapDir get() = File(root, ".gradle/yoriwake/test")
    private val jupiter = "[engine:junit-jupiter]"
    private val alphaTest = "$jupiter/[class:dev.AlphaTest]/[method:a()]"
    private val betaTest = "$jupiter/[class:dev.BetaTest]/[method:b()]"
    private val alpha get() = File(root, "src/main/java/dev/Alpha.java")

    private fun git(vararg args: String): String {
        val process = ProcessBuilder(
            listOf("git", "-c", "user.email=t@e.com", "-c", "user.name=t", "-c", "commit.gpgsign=false") + args,
        ).directory(root).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), "git ${args.joinToString(" ")}: $output")
        return output.trim()
    }

    private fun write(path: String, text: String) = File(root, path).apply { parentFile.mkdirs() }.writeText(text)

    private fun source(name: String, value: Int = 1) =
        write("src/main/java/dev/$name.java", "package dev;\npublic class $name { public int f() { return $value; } }\n")

    @BeforeEach
    fun project() {
        git("init", "--initial-branch=main")
        write(".gitignore", ".gradle/\n")
        write("src/main/resources/app.properties", "a=1\n")
        listOf("Alpha", "Beta").forEach { source(it) }
        commit()
    }

    private fun commit() {
        git("add", ".")
        git("commit", "-m", "work")
    }

    private fun row(id: String, vararg classes: String, outcome: String = "SUCCESSFUL", nanos: Long = 1) =
        Tsv.join(outcome, "$nanos", classes.joinToString(","), id)

    private fun setUp(vararg classes: String, of: String) = row(AgentContract.CLASS_SCOPED_RECORD_PREFIX + of, *classes, outcome = "NONE")

    /** A map of [rows] recorded on the tree as it is. */
    private fun recorded(vararg rows: String, end: String = "\n") {
        val snapshot = WorkingTree.startSnapshot(root, assertNotNull(WorkingTree.listing(root, listOf(".gradle"))), null)
        mapDir.mkdirs()
        File(mapDir, AgentContract.COVERAGE_FILE).writeText(rows.joinToString("\n") + end)
        File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("${AgentContract.MAP_SCHEMA_VERSION}\n")
        File(mapDir, AgentContract.CAPTURE_COMMIT_FILE).writeText(git("rev-parse", "HEAD") + "\n")
        File(mapDir, WorkingTree.SNAPSHOT_FILE).writeText(snapshot)
        rows.mapNotNull { Tsv.split(it).getOrNull(3)?.let(LeftOutTests.Key::of) }.groupBy({ it.type }, { it.name }).forEach { (type, methods) -> compiled(type, *methods.toTypedArray()) }
    }

    /** The compiled test class [type], with [methods] of its own, of which [disabled] is switched off; the whole class for "". */
    private fun compiled(type: String, vararg methods: String, parent: String = "java.lang.Object", disabled: String? = null) {
        val writer = ClassWriter(0)
        writer.visit(Opcodes.V17, Opcodes.ACC_ABSTRACT, type.replace('.', '/'), null, parent.replace('.', '/'), null)
        if (disabled == "") writer.visitAnnotation("Lorg/junit/jupiter/api/Disabled;", true).visitEnd()
        methods.forEach { name ->
            writer.visitMethod(Opcodes.ACC_ABSTRACT, name.filter { it.isLetterOrDigit() }.ifEmpty { "m" }, "()V", null, null).apply {
                if (name == disabled) visitAnnotation("Lorg/junit/jupiter/api/Disabled;", true).visitEnd()
                visitEnd()
            }
        }
        writer.visitEnd()
        classFile(type).apply { parentFile.mkdirs() }.writeBytes(writer.toByteArray())
    }

    private fun classFile(type: String) = File(root, ".gradle/classes/${type.replace('.', '/')}.class")

    private fun find(
        vararg ran: String, sourceRoots: List<String> = emptyList(), skipped: Set<JUnitXmlFailures.Test>? = emptySet(), limitNanos: Long = Long.MAX_VALUE,
    ) = LeftOutTests.find(mapDir, tree(sourceRoots), LeftOutTests.Here(ran.toSet(), skipped), limitNanos)

    private fun tree(sourceRoots: List<String> = emptyList()) = LeftOutTests.Tree(root, sourceRoots, emptyList()) { setOf(File(root, ".gradle/classes")) }

    private fun left(vararg ran: String) = find(*ran)?.let { it.count to it.classes }

    @Test
    fun `another test that ran the changed class is named, and nothing once it ran too`() {
        recorded(row(alphaTest, "dev.Alpha", "dev.AlphaTest"), row(betaTest, "dev.Alpha", "dev.Beta", "dev.BetaTest"))
        assertNull(find(alphaTest), "nothing changed")
        source("Alpha", 2)

        assertEquals(1 to listOf("BetaTest"), left(alphaTest))
        assertEquals(1 to listOf("AlphaTest"), left(betaTest))
        assertNull(find(alphaTest, betaTest))
    }

    @Test
    fun `a change that is no class source says nothing, and beside one that is it takes nothing away`() {
        recorded(row(alphaTest, "dev.Alpha"), row(betaTest, "dev.Alpha"))
        write("src/main/resources/app.properties", "a=2\n")
        assertNull(find(alphaTest))
        source("Alpha", 2)
        assertEquals(1 to listOf("BetaTest"), left(alphaTest))
    }

    @Test
    fun `a commit since the map counts, and an edit counts by what it was when the map was recorded`() {
        source("Beta", 5)
        recorded(row(alphaTest, "dev.Alpha"), row(betaTest, "dev.Beta"))
        assertNull(find(alphaTest), "dirty then, and the same now")
        commit()
        assertNull(find(alphaTest), "the same, committed")
        source("Beta")
        assertEquals(1 to listOf("BetaTest"), left(alphaTest), "back to what the map's commit holds")
        source("Beta", 5)
        source("Alpha", 2)
        commit()
        assertEquals(1 to listOf("AlphaTest"), left(betaTest))
    }

    @Test
    fun `an edit git was told to overlook counts only where the map was recorded with one of that file`() {
        for (mark in listOf("assume-unchanged", "skip-worktree")) {
            recorded(row(alphaTest, "dev.Alpha"), row(betaTest, "dev.Beta"))
            git("update-index", "--$mark", "src/main/java/dev/Beta.java")
            source("Beta", 2)
            assertNull(find(alphaTest), mark)

            recorded(row(alphaTest, "dev.Alpha"), row(betaTest, "dev.Beta"))
            assertNull(find(alphaTest), "$mark: edited then, and the same now")
            source("Beta", 3)
            assertEquals(1 to listOf("BetaTest"), left(alphaTest), mark)
            git("update-index", "--no-$mark", "src/main/java/dev/Beta.java")
            source("Beta")
        }
    }

    @Test
    fun `a deleted source, and one of a source directory of the build's own, count by their paths`() {
        write("src/main/java11/dev/Gamma.java", "package dev;\nclass Gamma { int f() { return 1; } }\n")
        commit()
        recorded(row(alphaTest, "dev.Alpha"), row(betaTest, "dev.Gamma"))
        write("src/main/java11/dev/Gamma.java", "package dev;\nclass Gamma { int f() { return 2; } }\n")
        assertNull(find("x"), "a directory nobody named")
        assertEquals(1, find("x", sourceRoots = listOf("src/main/java11"))?.count)
        alpha.delete()
        assertEquals(1 to listOf("AlphaTest"), left("x"))
    }

    @Test
    fun `a class moved to a new file, a Scala source and an interface count`() {
        write("src/main/kotlin/dev/Shapes.kt", "package dev\nclass Square { fun f() = 1 }\nclass Circle { fun f() = 1 }\n")
        write("src/main/scala/dev/Gauge.scala", "package dev\nclass Gauge { def f = 1 }\n")
        write("src/main/java/dev/Marker.java", "package dev;\npublic interface Marker { int LIMIT = 1; }\n")
        commit()
        fun test(name: String) = "$jupiter/[class:dev.${name}Test]/[method:t()]"
        recorded(*listOf("Circle", "Gauge", "Marker").map { row(test(it), "dev.$it") }.toTypedArray())
        write("src/main/kotlin/dev/Shapes.kt", "package dev\nclass Square { fun f() = 1 }\n")
        write("src/main/kotlin/dev/Round.kt", "package dev\nclass Circle { fun f() = 2 }\n")
        assertEquals(1 to listOf("CircleTest"), left("x"))
        write("src/main/scala/dev/Gauge.scala", "package dev\nclass Gauge { def f = 2 }\n")
        write("src/main/java/dev/Marker.java", "package dev;\npublic interface Marker { int LIMIT = 2; }\n")
        assertEquals(3 to listOf("CircleTest", "GaugeTest", "MarkerTest"), left("x"))
    }

    @Test
    fun `a file whose state at the recording is not known is no change`() {
        recorded(row(alphaTest, "dev.Alpha"), row(betaTest, "dev.Alpha"))
        val snapshot = File(mapDir, WorkingTree.SNAPSHOT_FILE)
        snapshot.writeText(assertNotNull(WorkingTree.inAnotherPlace(snapshot.readText(), emptySet(), setOf("src/main/java/dev/Alpha.java"))))
        assertNull(find(alphaTest))
        source("Alpha", 2)
        assertNull(find(alphaTest))
    }

    private fun test(name: String, method: String) = "$jupiter/[class:dev.$name]/[method:$method]"

    private fun testSource(name: String, body: String = "") = write("src/test/java/dev/$name.java", "package dev;\nclass $name { void t() { $body } }\n")

    @Test
    fun `a test renamed or deleted since the map is not left out, and one its edited class still has is`() {
        listOf("EditedTest", "GoneTest").forEach { testSource(it) }
        commit()
        recorded(
            row(test("EditedTest", "a()"), "dev.Alpha"), row(test("EditedTest", "size(int)"), "dev.Alpha"), row(test("EditedTest", "kept()"), "dev.Alpha"),
            row(test("GoneTest", "a()"), "dev.Alpha"),
        )
        source("Alpha", 2)
        File(root, "src/test/java/dev/GoneTest.java").delete()
        classFile("dev.GoneTest").delete()
        testSource("EditedTest", "int edited;")
        // Its name begins as the old one does.
        compiled("dev.EditedTest", "abc", "size", "kept")

        assertNull(find(test("EditedTest", "abc()"), test("EditedTest", "size(long)"), test("EditedTest", "kept()")), "the whole class ran")
        assertEquals(1 to listOf("EditedTest"), left(test("EditedTest", "abc()"), test("EditedTest", "size(long)")))
        assertEquals(2 to listOf("EditedTest"), left(alphaTest))
    }

    @Test
    fun `a test inherited from an edited class counts while that class has it`() {
        testSource("BaseTest")
        commit()
        recorded(row(test("StoreTest", "old()"), "dev.BaseTest"), row(test("StoreTest", "kept()"), "dev.BaseTest"))
        testSource("BaseTest", "int edited;")
        compiled("dev.BaseTest", "kept", "renamed")
        compiled("dev.StoreTest", parent = "dev.BaseTest")
        assertEquals(1 to listOf("StoreTest"), left(alphaTest))
        assertNull(find(test("StoreTest", "kept()"), test("StoreTest", "renamed()")))
    }

    @Test
    fun `a test class gone from a file of another name is not left out`() {
        write("src/test/kotlin/dev/Tests.kt", "package dev\nclass ATest\nclass BTest\n")
        commit()
        recorded(row(test("ATest", "t()"), "dev.Alpha"), row(test("BTest", "t()"), "dev.Alpha"))
        source("Alpha", 2)
        write("src/test/kotlin/dev/Tests.kt", "package dev\nclass BTest\n")
        classFile("dev.ATest").delete()
        assertEquals(1 to listOf("BTest"), left(alphaTest))
    }

    @Test
    fun `a test the run skipped is not left out, and nested ones of one name are told apart`() {
        fun nested(type: String) = "$jupiter/[class:dev.OuterTest]/[nested-class:$type]/[method:t()]"
        recorded(row(nested("One"), "dev.Alpha"), row(nested("Two"), "dev.Alpha"), row(betaTest, "dev.Alpha"))
        source("Alpha", 2)
        assertEquals(2 to listOf("BetaTest", "OuterTest"), left(nested("One")))
        val skipped = setOf(JUnitXmlFailures.Test("dev.OuterTest\$Two", "t()"), JUnitXmlFailures.Test("dev.BetaTest", "b"))
        assertNull(find(nested("One"), skipped = skipped))
        val byDisplayName = setOf(JUnitXmlFailures.Test("dev.BetaTest", "works on Linux"))
        assertEquals(1, find(nested("One"), skipped = byDisplayName)?.count, "which of BetaTest's it is cannot be told")
        val withoutReport = assertNotNull(find("$jupiter/[class:dev.BetaTest]/[method:other()]", skipped = null))
        assertEquals(2 to listOf("OuterTest"), withoutReport.count to withoutReport.classes)
    }

    @Test
    fun `the skipped tests are those of the run's own report that no round ran`() {
        val reports = File(root, ".gradle/xml").apply { mkdirs() }
        assertNull(JUnitXmlFailures.skipped(reports, 0))
        fun report(name: String, vararg tests: Pair<String, String>) = File(reports, "TEST-$name.xml").writeText(
            tests.joinToString("", "<testsuite>", "</testsuite>") { (test, inside) -> """<testcase name="$test" classname="dev.A">$inside</testcase>""" },
        )
        report("one", "a()" to "<skipped/>", "b()" to "", "c()" to "<failure/>", "d()" to "<skipped/>")
        report("two", "d()" to "")
        assertEquals(setOf(JUnitXmlFailures.Test("dev.A", "a()")), JUnitXmlFailures.skipped(reports, 0))
        assertNull(JUnitXmlFailures.skipped(reports, System.currentTimeMillis() + 60_000), "an earlier run's")
        File(reports, "TEST-three.xml").writeText("<testsuite><testcase")
        assertNull(JUnitXmlFailures.skipped(reports, 0))
    }

    @Test
    fun `a test switched off since the map, or inherited from an edited class of another module, is not counted`() {
        testSource("OffTest")
        testSource("SharedBase")
        commit()
        recorded(row(test("OffTest", "off()"), "dev.Alpha"), row(test("OffTest", "on()"), "dev.Alpha"), row(test("StoreTest", "old()"), "dev.SharedBase"))
        compiled("dev.StoreTest", parent = "dev.SharedBase")
        source("Alpha", 2)
        testSource("OffTest", "int edited;")
        assertEquals(2 to listOf("OffTest"), left(alphaTest))
        compiled("dev.OffTest", "off", "on", disabled = "off")
        assertEquals(1 to listOf("OffTest"), left(alphaTest))
        testSource("SharedBase", "int edited;")
        assertEquals(1 to listOf("OffTest"), left(alphaTest))
        compiled("dev.OffTest", "off", "on", disabled = "")
        assertNull(find(alphaTest))
    }

    @Test
    fun `a test is known by its class and method whatever runs it, and one of no class is not counted`() {
        val rows = "[engine:junit-vintage]/[runner:dev.RowsTest]/[test:%5B1%5D]/[test:checks%5B1%5D(dev.RowsTest)]"
        val suite = "[engine:junit-platform-suite]/[suite:dev.All]/$betaTest"
        val spec = "[engine:spock]/[spec:dev.StoreSpec]/[feature:\$spock_feature_0_0]"
        assertEquals(LeftOutTests.Key("dev.RowsTest", "checks", true), LeftOutTests.Key.of(rows))
        assertEquals(LeftOutTests.Key("dev.PlainTest", "checks", true), LeftOutTests.Key.of("[engine:junit4]/[class:dev.PlainTest]/[method:checks[2]]"))
        assertEquals(LeftOutTests.Key.of(betaTest), LeftOutTests.Key.of(suite))
        assertEquals(LeftOutTests.Key.of(spec), LeftOutTests.Key.of("$spec/[iteration:3]"))
        assertNull(LeftOutTests.Key.of("[engine:cucumber]/[feature:file%3Aa.feature]/[scenario:3]"))
        assertNull(LeftOutTests.Key.of("$jupiter/[class:dev.AlphaTest]"), "a class is no test")

        recorded(row(betaTest, "dev.Alpha"), row(suite, "dev.Alpha"), row(rows, "dev.Alpha"), row(rows.replace("1", "2"), "dev.Alpha"), row(spec, "dev.Alpha"))
        source("Alpha", 2)
        assertEquals(3 to listOf("BetaTest", "RowsTest", "StoreSpec"), left(alphaTest))
        assertNull(find(betaTest, rows.replace("1", "7"), spec))
    }

    @Test
    fun `a nested type's name is not taken for another class's`() {
        source("Config")
        write("src/main/java/dev/Alpha.java", "package dev;\npublic class Alpha {\n    static class Config {}\n}\nclass Helper {}\n")
        commit()
        recorded(row(alphaTest, "dev.Alpha"), row(betaTest, "dev.Config"))
        write("src/main/java/dev/Alpha.java", "package dev;\npublic class Alpha {\n    static class Config { int f; }\n}\nclass Helper {}\n")
        assertEquals(setOf("dev.Alpha", "dev.Helper"), LeftOutTests.changedClasses(mapDir, tree()))
        assertNull(find(alphaTest))
    }

    @Test
    fun `where the map or git cannot say, nothing is said`() {
        val rows = arrayOf(row(alphaTest, "dev.Alpha"), row(betaTest, "dev.Alpha"))
        fun without(what: String, change: (File) -> Unit) {
            source("Alpha")
            recorded(*rows)
            source("Alpha", 2)
            assertEquals(1, find(alphaTest)?.count, what)
            change(mapDir)
            assertNull(find(alphaTest), what)
            mapDir.deleteRecursively()
        }
        without("no map") { it.deleteRecursively() }
        without("no records") { File(it, AgentContract.COVERAGE_FILE).delete() }
        without("another version") { File(it, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("1\n") }
        without("no commit") { File(it, AgentContract.CAPTURE_COMMIT_FILE).delete() }
        without("no such commit") { File(it, AgentContract.CAPTURE_COMMIT_FILE).writeText("0123456789012345678901234567890123456789\n") }
        without("no snapshot") { File(it, WorkingTree.SNAPSHOT_FILE).delete() }
        without("a snapshot cut off") { File(it, WorkingTree.SNAPSHOT_FILE).writeText("yoriwake-worktree-snapshot 1\t1\n") }
        without("records dropped") { File(it, AgentContract.EFFECTIVE_SCOPE_FILE).writeText(EffectiveScope(listOf("*.core.*"), emptyList()).serialize()); File(it, AgentContract.SCOPE_FILE).writeText("dev.\n") }
        without("a line that is no record") { File(it, AgentContract.COVERAGE_FILE).appendText("SUCCESSFUL\t1\tdev.Alpha\n") }
        without("a duration that is none") { File(it, AgentContract.COVERAGE_FILE).appendText("SUCCESSFUL\tx\tdev.Alpha\t$alphaTest\n") }
        source("Alpha")
        recorded(*rows)
        source("Alpha", 2)
        assertNull(find(alphaTest, limitNanos = -1), "too long")
    }

    @Test
    fun `a parameterized test counts once, however many invocations ran or are recorded`() {
        val each = "$jupiter/[class:dev.AlphaTest]/[test-template:each(int)]"
        val template = "$jupiter/[class-template:dev.BetaTest]"
        recorded(
            row("$each/[test-template-invocation:#1]", "dev.Alpha"), row("$each/[test-template-invocation:#2]", "dev.Alpha"),
            row("$template/[class-template-invocation:#1]/[method:b()]", "dev.Alpha"), row("$template/[class-template-invocation:#2]/[method:b()]", "dev.Alpha"),
        )
        source("Alpha", 2)
        assertEquals(1 to listOf("BetaTest"), left("$each/[test-template-invocation:#1]"))
        assertEquals(1 to listOf("AlphaTest"), left("$template/[class-template-invocation:#7]/[method:b()]"))
    }

    @Test
    fun `a class's set-up counts for its recorded tests, and start-up and skipped tests for nobody`() {
        val nested = "$jupiter/[class:dev.OuterTest]/[nested-class:Inner]/[method:c()]"
        recorded(
            row(AgentContract.UNATTRIBUTED_RECORD_ID, "dev.Alpha", outcome = "NONE"),
            setUp("dev.Alpha", of = "$jupiter/[class:dev.BetaTest]"), setUp("dev.Alpha", of = "$jupiter/[class:dev.OuterTest]"),
            setUp("dev.Alpha", of = "$jupiter/[class:dev.OneTest]|$jupiter/[class:dev.TwoTest]"),
            row("$jupiter/[class:dev.OneTest]/[method:o()]", "dev.Beta"),
            row(alphaTest, "dev.Alpha"), row(betaTest, "dev.BetaTest"), row(nested, "dev.OuterTest"),
            row("$jupiter/[class:dev.OffTest]/[method:off()]", "dev.Alpha", outcome = "SKIPPED"),
            row("$jupiter/[class:dev.BetaTestToo]/[method:d()]", "dev.Beta"),
        )
        source("Alpha", 2)
        assertEquals(2 to listOf("BetaTest", "OuterTest"), left(alphaTest))
    }

    @Test
    fun `the closest class comes first, one that did not pass last, and three are named`() {
        fun test(name: String) = "$jupiter/[class:dev.$name]/[method:t()]"
        recorded(
            row(test("Wide"), "dev.A", "dev.Alpha", "dev.C"), row(test("Slow"), "dev.Alpha", nanos = 9), row(test("Close"), "dev.Alpha"),
            row(test("Failed"), "dev.Alpha", outcome = "FAILED"), row("$jupiter/[class:dev.Close]/[method:u()]", "dev.Alpha", "dev.B"), row(alphaTest, "dev.Alpha"),
        )
        source("Alpha", 2)
        val found = assertNotNull(find(alphaTest))
        assertEquals(5 to listOf("Close", "Slow", "Wide", "Failed"), found.count to found.classes)
        assertEquals(
            "[yoriwake] :test: beside the tests that ran here, at least 5 recorded tests ran classes that changed since the map was recorded, " +
                "in Close, Slow, Wide and 1 more class. To let yoriwake choose the tests for the change: ./gradlew :test -Pyoriwake.select. " +
                "Other test tasks are not counted.",
            LeftOutTests.line(":test", found, "./gradlew :test -Pyoriwake.select"),
        )
        assertContains(
            LeftOutTests.line(":test", LeftOutTests.Found(1, emptyList()), "x"),
            "at least 1 recorded test ran classes that changed since the map was recorded. To let",
        )
        assertEquals(listOf(":a-b:test", "':my app:test'", "'it'\\''s'"), listOf(":a-b:test", ":my app:test", "it's").map(LeftOutTests::quoted))
    }

    @Test
    fun `a name that is no class's is not printed`() {
        recorded(row(alphaTest, "dev.Alpha"), row("$jupiter/[class:do this now]/[method:t()]", "dev.Alpha"))
        source("Alpha", 2)
        assertEquals(1 to emptyList(), left(alphaTest))
    }

    @Test
    fun `it matches a class to the change as the selector does`() {
        write("src/main/kotlin/dev/Shapes.kt", "package dev\nfun area() = 1\nclass Square { fun f() = 1 }\n")
        commit()
        val covered = listOf(
            "dev.Alpha", "dev.Alpha\$Inner", "dev.AlphaKt", "dev.Alphabet", "dev.Shapes", "dev.ShapesKt", "dev.ShapesKt\$area\$1", "dev.Square",
            "dev.Square\$Side", "dev.Other\$Square", "dev.Alpha\$Square", "de.Alpha", "dev.Beta", "", "Alpha",
        )
        recorded(*covered.map { row("$jupiter/[class:dev.T]/[method:m${covered.indexOf(it)}()]", "dev.Zero", it) }.toTypedArray())
        source("Alpha", 2)
        write("src/main/kotlin/dev/Shapes.kt", "package dev\nfun area() = 2\nclass Square { fun f() = 1 }\n")

        val changed = assertNotNull(LeftOutTests.changedClasses(mapDir, tree()))
        assertEquals(setOf("dev.Alpha", "dev.Shapes", "dev.Square"), changed)
        // Every one but those it matches ran here, so it finds what the selector matches or says a number that is not.
        val matched = covered - Selector.bytesOnly(covered, changed)
        assertFalse(matched.isEmpty())
        val ids = covered.associateWith { "$jupiter/[class:dev.T]/[method:m${covered.indexOf(it)}()]" }
        assertEquals(matched.size, find()?.count)
        assertNull(find(*matched.map(ids::getValue).toTypedArray()))
    }

    @Test
    fun `a map read in several parts gives each of its lines once`() {
        // Lines of many lengths, so that a part begins within one and at one, and one longer than a block.
        val rows = List(6_000) { row("$jupiter/[class:dev.T${it % 40}]/[method:m$it()]", *Array(it % 23) { at -> "dev.some.longer.name.C$it$at" }, "dev.Alpha") }
        val wide = row("$jupiter/[class:dev.WideTest]/[method:t()]", *Array(60_000) { "dev.some.longer.name.W$it" }, "dev.Alpha")
        for (end in listOf("\n", "")) {
            recorded(*(rows + wide + row(alphaTest, "dev.Alpha")).toTypedArray(), end = end)
            source("Alpha", 2)
            assertEquals(6_001, find(alphaTest)?.count)
            source("Alpha")
        }
        recorded(row(alphaTest, "dev.Alpha"), *rows.toTypedArray(), "no record", *rows.toTypedArray())
        source("Alpha", 2)
        assertNull(find(alphaTest), "a line that is no record, in a part within")
    }
}
