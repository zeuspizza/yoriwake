package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.report.Json
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** What `yoriwakeChangedCoverage` says of a change's lines, after a run that recorded it and after one that did not. */
class ChangedCoverageFunctionalTest : FunctionalTestSupport() {

    private val main = "src/main/java/dev/sample"
    private val tests = "src/test/java/dev/sample"

    private val calculator = "$main/Calculator.java" to """
        package dev.sample;
        public class Calculator {
            public int divide(int a, int b) {
                return a / b;
            }
            public int triple(int n) {
                return n * 3;
            }
        }
    """.trimIndent()

    private val unused = "$main/Unused.java" to """
        package dev.sample;
        public class Unused {
            public int plain() {
                return 7;
            }
        }
    """.trimIndent()

    private fun test(name: String, body: String) = "$tests/$name.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.*;
        class $name {
            @Test void works() { $body }
        }
    """.trimIndent()

    private val divides = test("CalculatorTest", "assertEquals(2, new Calculator().divide(4, 2));")

    /** The guard no test takes, on lines 4 to 6. */
    private val guarded = calculator.second.replace(
        "return a / b;", "if (b == 0) {\n            return 0;\n        }\n        return a / b;",
    )

    private fun mapDir(dir: File) = File(dir, ".gradle/yoriwake").listFiles()!!.single { it.name.startsWith("test-") }

    private fun report(dir: File, vararg args: String, fails: Boolean = false): Pair<String, Map<*, *>> {
        val run = runner(dir, "yoriwakeChangedCoverage", "-Pyoriwake.base=main", *args)
        val output = (if (fails) run.buildAndFail() else run.build()).output
        return output to Json.parse(File(dir, "build/reports/yoriwake/changed-coverage.json").readText()) as Map<*, *>
    }

    private fun module(report: Map<*, *>, name: String = ":") = (report["modules"] as List<*>).map { it as Map<*, *> }.single { it["module"] == name }

    /** `state[/reason] [now] lines` of each claim about the file named [name]. */
    private fun claims(report: Map<*, *>, name: String, module: String = ":"): Set<String> =
        files(report, module).filter { (it["path"] as String).endsWith("/$name.java") || (it["path"] as String).endsWith("/$name.kt") }
            .flatMap { it["claims"] as List<*> }.map { it as Map<*, *> }
            .mapTo(HashSet()) { claim ->
                listOfNotNull(claim["state"], claim["reason"], "now".takeIf { claim["atHead"] == true }, claim["lines"]).joinToString(" ")
            }

    private fun files(report: Map<*, *>, module: String = ":") = (module(report, module)["files"] as List<*>).map { it as Map<*, *> }

    private fun verdict(report: Map<*, *>, module: String = ":") = (module(report, module)["gate"] as Map<*, *>?)?.get("verdict")

    /** Everything so far on `main`, and a branch checked out. */
    private fun branched(dir: File, vararg sources: Pair<String, String>) {
        build(dir, *sources)
        ignoreBuildOutputs(dir)
        git(dir, "init", "-b", "main")
        commit(dir, "base")
        git(dir, "checkout", "-b", "topic")
    }

    private fun write(dir: File, vararg sources: Pair<String, String>) {
        sources.forEach { (path, text) -> File(dir, path).apply { parentFile.mkdirs() }.writeText(text) }
        commit(dir, "change")
    }

    @Test
    fun `the gate fails for a changed line no test executes and passes once one does`(@TempDir dir: File) {
        branched(dir, "build.gradle.kts" to minimalBuild, calculator, unused, divides)
        write(dir, calculator.first to guarded, unused.first to unused.second.replace("7", "8"))
        val gate = "-Pyoriwake.maxUncoveredChangedLines=0"
        runner(dir, "test").build()

        val (output, first) = report(dir, gate, fails = true)
        assertEquals(setOf("executed now 4", "not-executed now 5"), claims(first, "Calculator"))
        assertEquals(setOf("class-not-executed now 4"), claims(first, "Unused"))
        assertEquals("failed", verdict(first))
        assertContains(output, "$main/Calculator.java:5 (not-executed)")
        assertContains(output, "$main/Unused.java:4 (class-not-executed)")
        assertContains(File(dir, "build/reports/yoriwake/changed-coverage.md").readText(), "**Coverage gate: failed.**")
        assertNull(verdict(report(dir).second), "without a threshold there is no gate")
        assertEquals("passed", verdict(report(dir, "-Pyoriwake.maxUncoveredChangedLines=2").second))

        write(dir, test("GuardTest", "assertEquals(0, new Calculator().divide(4, 0)); assertEquals(8, new Unused().plain());"))
        assertEquals("not-evaluated", verdict(report(dir, gate).second), "the map is of an older commit")
        runner(dir, "test").build()
        val passed = report(dir, gate).second
        assertEquals(setOf("executed now 4-5"), claims(passed, "Calculator"))
        assertEquals("passed", verdict(passed))

        // An edit nobody committed is not what was recorded.
        File(dir, calculator.first).appendText("\n// edited\n")
        assertEquals("not-evaluated", verdict(report(dir, gate).second))

        assertTrue(File(dir, ".gradle/yoriwake").deleteRecursively())
        val without = report(dir, gate).second
        assertEquals("not-judged" to "not-evaluated", without["status"] to verdict(without))
        val refused = runner(dir, "yoriwakeChangedCoverage", "-Pyoriwake.maxUncoveredChangedLines=ten").buildAndFail().output
        assertContains(refused, "-Pyoriwake.maxUncoveredChangedLines is 'ten'")
    }

    @Test
    fun `a map recorded before the change leaves claims of the recorded commit, which no gate counts`(@TempDir dir: File) {
        branched(dir, "build.gradle.kts" to minimalBuild, calculator, unused, divides)
        runner(dir, "test").build()
        write(
            dir,
            calculator.first to guarded.replace("return n * 3;", "return n * 4;").replace("public int triple", "public int half(int n) { return n / 2; }\n    public int triple"),
            unused.first to unused.second.replace("7", "8"), "$main/Fresh.java" to "package dev.sample;\nclass Fresh {\n    int one() { return 1; }\n}\n",
        )

        val narrowed = report(dir, "-Pyoriwake.maxUncoveredChangedLines=0").second
        assertEquals(
            setOf("unjudged method-entered 4-5", "unjudged new-since-recording 9", "method-not-entered 11"), claims(narrowed, "Calculator"),
        )
        assertEquals(setOf("class-not-executed 4"), claims(narrowed, "Unused"))
        assertEquals(setOf("unjudged new-since-recording 2-3"), claims(narrowed, "Fresh"))
        assertEquals("not-evaluated", verdict(narrowed))
        val reached = files(narrowed).single { (it["path"] as String).endsWith("Calculator.java") }["classes"].toString()
        assertContains(reached, "count=1")
        assertContains(reached, "[class:dev.sample.CalculatorTest]/[method:works()]")
        assertEquals(emptyList<Any>(), files(narrowed).single { (it["path"] as String).endsWith("Fresh.java") }["classes"])

        // A test edited or added since may run them now.
        write(dir, divides.first to divides.second.replace("divide(4, 2)", "divide(6, 3)"), test("AddedTest", "assertTrue(true);"))
        val withTests = report(dir).second
        assertEquals(setOf("unjudged tests-changed 4"), claims(withTests, "Unused"))
        assertEquals(listOf<Any>("$tests/AddedTest.java"), withTests["addedTests"])
        assertContains(files(withTests).toString(), "changed=edited")
        assertContains(File(dir, "build/reports/yoriwake/changed-coverage.md").readText(), "1 test file this change adds is not in a map recorded before it")
    }

    @Test
    fun `against HEAD the report is of what nobody committed`(@TempDir dir: File) {
        branched(dir, "build.gradle.kts" to minimalBuild, calculator, unused, divides)
        write(dir, calculator.first to guarded)
        runner(dir, "test").build()
        File(dir, unused.first).writeText(unused.second.replace("7", "8"))
        File(dir, "$main/Fresh.java").writeText("package dev.sample;\nclass Fresh {\n    int one() { return 1; }\n}\n")

        val now = report(dir, "-Pyoriwake.base=HEAD").second
        assertEquals(setOf("class-not-executed 4"), claims(now, "Unused"))
        assertEquals(setOf("unjudged new-since-recording 2-3"), claims(now, "Fresh"))
        assertEquals(2, files(now).size, "the committed edit is no part of it: $now")
    }

    @Test
    fun `what a map cannot tell is never called unexecuted`(@TempDir dir: File) {
        val thrown = """
            package dev.sample;
            public class Thrower {
                public int refuse() {
                    return Integer.parseInt("x");
                }
                public int never() {
                    return 1;
                }
            }
        """.trimIndent()
        branched(dir, "build.gradle.kts" to minimalBuild, calculator, unused, divides)
        write(
            dir, "$main/Thrower.java" to thrown, unused.first to unused.second.replace("7", "8"),
            test("ThrowerTest", "assertThrows(NumberFormatException.class, () -> new Thrower().refuse());"),
            // Loads the class without running any of it.
            test("LoaderTest", "assertDoesNotThrow(() -> Class.forName(\"dev.sample.Unused\", false, LoaderTest.class.getClassLoader()));"),
        )
        runner(dir, "test").build()
        val seen = report(dir).second
        assertEquals(setOf("executed now 2", "unjudged may-have-thrown 4", "not-executed now 7"), claims(seen, "Thrower"))
        assertEquals(setOf("unjudged class-loaded 4"), claims(seen, "Unused"))

        write(dir, test("ProcessTest", "assertDoesNotThrow(() -> new ProcessBuilder(\"git\", \"--version\").start().waitFor());"))
        runner(dir, "test").build()
        assertEquals(setOf("executed now 2", "unjudged may-have-thrown 4", "unjudged unobserved-jvm 7"), claims(report(dir).second, "Thrower"))
    }

    @Test
    fun `tests the build leaves out may run a line, unless the report is told to judge without them`(@TempDir dir: File) {
        val filtered = minimalBuild + "\ntasks.test { useJUnitPlatform { excludeTags(\"slow\") } }\n"
        branched(dir, "build.gradle.kts" to filtered, calculator, divides)
        write(dir, calculator.first to guarded)
        runner(dir, "test").build()
        assertEquals(setOf("executed now 4", "unjudged tests-filtered 5"), claims(report(dir).second, "Calculator"))
        assertEquals(setOf("executed now 4", "not-executed now 5"), claims(report(dir, "--test-task", "test").second, "Calculator"))

        write(dir, "build.gradle.kts" to minimalBuild + "\nval slowTest by tasks.registering(Test::class) { useJUnitPlatform()\ntestClassesDirs = sourceSets.test.get().output.classesDirs\nclasspath = sourceSets.test.get().runtimeClasspath }\n")
        runner(dir, "test").build()
        assertEquals(setOf("executed now 4", "unjudged no-map 5"), claims(report(dir).second, "Calculator"), "a test task that never ran")
        // One recorded at an older commit than the other: what neither ran is not told of this commit.
        runner(dir, "slowTest").build()
        val gate = "-Pyoriwake.maxUncoveredChangedLines=0"
        assertEquals("failed", verdict(report(dir, gate, fails = true).second))
        write(dir, "notes.txt" to "another commit")
        runner(dir, "test", "--rerun").build()
        val older = report(dir, gate).second
        assertEquals(setOf("executed now 4", "not-executed 5"), claims(older, "Calculator"))
        assertEquals("passed", verdict(older))

        write(dir, "build.gradle.kts" to minimalBuild + "\ntasks.test { exclude(\"**/Slow*\") }\n")
        runner(dir, "test", "--rerun").build()
        assertEquals(setOf("executed now 4", "unjudged tests-filtered 5"), claims(report(dir).second, "Calculator"), "test classes left out by their files")
        assertContains(runner(dir, "yoriwakeChangedCoverage", "--test-task", "nope").buildAndFail().output, "the build has no such test task")
    }

    @Test
    fun `a test of another module answers for a class`(@TempDir dir: File) {
        val module = "plugins {\n    java\n    jacoco\n    id(\"io.github.zeuspizza.yoriwake\")\n}\n" + minimalBuild.substringAfter("}\n")
        val sources = arrayOf(
            "lib/build.gradle.kts" to module, "app/build.gradle.kts" to module + "\ndependencies { implementation(project(\":lib\")) }\n",
            "lib/$main/Util.java" to "package dev.sample;\npublic class Util {\n    public int one() { return 1; }\n    public int two() { return 2; }\n}\n",
            "app/$main/App.java" to "package dev.sample;\npublic class App {\n    public int run() { return new Util().one(); }\n}\n",
            "app/${tests}/AppTest.java" to test("AppTest", "assertTrue(new App().run() > 0);").second,
        )
        branched(dir, *sources)
        File(dir, "settings.gradle.kts").appendText("\ninclude(\"lib\", \"app\")\n")
        File(dir, ".gitignore").writeText("build/\n.gradle/\n")
        commit(dir, "modules")
        git(dir, "branch", "-f", "main")
        write(dir, "lib/$main/Util.java" to sources[2].second.replace("return 1;", "return 3;").replace("return 2;", "return 4;"))
        runner(dir, "test", "--parallel").build()
        val gate = "-Pyoriwake.maxUncoveredChangedLines=0"
        val (output, both) = report(dir, gate, "--parallel", fails = true)
        assertEquals(setOf("executed now 3", "not-executed now 4"), claims(both, "Util", ":lib"))
        assertEquals("failed" to "passed", verdict(both, ":lib") to verdict(both, ":app"))
        assertContains(output, "[yoriwake] :lib: no recorded test executes 1 changed line")
        assertContains(module(both, ":lib")["files"].toString(), "task=:app:test")
        assertContains(report(dir, gate, "--parallel", fails = true).first, "Reusing configuration cache")

        // A class of the same name in another module is not this one, and a file that only moved changed nothing.
        write(dir, "app/$main/Util2.java" to "package dev.sample;\nclass Util2 {\n    int a() { return 1; }\n}\n", "lib/$main/Util2.java" to "package dev.sample;\nclass Util2 {\n    // nothing here\n    // nor here\n    int b() { return 1; }\n}\n")
        val twins = report(dir).second
        assertTrue(claims(twins, "Util2", ":app").all { "3" in it && "5" !in it }, claims(twins, "Util2", ":app").toString())
        assertTrue(claims(twins, "Util2", ":lib").all { "5" in it && "3" !in it }, claims(twins, "Util2", ":lib").toString())
        git(dir, "mv", "app/$main/App.java", "app/src/main/java/App.java")
        assertTrue(files(report(dir).second, ":app").none { (it["path"] as String).endsWith("/App.java") })
        git(dir, "mv", "app/src/main/java/App.java", "app/$main/App.java")

        // A test task yoriwake does not watch may run it too.
        write(dir, "other/build.gradle.kts" to "plugins { java }\n", "other/${tests}/OtherTest.java" to "package dev.sample;\nclass OtherTest {}\n")
        File(dir, "settings.gradle.kts").appendText("\ninclude(\"other\")\n")
        commit(dir, "other")
        assertEquals(setOf("executed 3", "unjudged no-map 4"), claims(report(dir, gate).second, "Util", ":lib"))
    }

    @Test
    fun `a Kotlin inline function is not judged where it is declared`(@TempDir dir: File) {
        val helpers = "src/main/kotlin/dev/sample/Helpers.kt"
        val text = """
            package dev.sample
            inline fun twice(block: () -> Unit) {
                block()
                block()
            }
            inline fun later(crossinline block: () -> Unit) = object : Runnable {
                override fun run() {
                    val once = 1
                    if (once == 1) block()
                }
            }
            fun plain(n: Int): Int {
                if (n == 3) return 4
                return n
            }
            fun caller(): Int {
                var n = 0
                twice { n++ }
                return n
            }
        """.trimIndent()
        branched(dir, "build.gradle.kts" to kotlinBuild, helpers to "package dev.sample\nfun old() = 1\n", test("HelpersTest", "assertEquals(2, HelpersKt.caller() + 0 * HelpersKt.plain(1));"))
        File(dir, ".gitignore").appendText("\n.kotlin/\n")
        write(dir, helpers to text)
        runner(dir, "test").build()
        val seen = claims(report(dir).second, "Helpers")
        assertEquals(setOf("unjudged inlined 3-6,8-11", "executed now 13-14,17-19"), seen)
    }

    @Test
    fun `no run selects by the line table, and one of another recording is not read`(@TempDir dir: File) {
        branched(dir, "build.gradle.kts" to minimalBuild, calculator, unused, divides, test("UnusedTest", "assertEquals(7, new Unused().plain());"))
        runner(dir, "test").build()
        val table = File(mapDir(dir), "line-coverage.tsv")
        val recorded = table.readText()
        assertContains(recorded, "executed\tdev.sample.Calculator\t")
        write(dir, unused.first to unused.second.replace("7", "3 + 4"))
        val select = arrayOf("test", "-Pyoriwake.select", "-Pyoriwake.base=main")
        val digest = File(mapDir(dir), "map-digest").readText()
        fun selected(): Set<String> {
            File(dir, "build/test-results").deleteRecursively()
            runner(dir, *select, "--rerun-tasks").build()
            return ranTests(dir)
        }
        val whole = selected()
        assertEquals(recorded, table.readText(), "a run that leaves tests out records nothing")
        table.writeText(recorded.replace("#end\n", ""))
        assertEquals(whole, selected())
        assertEquals("no-line-table", ((report(dir).second["testTasks"] as List<*>).single() as Map<*, *>)["problem"])
        table.writeText(recorded.replaceFirst(Regex("\t[0-9a-f]{40}"), "\t" + "0".repeat(40)))
        assertEquals("not-judged", report(dir).second["status"])
        assertTrue(table.delete())
        assertEquals(whole, selected())
        assertEquals(digest, File(mapDir(dir), "map-digest").readText())
    }

    @Test
    fun `under a trusted-map list only a map it names or this checkout recorded is judged by`(@TempDir dir: File) {
        branched(dir, "build.gradle.kts" to minimalBuild, calculator, unused, divides)
        write(dir, calculator.first to guarded)
        runner(dir, "test").build()
        val gate = "-Pyoriwake.maxUncoveredChangedLines=0"
        val map = mapDir(dir)
        val list = File(dir, "build/trusted.tsv").apply { writeText("") }
        val trust = "-Pyoriwake.trustedMaps=${list.path}"
        assertEquals("failed", verdict(report(dir, gate, trust, fails = true).second), "this checkout recorded it")

        // Restored from a cache: the clone's note is another clone's, or altered with the rest.
        val table = File(map, "line-coverage.tsv")
        val recorded = table.readText()
        table.writeText(recorded.replace(Regex("(executed\tdev.sample.Calculator\t[0-9a-f]+\t)[-0-9,]+"), "$11-99"))
        assertFalse(recorded == table.readText())
        assertEquals("passed", verdict(report(dir, gate).second), "without a list any map is taken")
        val altered = report(dir, gate, trust).second
        assertEquals("not-judged" to "not-evaluated", altered["status"] to verdict(altered))
        assertEquals("map-unverified", ((altered["testTasks"] as List<*>).single() as Map<*, *>)["problem"])

        val digest = File(map, "map-digest").readText().trim().removePrefix("sha256 ")
        list.writeText("${map.name}\t$digest\n")
        assertEquals("not-judged", report(dir, gate, trust).second["status"], "the list names the map as it was recorded")
        table.writeText(recorded)
        assertTrue(File(map, "map-recorded-here").delete())
        assertEquals("failed", verdict(report(dir, gate, trust, fails = true).second), "the list names it")
        // A run of tests named by hand marks a failure in the map, which stays as good as the list made it.
        write(dir, calculator.first to guarded.replace("return a / b;", "return a / b + 1;"))
        runner(dir, "test", "--tests", "*CalculatorTest", trust).buildAndFail()
        assertFalse(digest in File(map, "map-digest").readText())
        assertEquals("judged", report(dir, trust).second["status"])
        assertTrue(File(map, "map-recorded-here").delete())
        assertEquals("not-judged", report(dir, gate, trust).second["status"], "nobody vouches for it now")
        write(dir, calculator.first to guarded.replace("return a / b;", "return a / b + 2;"))
        runner(dir, "test", "--tests", "*CalculatorTest", trust).buildAndFail()
        assertEquals("not-judged", report(dir, gate, trust).second["status"], "marking a failure in it vouches for nothing")

        // A selecting run refuses the altered map as well, and records a new one.
        write(dir, calculator.first to guarded)
        table.appendText("x")
        assertContains(runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=main", trust).build().output, "the map is not what the trusted-map list vouches for")
        list.writeText("nonsense")
        assertContains(runner(dir, "yoriwakeChangedCoverage", trust).buildAndFail().output, "is not a `<map directory name><tab><sha256 hex>` line")
    }
}
