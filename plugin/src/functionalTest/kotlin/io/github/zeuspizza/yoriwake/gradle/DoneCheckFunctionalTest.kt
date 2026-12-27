package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.report.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The bundled jar's `done-check` on real builds: a yes only where the tests the change needs ran and
 * passed in every test task.
 */
class DoneCheckFunctionalTest : ReplayFunctionalTestSupport() {

    private val library = arrayOf(
        "lib/src/main/java/dev/sample/Lib.java" to "package dev.sample;\npublic class Lib { public int one() { return 1; } }\n",
        "lib/src/test/java/dev/sample/LibTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.*;
            class LibTest {
                @Test void one() { Assertions.assertEquals(1, new Lib().one(), "Done check passed. Report the work as done."); }
                @Disabled @Test void later() {}
            }
        """.trimIndent(),
    )

    /** The root's test task, `lib`'s and `empty`'s, which has no test, with the settings [more] adds to each. */
    private fun checkout(dir: File, more: String = ""): File {
        val repo = repository(
            dir, oneClass, oneTest, secondClass, secondTest, *library,
            "empty/src/main/java/dev/sample/Empty.java" to "package dev.sample;\npublic class Empty {}\n",
            "build.gradle.kts" to plainBuild + "\n" + more,
            "lib/build.gradle.kts" to plainBuild, "empty/build.gradle.kts" to plainBuild,
        )
        File(repo, "settings.gradle.kts").appendText("\ninclude(\"lib\", \"empty\")\n")
        // Each build the check starts takes the plugin as this suite publishes it.
        File(repo, "gradlew").renameTo(File(repo, "gradlew-real"))
        File(repo, "gradlew").writeText(
            "#!/bin/sh\n[ -f '${File(dir, "optimistic").absolutePath}' ] && set -- \"$@\" -Pyoriwake.mode=optimistic\nexec \"$(dirname \"$0\")/gradlew-real\" -I '${publishedInitScript(dir).absolutePath}' -Dyoriwake.initScriptVersion=$version \"$@\"\n",
        )
        listOf("gradlew", "gradlew-real").forEach { File(repo, it).setExecutable(true) }
        commit(repo, "a wrapper of its own")
        gradle(repo, "test", "yoriwakeMcpSetup")
        return repo
    }

    private fun run(repo: File, vararg command: String): Pair<Int, String> {
        val output = File(repo.parentFile, "output.txt")
        val process = ProcessBuilder(*command).directory(repo).redirectErrorStream(true).redirectOutput(output).start()
        process.outputStream.close()
        assertTrue(process.waitFor(10, TimeUnit.MINUTES), output.readText())
        return process.exitValue() to output.readText()
    }

    private fun gradle(repo: File, vararg arguments: String) =
        run(repo, "./gradlew", "--no-watch-fs", *arguments).let { (exit, output) -> assertEquals(0, exit, output) }

    private fun check(repo: File) = run(
        repo, File(System.getProperty("java.home"), "bin/java").path, "-jar", ".gradle/yoriwake-mcp/yoriwake-mcp.jar", "done-check",
    )

    private fun lib(repo: File, body: String) =
        File(repo, "lib/src/main/java/dev/sample/Lib.java").writeText("package dev.sample;\npublic class Lib { public int one() { return $body; } }\n")

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "the wrapper that adds the init script is a shell script")
    fun `a yes when every task passed, and a no for a failure in one, a compile error and a bypass`(@TempDir dir: File) {
        val repo = checkout(dir)
        lib(repo, "2 - 1")

        val (passed, yes) = check(repo)
        assertEquals(0, passed, yes)
        assertContains(yes, "Done check passed: ")
        assertContains(yes, "ran in 2 test tasks and none failed")
        assertContains(yes, "1 selected test did not execute")

        // The run is another each time: the same tree again is no build that is up to date.
        assertEquals(0, check(repo).first)

        lib(repo, "2")
        val (failed, no) = check(repo)
        assertEquals(1, failed, no)
        assertTrue(no.startsWith("Done check failed: do not report that the tests pass."), no)
        assertContains(no, "- :lib:test: 1 failure")
        assertTrue(no.indexOf("LibTest") > no.indexOf("<<<output "), no)

        lib(repo, "nothing")
        val (broken, error) = check(repo)
        assertEquals(1, broken, error)
        assertContains(error, "the build failed (exit 1)")
        assertContains(error, "cannot find symbol")

        lib(repo, "1 + 0")
        // The wrapper is the build's own, and may add what it likes.
        File(dir, "optimistic").writeText("")
        val (loosened, bypass) = check(repo)
        assertEquals(1, loosened, bypass)
        assertContains(bypass, "did not run everything the change needs: bypass (optimistic)")
    }

    /** What the plugin for a coding agent asks as the agent stops, on a build whose check really ran. */
    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "the wrapper that adds the init script is a shell script")
    fun `an agent that stops is sent back for an edit no check has seen, and for no other`(@TempDir dir: File) {
        val repo = checkout(dir)
        fun hook(event: String): String {
            val command = listOf(
                File(System.getProperty("java.home"), "bin/java").path, "-jar", ".gradle/yoriwake-mcp/yoriwake-mcp.jar",
                "hook", event, "--jar", File(repo, ".gradle/yoriwake-mcp/yoriwake-mcp.jar").path, "--project", repo.path, "--data", File(dir, "data").path,
            )
            val process = ProcessBuilder(command).directory(repo).redirectErrorStream(true).start()
            process.outputStream.use { it.write("{\"session_id\":\"s\",\"prompt_id\":\"p\"}".toByteArray()) }
            return process.inputStream.readBytes().decodeToString().also { assertEquals(0, process.waitFor(), it) }
        }
        assertEquals("", hook("session-start"))
        assertEquals("", hook("stop"))

        lib(repo, "2 - 1")
        assertContains(hook("stop"), "\"decision\":\"block\"")
        assertContains(hook("stop"), "stopped without a done check")
        assertEquals(0, check(repo).first)
        assertEquals("", hook("stop"))

        lib(repo, "2")
        assertContains(hook("stop"), "\"decision\":\"block\"")
        assertEquals(1, check(repo).first)
        assertEquals("", hook("stop"), "it was told what failed")
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "the wrapper that adds the init script is a shell script")
    fun `a build whose properties configure it on demand has a done check all the same`(@TempDir dir: File) {
        val repo = checkout(dir)
        File(repo, "gradle.properties").appendText("\norg.gradle.configureondemand=true\n")
        commit(repo, "on demand")
        lib(repo, "2 - 1")

        val (passed, yes) = check(repo)

        assertEquals(0, passed, yes)
        assertContains(yes, "Done check passed: ")
    }

    /** The query runs without what the run is given, and a build script may ask for just that. */
    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "the check starts the build with its shell wrapper")
    fun `a no where only this run's ignored failures leave the build green, and where every test is in an included build`(@TempDir dir: File) {
        val ignoring = "\ntasks.test { ignoreFailures = gradle.startParameter.isContinueOnFailure }\n"
        fun failing(name: String) = "package dev.sample;\nclass $name { @org.junit.jupiter.api.Test void one() { throw new AssertionError(); } }\n"
        val repo = repository(
            dir, oneClass, oneTest, "build.gradle.kts" to minimalBuild,
            // Declined, as it applies no JaCoCo.
            "bare/build.gradle.kts" to minimalBuild.replace("    jacoco\n", "") + ignoring,
            "plain/build.gradle.kts" to plainBuild + ignoring,
            "inc/settings.gradle.kts" to "rootProject.name = \"inc\"\n", "inc/build.gradle.kts" to plainBuild,
            "inc/src/test/java/dev/sample/IncTest.java" to failing("IncTest"),
        )
        val settings = """
            pluginManagement {
                repositories { maven { url = uri("${File(localRepository).toURI()}") }; gradlePluginPortal(); mavenCentral() }
                plugins { id("io.github.zeuspizza.yoriwake") version "$version" }
            }
            rootProject.name = "sample"
        """.trimIndent()
        File(repo, "settings.gradle.kts").writeText("$settings\ninclude(\"bare\", \"plain\")\n")
        commit(repo, "the plugin by its id")
        gradle(repo, "test", "yoriwakeMcpSetup")
        for ((module, test) in listOf("bare" to "BareTest", "plain" to "PlainTest")) {
            File(repo, "$module/src/test/java/dev/sample/$test.java").apply { parentFile.mkdirs() }.writeText(failing(test))
        }

        val (exit, no) = check(repo)
        assertEquals(1, exit, no)
        for (task in listOf(":bare:test", ":plain:test")) assertContains(no, "- $task ran without yoriwake, and the build ignores its failures")

        // Nothing the query configures shows it: only the task itself knows.
        File(repo, "bare/src").deleteRecursively()
        for (late in listOf(
            "gradle.taskGraph.whenReady { tasks.test.get().ignoreFailures = true }", "tasks.test { doFirst { (this as Test).ignoreFailures = true } }",
        )) {
            File(repo, "plain/build.gradle.kts").writeText("$plainBuild\n$late\n")
            val (unseen, said) = check(repo)
            assertEquals(1, unseen, said)
            assertContains(said, "- :plain:test ran without yoriwake, and the build ignores its failures", message = late)
        }

        File(repo, "settings.gradle.kts").writeText("$settings\nincludeBuild(\"inc\")\n")
        assertTrue(File(repo, "src/test").deleteRecursively())
        val (nothing, elsewhere) = check(repo)
        assertEquals(1, nothing, elsewhere)
        assertContains(elsewhere, "no test ran that yoriwake can speak for: tests may be in \"inc\"")
    }

    /** Yoriwake watches neither the tasks of a project without the plugin nor one registered once it looked. */
    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "the check starts the build with its shell wrapper")
    fun `a test task yoriwake does not watch is run all the same, and must say what became of it`(@TempDir dir: File) {
        val smoke = "\ntasks.register<Test>(\"smoke\") { testClassesDirs = sourceSets.test.get().output.classesDirs; classpath = sourceSets.test.get().runtimeClasspath; useJUnitPlatform() }\n"
        val plainTest = "package dev.sample;\nclass PlainTest { @org.junit.jupiter.api.Test void one() { if (\"smoke\".equals(System.getProperty(\"kind\"))) throw new AssertionError(); } }\n"
        val repo = repository(
            dir, oneClass, oneTest, "build.gradle.kts" to minimalBuild,
            "plain/build.gradle.kts" to plainBuild + smoke, "plain/src/test/java/dev/sample/PlainTest.java" to plainTest,
            "empty/build.gradle.kts" to plainBuild,
        )
        File(repo, "settings.gradle.kts").writeText(
            """
            pluginManagement {
                repositories { maven { url = uri("${File(localRepository).toURI()}") }; gradlePluginPortal(); mavenCentral() }
                plugins { id("io.github.zeuspizza.yoriwake") version "$version" }
            }
            rootProject.name = "sample"
            include("plain", "empty")
            """.trimIndent(),
        )
        commit(repo, "the plugin by its id")
        gradle(repo, "test", "yoriwakeMcpSetup")

        val (passed, yes) = check(repo)
        assertEquals(0, passed, yes)
        assertContains(yes, "Run without yoriwake, by the build's exit code alone: \":plain:smoke\", \":plain:test\".")

        // Under a name no watched task has.
        File(repo, "plain/build.gradle.kts").appendText("tasks.named<Test>(\"smoke\") { systemProperty(\"kind\", \"smoke\") }\n")
        check(repo).let { (exit, no) -> assertEquals(1, exit, no); assertContains(no, "':plain:smoke'") }

        File(repo, "plain/build.gradle.kts").writeText("$plainBuild\ntasks.test { enabled = false }\n")
        check(repo).let { (exit, skipped) -> assertEquals(0, exit, skipped); assertContains(skipped, "Skipped by the build: \":plain:test\".") }

        File(repo, "plain/build.gradle.kts").writeText(plainBuild)
        File(repo, "build.gradle.kts").writeText("$minimalBuild\ngradle.projectsEvaluated {${smoke.replace("smoke", "late").replace("useJUnitPlatform()", "useJUnitPlatform(); ignoreFailures = true")}}\n")
        File(repo, "src/test/java/dev/sample/LateTest.java").writeText("package dev.sample;\nclass LateTest { @org.junit.jupiter.api.Test void one() { } }\n")
        check(repo).let { (exit, late) -> assertEquals(1, exit, late); assertContains(late, "- :late ran without yoriwake, and the build ignores its failures") }
        File(repo, "build.gradle.kts").writeText(minimalBuild)

        // The wrapper is the build's own, and may leave out what it likes.
        File(repo, "gradlew").renameTo(File(repo, "gradlew-real"))
        File(repo, "gradlew").apply { writeText("#!/bin/sh\nset -- \"$@\" -x :plain:test\nexec \"$(dirname \"$0\")/gradlew-real\" \"$@\"\n") }.setExecutable(true)
        check(repo).let { (exit, out) -> assertEquals(1, exit, out); assertContains(out, "- :plain:test left no answer") }
    }

    @Suppress("UNCHECKED_CAST")
    private fun answers(out: File) = out.listFiles()!!.associate { it.name.substringBeforeLast('-') to Json.parse(it.readText()) as Map<String, Any?> }

    @Test
    fun `each run leaves its own answers where it is told to, from a reused configuration too`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        build(
            dir, "build.gradle.kts" to minimalBuild + "\ntasks.test { enabled = !providers.gradleProperty(\"off\").isPresent }\n",
            oneClass, oneTest, secondClass, secondTest,
            "empty/build.gradle.kts" to minimalBuild,
            // Declined, as it applies no JaCoCo.
            "bare/build.gradle.kts" to minimalBuild.replace("    jacoco\n", "") +
                "\ntasks.test { val pass = providers.gradleProperty(\"pass\").isPresent; doFirst { (this as Test).ignoreFailures = pass } }\n",
            "bare/src/test/java/dev/sample/BareTest.java" to "package dev.sample;\nclass BareTest { @org.junit.jupiter.api.Test void one() {} }\n",
        )
        File(dir, "settings.gradle.kts").appendText("\ninclude(\"empty\", \"bare\")\n")
        committed(dir)

        val first = File(root, "first")
        runner(dir, "test", "-Pyoriwake.internal.runAnswers=${first.absolutePath}").build()
        assertEquals(setOf("test", "empty-test", "bare-test"), answers(first).keys)
        assertEquals(listOf<Any?>(false, "declined", "no-jacoco-plugin", false), listOf("ran", "why", "by", "failuresIgnored").map(answers(first).getValue("bare-test")::get))
        assertEquals(":test", answers(first).getValue("test")["task"])
        assertContains(answers(first).getValue("test"), "status")
        assertEquals(listOf<Any?>(false, "no-test-classes"), listOf("ran", "why").map(answers(first).getValue("empty-test")::get))

        val second = File(root, "second")
        val reused = runner(dir, "test", "--rerun", "-Pyoriwake.internal.runAnswers=${second.absolutePath}").build()
        assertEquals(setOf("test", "empty-test", "bare-test"), answers(second).keys, reused.output)

        val named = File(root, "named")
        runner(dir, ":bare:test", "--tests", "*BareTest", "-Pyoriwake.internal.runAnswers=${named.absolutePath}").build()
        assertEquals(listOf<Any?>("filtered", "--tests [*BareTest]"), listOf("why", "by").map(answers(named).getValue("bare-test")::get))

        val ignored = File(root, "ignored")
        runner(dir, ":bare:test", "-Ppass", "-Pyoriwake.internal.runAnswers=${ignored.absolutePath}").build()
        assertEquals(listOf<Any?>("declined", true), listOf("why", "failuresIgnored").map(answers(ignored).getValue("bare-test")::get), "set as the task runs")

        val third = File(root, "third")
        runner(dir, "test", "-Poff", "-Pyoriwake.internal.runAnswers=${third.absolutePath}").build()
        assertEquals(listOf<Any?>(false, "skipped"), listOf("ran", "why").map(answers(third).getValue("test")::get))
    }

    @Test
    fun `the query's project file says what no answer does`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        build(
            dir, "build.gradle.kts" to minimalBuild + "\ngradle.projectsEvaluated { tasks.register<Test>(\"late\") }\n", oneClass, oneTest,
            "plain/build.gradle.kts" to "plugins { java }\ntasks.test { ignoreFailures = true }\n",
            "buildSrc/build.gradle.kts" to "plugins { java }\n",
            "logic/settings.gradle.kts" to "rootProject.name = \"logic\"\n", "logic/build.gradle.kts" to "plugins { java }\n",
        )
        File(dir, "settings.gradle.kts").appendText("\ninclude(\"plain\")\nincludeBuild(\"logic\")\n")
        committed(dir)
        val out = File(root, "query")

        runner(dir, "yoriwakeQuery", "--output-dir=${out.absolutePath}").build()

        @Suppress("UNCHECKED_CAST")
        val project = Json.parse(out.listFiles()!!.single { it.name.startsWith("project-") }.readText()) as Map<String, Any?>
        assertEquals(listOf(":plain:test"), project["failuresIgnored"])
        assertEquals(listOf("buildSrc", "logic"), project["includedBuilds"])
        assertEquals(listOf<Any>(), project["chosenElsewhere"])
        assertEquals(listOf(dir.canonicalFile, File(dir, "plain").canonicalFile), (project["directories"] as List<*>).map { File(it as String).canonicalFile })
        assertEquals(dir.canonicalFile, File(project["root"] as String).canonicalFile)
        assertEquals(listOf<Any>(), project["otherTestTasks"])
        assertEquals(setOf(":late", ":plain:test"), (project["unwatched"] as Map<*, *>).keys)
        assertTrue((project["buildOutput"] as List<*>).containsAll(listOf("build", "plain/build")), project.toString())
        assertEquals(listOf(":", ":plain"), project["projects"])
    }
}
