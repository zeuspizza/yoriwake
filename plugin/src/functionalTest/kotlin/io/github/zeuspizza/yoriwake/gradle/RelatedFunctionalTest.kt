package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.report.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `yoriwakeRelated`: [QueryFunctionalTest]'s answer on the console, and the one command that runs it. */
class RelatedFunctionalTest : FunctionalTestSupport() {

    private fun sample(dir: File, vararg extra: Pair<String, String>) {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest, classOrderByName, *extra)
        committed(dir)
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
    }

    private fun related(dir: File, vararg options: String): List<String> =
        runner(dir, "-q", "yoriwakeRelated", *options).build().output.lines().filter { it.startsWith("[yoriwake]") }

    /** The arguments of the one command [lines] name. */
    private fun command(lines: List<String>): List<String> =
        lines.single { it.startsWith("[yoriwake] run: ") }.removePrefix("[yoriwake] run: ./gradlew ").split(" ")

    private fun written(dir: File) = File(dir, ".gradle/yoriwake").walkTopDown().filter { it.name == "query.json" }.toList()

    @Test
    fun `it lists what the query answers against HEAD, writes nothing, and its command runs just that`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(dir)
        changeBeta(dir)
        File(dir, "src/test/java/dev/sample/ZetaTest.java")
            .writeText("package dev.sample;\nclass ZetaTest { @org.junit.jupiter.api.Test void passes() {} }\n")
        git(dir, "add", ".")

        val lines = related(dir)
        // A stored entry answers as the first did.
        assertEquals(lines, related(dir))

        assertEquals("[yoriwake] :test: 1 of 2 known tests related", lines.first())
        assertEquals(listedClasses(queryAnswer(dir, "-Pyoriwake.base=HEAD")), setOf("dev.sample.BetaTest"))
        assertContains(lines[1], "[yoriwake]     dev.sample.BetaTest: 1 (")
        assertTrue(lines.any { "may run more: " in it && it.endsWith(": dev.sample.ZetaTest") }, "$lines")
        assertEquals(listOf(":test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD"), command(lines))
        assertEquals(emptyList(), written(dir))

        runner(dir, *command(lines).toTypedArray()).build()
        assertEquals(setOf("dev.sample.BetaTest", "dev.sample.ZetaTest"), ranTests(dir))
    }

    @Test
    fun `a commit no recording has seen is in the list, and a base that is given is the one compared with`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(dir)
        changeBeta(dir)
        commit(dir, "never tested")

        assertTrue(related(dir).any { "dev.sample.BetaTest" in it })
        assertContains(command(related(dir, "-Pyoriwake.base=HEAD~1")), "-Pyoriwake.base='HEAD~1'")
    }

    @Test
    fun `one command runs the tasks of every project, those without the plugin too, and leaves out the one no test of which is reached`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        val plain = minimalBuild.lines().filterNot { "yoriwake" in it || "jacoco" in it }.joinToString("\n")
        fun of(name: String, vararg files: Pair<String, String>) = files.map { (path, text) -> "$name/$path" to text }.toTypedArray()
        build(
            dir, "build.gradle.kts" to "",
            *of("a", "build.gradle.kts" to minimalBuild, oneClass, oneTest), *of("b", "build.gradle.kts" to minimalBuild, secondClass, secondTest),
            *of("plain", "build.gradle.kts" to plain, oneClass, oneTest), *of("c", "build.gradle.kts" to minimalBuild, secondClass, secondTest),
        )
        File(dir, "settings.gradle.kts").appendText("\ninclude(\"a\", \"b\", \"c\", \"plain\")\n")
        committed(dir)
        runner(dir, "test").build()
        changeBeta(File(dir, "b"))
        File(dir, "c/build.gradle.kts").appendText("\n// edited\ntasks.test { environment(\"TOUCHED\", \"1\"); ignoreFailures = true }\n")

        val lines = related(dir)

        assertContains(lines, "[yoriwake] :a:test: 0 of 1 known tests related")
        assertTrue(lines.any { it.startsWith("[yoriwake] :c:test: every test runs: ") }, "$lines")
        assertEquals(listOf(":b:test", ":c:test", ":plain:test"), command(lines).filter { it.startsWith(":") })
        assertContains(lines, "[yoriwake] :c:test: a failing test does not fail this build")
        assertContains(lines, "[yoriwake] :plain:test: every test runs: yoriwake does not watch it")
        assertEquals(1, lines.count { it.startsWith("[yoriwake] run: ") })
        assertEquals(lines.last(), lines.single { it.startsWith("[yoriwake] run: ") })
    }

    @Test
    fun `a task left out of the build runs in full, and an included build's is named from the build that was started`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(dir)
        changeBeta(dir)
        val out = related(dir, "-x", "yoriwakeRelatedTest")
        assertContains(out, "[yoriwake] :test: every test runs: this build made no answer for it")
        assertContains(command(out), ":test")

        val outer = File(root, "outer").apply { mkdirs() }
        File(outer, "settings.gradle.kts").writeText("rootProject.name = \"outer\"\nincludeBuild(\"../project\")\n")
        val lines = runner(outer, "-q", ":project:yoriwakeRelated").build().output.lines().filter { it.startsWith("[yoriwake]") }
        assertContains(command(lines), ":project:test")
    }

    @Test
    fun `a list that reaches no test names no command, and a query beside it still writes its answer`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(dir)
        File(dir, "src/main/java/dev/sample/Unused.java").writeText("package dev.sample;\nclass Unused {}\n")

        val lines = runner(dir, "yoriwakeRelated", "yoriwakeQuery").build().output.lines()

        assertContains(lines, "[yoriwake] :test: 0 of 2 known tests related")
        assertContains(lines, "[yoriwake] no test to run")
        assertFalse(lines.any { it.startsWith("[yoriwake] run: ") }, "$lines")
        assertEquals(1, written(dir).size)
    }

    /** With a class of its own in it, which is no changed class beside it. */
    private fun unused(body: Int) =
        "package dev.sample;\npublic class Unused {\n    public int plain() {\n        return $body;\n    }\n    static class Part {\n        int two() { return 2; }\n    }\n}\n"

    /** `state reason executingTests runEffect runEffectReason` of the class [name] in the answer of [task], without those that are null. */
    private fun judged(dir: File, name: String, vararg options: String, task: String = ":test"): String? {
        val out = File(dir.parentFile, "answers").apply { deleteRecursively() }
        runner(dir, "yoriwakeQuery", "--output-dir=${out.path}", *options).build()
        val answer = out.listFiles()!!.map { Json.parse(it.readText()) as Map<*, *> }.single { it["task"] == task }
        return (answer["changedCode"] as List<*>?)?.map { it as Map<*, *> }?.singleOrNull { it["class"] == name }
            ?.let { listOfNotNull(it["state"], it["reason"], (it["executingTests"] as Number).toInt(), it["runEffect"], it["runEffectReason"]).joinToString(" ") }
    }

    private fun assertJudged(expected: String, actual: String?) = assertTrue(actual?.startsWith("$expected ") == true, "expected $expected, was $actual")

    private fun uncovered(lines: List<String>) = lines.filter { "changed classes no recorded" in it || " in src/main/" in it || " in lib/" in it || "which lines" in it }

    @Test
    fun `a changed class no recorded test executes is named, until a test may run it`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        // A test runs another class's nested one of the same simple name.
        sample(
            dir, "src/main/java/dev/sample/Unused.java" to unused(1),
            "src/main/java/dev/sample/Holder.java" to "package dev.sample;\npublic class Holder {\n    public static class Unused {\n        public int one() { return 1; }\n    }\n}\n",
            "src/test/java/dev/sample/HolderTest.java" to "package dev.sample;\nclass HolderTest { @org.junit.jupiter.api.Test void runs() { new Holder.Unused().one(); } }\n",
        )
        changeBeta(dir)
        assertEquals(emptyList(), uncovered(related(dir)), "a test runs all that changed")
        File(dir, "src/main/java/dev/sample/Unused.java").writeText(unused(2))

        val lines = uncovered(related(dir))
        assertEquals(3, lines.size, "$lines")
        assertTrue(lines[0].startsWith("[yoriwake] changed classes no recorded test executes (map at ") && lines[0].endsWith("): 1"), lines[0])
        assertEquals("[yoriwake]     dev.sample.Unused in src/main/java/dev/sample/Unused.java", lines[1])
        val report = lines[2].removePrefix("[yoriwake]     which lines: ./gradlew ").split(" ")
        runner(dir, *report.toTypedArray()).build()
        assertContains(File(dir, "build/reports/yoriwake/changed-coverage.json").readText(), "class-not-executed")
        assertEquals("executed 1 reached", judged(dir, "dev.sample.Beta"))
        assertJudged("class-not-executed 0", judged(dir, "dev.sample.Unused"))
        assertEquals(null, judged(dir, "dev.sample.Unused.Part") ?: judged(dir, "dev.sample.Unused\$Part"))
        assertEquals(emptyList(), uncovered(related(dir, "--test-task=test")), "another test task may run it")

        // A full run says it too, and why it is one.
        val script = File(dir, "build.gradle.kts").readText()
        File(dir, "build.gradle.kts").writeText(script + "\ntasks.test { environment(\"TOUCHED\", \"1\") }\n")
        assertEquals(3, uncovered(related(dir)).size)
        assertEquals("class-not-executed 0 runs-everything build-edit-inputs-changed", judged(dir, "dev.sample.Unused"))
        File(dir, "build.gradle.kts").writeText(script)

        val test = File(dir, "src/test/java/dev/sample/UnusedTest.java")
        test.writeText("package dev.sample;\nclass UnusedTest { @org.junit.jupiter.api.Test void runs() {} }\n")
        assertEquals(emptyList(), uncovered(related(dir)), "the new test may run it")
        assertJudged("unjudged tests-changed 0", judged(dir, "dev.sample.Unused"))
        // Once recorded, the test is known, though the branch still adds it.
        commit(dir, "a test that runs nothing")
        runner(dir, "test").build()
        assertJudged("class-not-executed 0", judged(dir, "dev.sample.Unused", "-Pyoriwake.base=HEAD~1"))
        assertJudged("executed 1", judged(dir, "dev.sample.Beta", "-Pyoriwake.base=HEAD~1"))

        File(dir, secondTest.first).delete()
        assertJudged("unjudged tests-changed 1", judged(dir, "dev.sample.Beta", "-Pyoriwake.base=HEAD~1"))
        File(dir, ".gradle/yoriwake").deleteRecursively()
        assertEquals(null, judged(dir, "dev.sample.Unused", "-Pyoriwake.base=HEAD~1"))
        assertEquals(emptyList(), uncovered(related(dir, "-Pyoriwake.base=HEAD~1")))
    }

    @Test
    fun `a class another project's test executes is not called uncovered, nor one that project was recorded with since`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        val depends = "\ndependencies { implementation(project(\":lib\")) }\n"
        // Off the JUnit Platform every test runs, and the map is recorded all the same.
        val junit4 = minimalBuild.replace("tasks.test { useJUnitPlatform() }", "dependencies { testImplementation(\"junit:junit:4.13.2\") }")
        build(
            dir, "build.gradle.kts" to "", "lib/build.gradle.kts" to minimalBuild, "app/build.gradle.kts" to minimalBuild + depends,
            "lib/${secondClass.first}" to secondClass.second, "lib/src/main/java/dev/sample/Unused.java" to unused(1),
            "lib/${oneClass.first}" to oneClass.second, "lib/${oneTest.first}" to oneTest.second, "app/${secondTest.first}" to secondTest.second,
            "old/build.gradle.kts" to junit4, "old/src/test/java/dev/sample/OldTest.java" to "package dev.sample;\npublic class OldTest { @org.junit.Test public void runs() {} }\n",
            "empty/build.gradle.kts" to minimalBuild,
        )
        File(dir, "settings.gradle.kts").appendText("\ninclude(\"lib\", \"app\", \"old\", \"empty\")\n")
        committed(dir)
        runner(dir, "test").build()
        val lib = File(dir, "lib")
        changeBeta(lib)
        assertJudged("class-not-executed 0", judged(dir, "dev.sample.Beta", task = ":lib:test"))
        assertJudged("executed 1", judged(dir, "dev.sample.Beta", task = ":app:test"))
        assertEquals(emptyList(), uncovered(related(dir)))

        File(lib, "src/main/java/dev/sample/Unused.java").writeText(unused(2))
        assertEquals("[yoriwake]     dev.sample.Unused in lib/src/main/java/dev/sample/Unused.java", uncovered(related(dir)).getOrNull(1))
        val alone = runner(dir, "-q", ":lib:yoriwakeRelated").build().output.lines()
        assertEquals(emptyList(), uncovered(alone), "no other project was asked")
        val old = File(dir, "old/src/test/java/dev/sample/OldTest.java")
        val before = old.readText()
        old.writeText(before.replace("{}", "{ int i = 1; }"))
        assertEquals(emptyList(), uncovered(related(dir)), "a test of another project changed, and may run it now")
        old.writeText(before)

        // The app's map holds the edit already, so its answer has no entry for a class its test executed.
        commit(dir, "edited")
        runner(dir, ":app:test").build()
        assertJudged("class-not-executed 0", judged(dir, "dev.sample.Beta", "-Pyoriwake.base=HEAD", task = ":lib:test"))
        assertEquals(emptyList(), uncovered(related(dir)))
    }
}
