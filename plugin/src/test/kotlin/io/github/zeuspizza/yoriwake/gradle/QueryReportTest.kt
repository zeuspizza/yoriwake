package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.select.QueryAnswer
import io.github.zeuspizza.yoriwake.agent.select.Verdict
import io.github.zeuspizza.yoriwake.gradle.bytecode.QueryScan
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.QueryInputs
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCode
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCoverage
import io.github.zeuspizza.yoriwake.gradle.report.Json
import io.github.zeuspizza.yoriwake.gradle.report.QueryHtml
import io.github.zeuspizza.yoriwake.gradle.report.QueryReport
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `query.json` and what feeds it. The answer's one unforgivable shape is one narrower than the run:
 * a full run read as no tests, an input dropped, or a pin tag the scan did not look for.
 */
class QueryReportTest {

    @TempDir
    lateinit var dir: File

    private fun answer(fullRun: Boolean, tests: List<QueryAnswer.Test> = emptyList(), unresolved: List<String> = emptyList(), limit: Int? = null) =
        QueryReport.Answer(
            task = ":test", pluginVersion = "1.0.0", runCommand = "./gradlew :test -Pyoriwake.select",
            fullRun = fullRun, inputs = QueryReport.Inputs(unresolved = unresolved), tests = tests, limit = limit,
        )

    @Test
    fun `a full run carries no list at all, so nothing can read it as no tests`() {
        val json = answer(fullRun = true).toJson()

        assertContains(json, "\"run\": \"everything\"")
        assertFalse("\"tests\"" in json, json)
        assertContains(json, "\"complete\": true")
    }

    @Test
    fun `what was not judged is absent, and no changed class is an empty list`() {
        fun json(code: List<ChangedCode.Entry>?) =
            QueryReport.Answer(task = ":test", pluginVersion = "1", runCommand = "", fullRun = true, changedCode = code).toJson()
        assertFalse("changedCode" in json(null))
        assertEquals(emptyList<Any>(), (Json.parse(json(emptyList())) as Map<*, *>)["changedCode"])
        val one = ChangedCode.Entry("a.A", listOf("src/A.java"), ChangedCoverage.State.CLASS_NOT_EXECUTED, runEffect = QueryHtml.State.UNTESTED)
        assertEquals("class-not-executed", (((Json.parse(json(listOf(one))) as Map<*, *>)["changedCode"] as List<*>).single() as Map<*, *>)["state"])
    }

    @Test
    fun `a narrowed answer with nothing to add is complete`() {
        val json = answer(fullRun = false).toJson()

        assertContains(json, "\"run\": \"selected\"")
        assertContains(json, "\"tests\": []")
        assertContains(json, "\"complete\": true")
    }

    @Test
    fun `an unresolved class leaves even a full run open`() {
        val json = answer(fullRun = true, unresolved = listOf("a.Nope")).toJson()

        assertContains(json, "\"complete\": false")
        assertContains(json, "a.Nope")
    }

    @Test
    fun `a cut list says so and still counts every test`() {
        val tests = (1..3).map { QueryAnswer.Test("[engine:e]/[class:a.T]/[method:m$it()]", "a.T", Verdict.REACHES_CHANGE, "reaches-change") }

        val json = answer(fullRun = false, tests = tests, limit = 2).toJson()

        assertContains(json, "\"selected\": 3")
        assertContains(json, "\"truncated\": true")
        assertEquals(2, Regex("\"id\"").findAll(json).count())
        assertContains(json, "\"complete\": false")
    }

    @Test
    fun `an answer that lists a TestNG test on the Platform says the tests it depends on run too`() {
        fun open(platform: Boolean, engine: String) = QueryReport.openBecause(
            platform, classGranularity = false,
            listOf(QueryAnswer.Test("[engine:$engine]/[class:a.T]/[method:m()]", "a.T", Verdict.REACHES_CHANGE, "reaches-change")),
        )

        assertContains(open(platform = true, "testng").single(), "TestNG tests a listed one depends on")
        assertEquals(emptyList(), open(platform = true, "junit-jupiter"))
        assertContains(open(platform = false, "testng").single(), "does not run on the JUnit Platform")
    }

    @Test
    fun `classes resolve to their sources in any project, and an unknown one is named`() {
        File(dir, "lib/src/main/java/a").mkdirs()
        File(dir, "lib/src/main/java/a/Foo.java").writeText("")
        File(dir, "app/src/main/kotlin/a").mkdirs()
        File(dir, "app/src/main/kotlin/a/Bar.kt").writeText("")

        val resolved = QueryInputs.resolve(
            dir, listOf("lib/src/main/java", "app/src/main/kotlin"), listOf("README.md"),
            listOf("a.Foo\$Inner", "a.BarKt", "a.Nope"), null, ChangeDetection.Runner { null },
        )

        assertEquals(listOf("README.md", "lib/src/main/java/a/Foo.java", "app/src/main/kotlin/a/Bar.kt"), resolved.paths)
        assertEquals(listOf("a.Nope"), resolved.inputs.unresolved)
    }

    @Test
    fun `a patch adds both sides of a rename and of a plain diff`() {
        val patch = """
            diff --git a/src/Old.java b/src/New.java
            similarity index 90%
            rename from src/Old.java
            rename to src/New.java
            --- a/src/Old.java
            +++ b/src/New.java
            diff --git a/docs/a b.md b/docs/a b.md
            --- /dev/null
            +++ b/docs/a b.md
        """.trimIndent()

        assertEquals(listOf("src/Old.java", "src/New.java", "docs/a b.md"), QueryInputs.patchPaths(patch))
    }

    @Test
    fun `the tag scan finds a tag in a jar and ignores the agent's own`() {
        val jar = File(dir, "tags.jar")
        JarOutputStream(jar.outputStream()).use {
            it.putNextEntry(JarEntry("a/Base.class"))
            it.write("....yoriwake-always-run....".toByteArray())
        }
        val agent = File(dir, "agent.jar").apply { jar.copyTo(this) }

        assertEquals(listOf("yoriwake-always-run"), QueryScan.tags(listOf(jar), { false }).found)
        assertTrue(QueryScan.tags(listOf(agent), { it == agent }).found.isEmpty())
        assertNotNull(QueryScan.tags(listOf(jar), { false }, budget = 0).incomplete)
        assertNull(QueryScan.tags(listOf(jar), { false }).incomplete)
    }

    @Test
    fun `test classes leave out anonymous classes`() {
        val out = File(dir, "classes").apply { mkdirs() }
        listOf("a/FooTest.class", "a/FooTest\$1.class", "a/FooTest\$Nested.class").forEach {
            File(out, it).apply { parentFile.mkdirs() }.writeBytes(ByteArray(0))
        }

        assertEquals(listOf("a.FooTest", "a.FooTest\$Nested"), QueryScan.testClasses(listOf(out)))
    }

    @Test
    fun `each thing only the run can decide leaves the answer open`() {
        fun reasons(alsoRuns: QueryReport.AlsoRuns = QueryReport.AlsoRuns(), mode: String = "safe", open: List<String> = emptyList(), unedited: List<String> = emptyList()) =
            QueryReport.Answer(
                task = ":test", pluginVersion = "1", runCommand = "x", fullRun = false, mode = mode, alsoRuns = alsoRuns,
                openBecause = open, inputs = QueryReport.Inputs(unedited = unedited),
            ).incompleteReasons

        assertTrue(reasons().isEmpty())
        listOf(
            reasons(QueryReport.AlsoRuns(notInMapClasses = listOf("a.New"))),
            reasons(QueryReport.AlsoRuns(changedTestClasses = listOf("a.OldTest"))),
            reasons(QueryReport.AlsoRuns(partlyRecordedClasses = listOf("a.MixedTest"))),
            reasons(QueryReport.AlsoRuns(alwaysRunPatterns = listOf("*Smoke*"))),
            reasons(QueryReport.AlsoRuns(tags = listOf("yoriwake-always-run"))),
            reasons(QueryReport.AlsoRuns(tagScanIncomplete = "too big")),
            reasons(QueryReport.AlsoRuns(scopedDependsOn = listOf("/docker/**{*IT}"))),
            reasons(mode = "optimistic"),
            reasons(open = listOf("a JUnit 4 runner runs whole classes")),
            reasons(unedited = listOf("src/main/java/A.java")),
        ).forEach { assertEquals(1, it.size, it.toString()) }
    }

    @Test
    fun `the fields the MCP server reads are where it reads them`() {
        val narrowed = QueryReport.Answer(
            task = ":test", pluginVersion = "1.2.3", runCommand = "./gradlew :test -Pyoriwake.select", fullRun = false,
            inputs = QueryReport.Inputs(unresolved = listOf("a.Nope")),
            tests = listOf(QueryAnswer.Test("[engine:junit-jupiter]/[class:a.FooTest]/[method:t()]", "a.FooTest", Verdict.REACHES_CHANGE, "own-class-changed")),
        )
        @Suppress("UNCHECKED_CAST")
        val json = groovy.json.JsonSlurper().parseText(narrowed.toJson()) as Map<String, Any?>

        assertEquals(":test", json["task"])
        assertEquals("1.2.3", json["pluginVersion"])
        assertEquals("selected", json["run"])
        assertEquals(false, json["complete"])
        assertTrue((json["incompleteReasons"] as List<*>).isNotEmpty())
        assertEquals(listOf("a.Nope"), (json["inputs"] as Map<*, *>)["unresolved"])
        assertEquals("./gradlew :test -Pyoriwake.select", json["runCommand"])
        assertEquals(1, (json["tests"] as List<*>).size)
        @Suppress("UNCHECKED_CAST")
        val everything = groovy.json.JsonSlurper().parseText(answer(fullRun = true).toJson()) as Map<String, Any?>
        assertEquals("everything", everything["run"])
        assertFalse("tests" in everything)
    }

    @Test
    fun `a request file reads back as the server wrote it, and a cut one is refused`() {
        val request = File(dir, "request.properties")
        val properties = java.util.Properties().apply {
            setProperty("files", "src/a b.java\nsrc/c=d.java")
            setProperty("classes", "")
            setProperty("outputDir", "/tmp/out: x")
        }
        // Closed, or Windows cannot delete the temporary directory.
        request.writer().use { properties.store(it, null) }
        request.appendText("#end\n")

        val read = QueryInputs.readRequest(request)

        assertEquals(listOf("src/a b.java", "src/c=d.java"), QueryInputs.requestList(read, "files"))
        assertTrue(QueryInputs.requestList(read, "classes").isEmpty())
        assertEquals("/tmp/out: x", read.getProperty("outputDir"))
        request.writeText(request.readText().removeSuffix("#end\n"))
        assertTrue(runCatching { QueryInputs.readRequest(request) }.isFailure)
    }

    @Test
    fun `the tag scan reads class directories, and says so when it cannot read an entry`() {
        val classes = File(dir, "classes/a").apply { mkdirs() }
        File(classes, "Base.class").writeBytes("..yoriwake-depends-on:x..".toByteArray())
        val broken = File(dir, "broken.jar").apply { writeText("not a zip") }

        assertEquals(listOf("yoriwake-depends-on:"), QueryScan.tags(listOf(File(dir, "classes")), { false }).found)
        assertNotNull(QueryScan.tags(listOf(broken), { false }).incomplete)
    }

    @Test
    fun `test classes leave out synthetic classes`() {
        val out = File(dir, "synthetic").apply { mkdirs() }
        fun write(name: String, access: Int) {
            val writer = org.objectweb.asm.ClassWriter(0)
            writer.visit(org.objectweb.asm.Opcodes.V11, access, name, null, "java/lang/Object", null)
            writer.visitEnd()
            File(out, "$name.class").apply { parentFile.mkdirs() }.writeBytes(writer.toByteArray())
        }
        write("a/RealTest", org.objectweb.asm.Opcodes.ACC_PUBLIC)
        write("a/Made", org.objectweb.asm.Opcodes.ACC_PUBLIC or org.objectweb.asm.Opcodes.ACC_SYNTHETIC)

        assertEquals(listOf("a.RealTest"), QueryScan.testClasses(listOf(out)))
    }

    @Test
    fun `variants are named by their flags in one order, and a flag no query decides is refused`() {
        val parsed = QueryReport.Variant.parse("default, narrowLineOnlyChanges+narrowDependencies,optimistic,narrowDependencies+narrowLineOnlyChanges")

        assertEquals(listOf("default", "narrowDependencies+narrowLineOnlyChanges", "optimistic"), parsed.map { it.name })
        assertTrue(parsed[1].narrowDependencies && parsed[1].narrowLineOnlyChanges && !parsed[1].optimistic)
        val refused = runCatching { QueryReport.Variant.parse("default,isolatedCapture") }.exceptionOrNull()
        assertContains(refused?.message.orEmpty(), "isolatedCapture is not a setting a query decides")
    }

    @Test
    fun `the flags are optimistic mode then each setting judged from the maps, and each sets its own field`() {
        assertEquals(
            listOf(
                "optimistic", "looseSourcesUnread", "narrowDependencies", "narrowLineOnlyChanges", "narrowPlainRunners", "testWrittenPathsUnread",
                "pathIgnoreDefaults", "pathIgnoreNodeStrict",
            ),
            QueryReport.Variant.FLAGS,
        )
        QueryReport.Variant.FLAGS.forEach { flag ->
            val variant = QueryReport.Variant.parse(flag).single()
            val fields = mapOf(
                "optimistic" to variant.optimistic, "narrowDependencies" to variant.narrowDependencies,
                "narrowLineOnlyChanges" to variant.narrowLineOnlyChanges, "narrowPlainRunners" to variant.narrowPlainRunners,
                "testWrittenPathsUnread" to variant.testWrittenPathsUnread, "looseSourcesUnread" to variant.looseSourcesUnread,
            )
            val set = fields.filterValues { it }.keys.toList() + variant.closing
            assertEquals(listOf(flag), set, "the fields $flag sets")
        }
        val base = SettingSnapshot.DEFAULTS
        val unread = QueryReport.Variant.parse("testWrittenPathsUnread").single()
        assertTrue(unread.setsPathIgnore && unread.values(base)[SettingsCatalog.testWrittenPathsUnread])
        assertTrue(unread.values(base)[SettingsCatalog.pathIgnoreDefaults])
        val loose = QueryReport.Variant.parse("looseSourcesUnread").single()
        assertTrue(loose.setsPathIgnore && loose.values(base)[SettingsCatalog.looseSourcesUnread] && !loose.values(base)[SettingsCatalog.testWrittenPathsUnread])
        val swapped = QueryReport.Variant.parse("narrowPlainRunners+optimistic").single()
        assertEquals("optimistic+narrowPlainRunners", swapped.name)
        assertTrue(swapped.optimistic && swapped.narrowPlainRunners && !swapped.narrowDependencies && !swapped.narrowLineOnlyChanges)
        assertEquals(
            "isolatedCapture is not a setting a query decides; these are: optimistic, looseSourcesUnread, narrowDependencies, narrowLineOnlyChanges, narrowPlainRunners, testWrittenPathsUnread, pathIgnoreDefaults, pathIgnoreNodeStrict",
            runCatching { QueryReport.Variant.parse("isolatedCapture") }.exceptionOrNull()?.message,
        )
    }

    @Test
    fun `a variant that runs everything carries no list, and every answer names its variants`() {
        val answer = QueryReport.Answer(
            task = ":test", pluginVersion = "1", runCommand = "x", fullRun = true, reason = "why",
            variants = linkedMapOf(
                "default" to QueryReport.VariantAnswer.everything("map-unusable", "why"),
                "optimistic" to QueryReport.VariantAnswer(false, null, null, known = 3, tests = listOf("[engine:e]/[class:a.T]/[method:m()]")),
            ),
        )

        val json = answer.toJson()

        assertContains(json, "\"default\": { \"fullRun\": true, \"fullRunKind\": \"map-unusable\", \"reason\": \"why\", \"known\": 0 }")
        assertContains(json, "\"optimistic\": { \"fullRun\": false, \"fullRunKind\": null, \"reason\": null, \"known\": 3, \"selected\": 1, \"tests\": [\"[engine:e]/[class:a.T]/[method:m()]\"]")
        assertFalse("\"variants\"" in QueryReport.Answer(task = ":test", pluginVersion = "1", runCommand = "x", fullRun = true).toJson())
    }

    @Test
    fun `the classes to mutate are the module's own of the changed files, as the selection tells them`() {
        val main = File(dir, "main").apply { mkdirs() }
        listOf("a/Alpha", "a/Alpha\$1", "a/Alpha\$Part", "a/AlphaKt", "a/AlphaBeta", "a/Gamma", "a/package-info").forEach {
            File(main, "$it.class").apply { parentFile.mkdirs() }.writeBytes(ByteArray(0))
        }

        // Of `a.Elsewhere`, another module's, this one holds no class.
        val own = QueryReport.ownChangedClasses(listOf(main, File(dir, "absent")), setOf("a.Alpha", "a.Elsewhere"))

        assertEquals(listOf("a.Alpha", "a.Alpha\$1", "a.Alpha\$Part", "a.AlphaKt"), own)
        fun json(fullRun: Boolean) = QueryReport.Answer(
            task = ":test", pluginVersion = "1", runCommand = "x", fullRun = fullRun, mutableClasses = own, narrowings = listOf("optimistic"),
        ).toJson()
        assertContains(json(fullRun = false), "\"mutableClasses\": [\"a.Alpha\", ")
        assertContains(json(fullRun = false), "\"narrowings\": [\"optimistic\"]")
        assertFalse("mutableClasses" in json(fullRun = true), "a full run lists no test, so it names no class they were listed for")
    }
}
