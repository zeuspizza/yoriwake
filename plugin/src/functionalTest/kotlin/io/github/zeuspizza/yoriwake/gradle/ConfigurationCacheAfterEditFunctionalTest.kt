package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * After an edit the configuration cache keeps its entry where the entry does not depend on the edit,
 * and a build that reused one records and selects as one configured afresh.
 */
class ConfigurationCacheAfterEditFunctionalTest : FunctionalTestSupport() {

    private val libClass = "lib/src/main/java/dev/lib/Lib.java"
    private val alpha = "app/${oneClass.first}"
    private val alphaTest = "app/${oneTest.first}"
    private val beta = "app/${secondClass.first}"
    private val extra = "app/src/main/java/dev/sample/Extra.java"

    /** Two modules, `app` on `lib`, with a test for each of the three classes; committed on `main`. */
    private fun twoModules(dir: File, commit: (File) -> Unit = ::committed) {
        build(
            dir,
            "lib/build.gradle.kts" to minimalBuild,
            libClass to lib("return 1;"),
            "app/build.gradle.kts" to minimalBuild + "\ndependencies { implementation(project(\":lib\")) }\n" +
                // A JVM each: an edit selects the tests of its class alone.
                "tasks.test { setForkEvery(1) }\n",
            alpha to oneClass.second,
            beta to secondClass.second,
            alphaTest to oneTest.second,
            "app/${secondTest.first}" to secondTest.second,
            "app/src/test/java/dev/sample/LibTest.java" to """
                package dev.sample;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class LibTest {
                    @Test void passes() { assertEquals(1, new dev.lib.Lib().one()); }
                }
            """.trimIndent(),
            "app/${classOrderByName.first}" to classOrderByName.second,
        )
        File(dir, "settings.gradle.kts").appendText("\ninclude(\"lib\", \"app\")\n")
        commit(dir)
    }

    private fun lib(body: String) = "package dev.lib;\npublic class Lib { public int one() { $body } }\n"

    private fun alphaIs(dir: File, body: String, beside: String = "") =
        File(dir, alpha).writeText("package dev.sample;\npublic class Alpha { public int twice(int n) { $body } }\n$beside")

    private fun betaIs(dir: File, body: String) =
        File(dir, beta).writeText("package dev.sample;\npublic class Beta { public int thrice(int n) { $body } }\n")

    private fun ran(dir: File): Set<String> = ranTests(File(dir, "app")).map { it.substringAfterLast('.') }.toSet()

    /** Runs [arguments] and checks what Gradle says it did with the entry. */
    private fun run(dir: File, entry: String, step: String, vararg arguments: String, fails: Boolean = false, zone: String? = null): String {
        File(dir, "app/build/test-results").deleteRecursively()
        val runner = runner(dir, *arguments).let { if (zone == null) it else it.withEnvironment(System.getenv() + ("TZ" to zone)) }
        val output = (if (fails) runner.buildAndFail() else runner.build()).output
        val said = output.lines().filter { "onfiguration cache" in it }
        assertEquals(entry, Regex("Configuration cache entry (stored|reused)").find(output)?.groupValues?.get(1), "$step: $said")
        return output
    }

    private fun mapDir(dir: File) = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)

    /** Each path of the map's working-tree snapshot to its content's digest, or to its state where it has none. */
    private fun snapshot(dir: File): Map<String, String> =
        File(mapDir(dir), WorkingTree.SNAPSHOT_FILE).readLines().drop(1).dropLast(1).map { it.split('\t') }
            .associate { it.last() to if (it[0] == "F") it[3] else it[0] }

    private fun digest(file: File) =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    /** What the map says, without what differs between two recordings of one tree. */
    private fun recorded(dir: File): Map<String, Any> =
        listOf(
            AgentContract.COVERAGE_FILE, AgentContract.CAPTURE_COMMIT_FILE, AgentContract.SCOPE_FILE,
            AgentContract.EFFECTIVE_SCOPE_FILE, AgentContract.LOADED_FILE,
        ).associateWith { name ->
            File(mapDir(dir), name).readLines()
                // Without how long each test took.
                .map { line -> if (name == AgentContract.COVERAGE_FILE) line.split('\t').filterIndexed { i, _ -> i != 1 }.joinToString("\t") else line }
                .sorted()
        } + mapOf("snapshot" to snapshot(dir))

    private fun runWithoutTheCache(dir: File, vararg arguments: String) {
        File(dir, "app/build/test-results").deleteRecursively()
        runner(dir).withArguments(*arguments, "--no-configuration-cache", "--stacktrace", "--no-watch-fs").run()
    }

    @Test
    fun `a build without a test task keeps its entry over an edit and drops it with a package`(@TempDir dir: File) {
        twoModules(dir)
        run(dir, "stored", "first", ":app:assemble")
        alphaIs(dir, "return n + n;")
        run(dir, "reused", "an edited method", ":app:assemble")
        File(dir, extra).writeText("package dev.sample;\nclass Extra { }\n")
        run(dir, "reused", "a new class in a known package", ":app:assemble")
        File(dir, extra).writeText("package org.extra;\nclass Extra { }\n")
        run(dir, "stored", "a changed package line", ":app:assemble")
        File(dir, extra).writeText("class Extra { }\n")
        run(dir, "stored", "a first class in the default package", ":app:assemble")
        File(dir, extra).delete()
        run(dir, "stored", "its only class deleted", ":app:assemble")
    }

    @Test
    fun `a recording that reuses its entry after an edit records the tree the tests see`(@TempDir dir: File) {
        twoModules(dir)
        run(dir, "stored", "first", ":app:test")
        fun recordedAs(entry: String, step: String, vararg changed: String) {
            run(dir, entry, step, ":app:test")
            assertEquals(changed.associateWith { digest(File(dir, it)) }, snapshot(dir).filterKeys { it in changed }, step)
        }

        alphaIs(dir, "return n + n;")
        recordedAs("reused", "a first edit", alpha)
        alphaIs(dir, "return 2 * n;")
        recordedAs("reused", "a second edit", alpha)
        File(dir, alphaTest).appendText("\n// edited\n")
        recordedAs("reused", "an edited test", alpha, alphaTest)
        File(dir, extra).writeText("package dev.sample;\nclass Extra { }\n")
        recordedAs("reused", "a new class in a known package", alpha, alphaTest, extra)
        git(dir, "add", ".")
        recordedAs("reused", "the edits staged", alpha, alphaTest, extra)
        File(dir, extra).writeText("package dev.sample;\nclass Extra { int n; }\n")
        recordedAs("reused", "a staged file edited again", alpha, alphaTest, extra)
        val reused = recorded(dir)
        runWithoutTheCache(dir, ":app:test", "--rerun")
        assertEquals(recorded(dir), reused, "the reused entry's map is not the one a build without the cache writes")

        git(dir, "rm", "-q", "-f", extra)
        File(dir, "app/${secondTest.first}").delete()
        File(dir, beta).delete()
        run(dir, "reused", "a deleted class", ":app:test")
        assertEquals("D", snapshot(dir)[beta])
        assertFalse(extra in snapshot(dir))
    }

    @Test
    fun `a recording stores a new entry for a package, a commit and a branch`(@TempDir dir: File) {
        twoModules(dir)
        run(dir, "stored", "first", ":app:test")
        File(dir, extra).writeText("package dev.sample;\nclass Extra { }\n")
        run(dir, "reused", "a new class in a known package", ":app:test")

        File(dir, extra).writeText("package org.extra;\nclass Extra { }\n")
        assertContains(run(dir, "stored", "a changed package line", ":app:test"), "includes=[dev.lib.*, dev.sample.*, org.extra.*] ")
        File(dir, extra).delete()
        assertContains(run(dir, "stored", "the package gone", ":app:test"), "includes=[dev.lib.*, dev.sample.*] ")

        alphaIs(dir, "return n + n;")
        commit(dir, "an edit")
        run(dir, "stored", "a commit", ":app:test")
        assertEquals(head(dir), File(mapDir(dir), AgentContract.CAPTURE_COMMIT_FILE).readText().trim())
        git(dir, "checkout", "-q", "-b", "older", "HEAD~1")
        run(dir, "stored", "another branch", ":app:test")
        assertEquals(head(dir), File(mapDir(dir), AgentContract.CAPTURE_COMMIT_FILE).readText().trim())
    }

    @Test
    fun `a run that reuses its entry after an edit lists the failures of that run, and that they are all`(@TempDir dir: File) {
        twoModules(dir)
        run(dir, "stored", "the recording", ":app:test")
        fun lists(entry: String, step: String, body: String, vararg flags: String) {
            alphaIs(dir, body)
            run(dir, entry, step, ":app:test", *flags, fails = true)
            val run = File(mapDir(dir), "raw/${AgentContract.LAST_RUN_FILE}").readText()
            assertContains(run, "\"complete\": true", message = step)
            assertEquals(1, Regex("\"outcome\": \"FAILED\"").findAll(run).count(), "$step: $run")
            assertContains(run, "[class:dev.sample.AlphaTest]", message = step)
        }

        lists("reused", "a recording", "return n;")
        val select = arrayOf("-Pyoriwake.select", "-Pyoriwake.base=HEAD")
        lists("stored", "a selecting run", "return n + 2;", *select)
        lists("reused", "its second edit", "return n + 3;", *select)
        assertContains(File(mapDir(dir), "raw/${AgentContract.LAST_RUN_FILE}").readText(), alpha, message = "the changed file it ran")
    }

    private fun head(dir: File): String =
        ProcessBuilder("git", "rev-parse", "HEAD").directory(dir).start().inputStream.bufferedReader().readText().trim()

    /**
     * Runs [flags] and once more without the configuration cache, and checks that both ran the
     * [expected] tests for the same reasons.
     */
    private fun decides(dir: File, entry: String, step: String, expected: Set<String>, vararg flags: String, fails: Boolean = false) {
        run(dir, entry, step, ":app:test", *flags, fails = fails)
        assertEquals(expected, ran(dir), step)
        val reasons = decisionReasons(dir)
        runWithoutTheCache(dir, ":app:test", "--rerun", *flags)
        assertEquals(expected, ran(dir), "$step, without the cache")
        assertEquals(decisionReasons(dir), reasons, step)
    }

    @Test
    fun `a selecting run that reuses its entry decides as one configured afresh`(@TempDir dir: File) {
        twoModules(dir) { committed(it) }
        betaIs(dir, "return n + n + n;")
        commit(dir, "Beta changed")
        git(dir, "branch", "-f", "compared")
        run(dir, "stored", "the recording", ":app:test")
        val select = arrayOf("-Pyoriwake.select", "-Pyoriwake.base=compared")
        fun decides(entry: String, step: String, vararg expected: String, fails: Boolean = false) =
            decides(dir, entry, step, expected.toSet(), *select, fails = fails)

        alphaIs(dir, "return n + n;")
        decides("stored", "a file joins the change set", "AlphaTest")
        alphaIs(dir, "return 2 * n;")
        decides("reused", "its second edit", "AlphaTest")
        alphaIs(dir, "return n;")
        decides("reused", "an edit that breaks it", "AlphaTest", fails = true)
        alphaIs(dir, "return n + n + 0;")
        git(dir, "add", ".")
        decides("reused", "a staged edit", "AlphaTest")
        alphaIs(dir, "return n + 0 + n;", beside = "class Declared { }\n")
        decides("stored", "a changed file declares another type", "AlphaTest")
        alphaIs(dir, "return n + 0 + n;")
        decides("stored", "the type is gone", "AlphaTest")
        betaIs(dir, "return 3 * n;")
        decides("stored", "a second file joins", "AlphaTest", "BetaTest")
        git(dir, "checkout", "-q", "--", beta)
        decides("stored", "it leaves again", "AlphaTest")
        commit(dir, "Alpha changed")
        decides("stored", "a commit", "AlphaTest")
        git(dir, "branch", "-f", "compared", "HEAD~2")
        decides("stored", "another base", "AlphaTest", "BetaTest")
        git(dir, "checkout", "-q", "-b", "older", "HEAD~1")
        run(dir, "stored", "another branch", ":app:test", *select)
        assertEquals(setOf("BetaTest"), ran(dir), "Alpha is as it was recorded on the other branch")
    }

    @Test
    fun `a selecting run sees a file that joins, goes and stops holding code`(@TempDir dir: File) {
        twoModules(dir)
        run(dir, "stored", "the recording", ":app:test")
        val select = arrayOf(":app:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD")
        fun same(entry: String, step: String) {
            run(dir, entry, step, *select)
            val ran = ran(dir)
            runWithoutTheCache(dir, *select, "--rerun")
            assertEquals(ran(dir), ran, step)
        }

        File(dir, extra).writeText("package dev.sample;\nclass Extra { int one() { return 1; } }\n")
        same("stored", "a new file")
        File(dir, extra).writeText("package dev.sample;\nclass Extra { int one() { return 2; } }\n")
        same("reused", "its second edit")
        File(dir, extra).writeText("package dev.sample;\ninterface Extra { int ONE = 1; }\n")
        same("stored", "a class turned into constants")
        File(dir, extra).delete()
        same("stored", "the file deleted")
        betaIs(dir, "return n + n + n;")
        same("stored", "a tracked file joins")
        File(dir, beta).delete()
        File(dir, "app/${secondTest.first}").delete()
        same("stored", "it is deleted, its test with it")
    }

    @Test
    fun `an observing run that reuses its entry observes and records the second edit`(@TempDir dir: File) {
        twoModules(dir)
        run(dir, "stored", "the recording", ":app:test")
        val observe = arrayOf(":app:test", "-Pyoriwake.observe", "-Pyoriwake.base=HEAD")
        alphaIs(dir, "return n + n;")
        run(dir, "stored", "a file joins the change set", *observe)
        alphaIs(dir, "return 2 * n;")
        run(dir, "reused", "its second edit", *observe)
        assertEquals(setOf("AlphaTest", "BetaTest", "LibTest"), ran(dir))
        assertEquals(digest(File(dir, alpha)), snapshot(dir)[alpha])
        betaIs(dir, "return n + n + n;")
        run(dir, "stored", "a second file joins", *observe)
        assertEquals(digest(File(dir, beta)), snapshot(dir)[beta])
    }

    @Test
    fun `a selecting run keeps its entry over edits of another module`(@TempDir dir: File) {
        twoModules(dir)
        run(dir, "stored", "the recording", ":app:test")
        val select = arrayOf("-Pyoriwake.select", "-Pyoriwake.base=HEAD")
        fun libIs(body: String) = File(dir, libClass).writeText(lib(body))

        libIs("return 2 - 1;")
        decides(dir, "stored", "a class of the other module joins", setOf("LibTest"), *select)
        libIs("return 3 - 2;")
        decides(dir, "reused", "its second edit", setOf("LibTest"), *select)
        libIs("return 2;")
        decides(dir, "reused", "an edit that breaks it", setOf("LibTest"), *select, fails = true)
    }

    @Test
    fun `a selecting run in another time zone runs every test from the entry it reuses`(@TempDir dir: File) {
        twoModules(dir)
        run(dir, "stored", "the recording", ":app:test", zone = "UTC")
        val select = arrayOf(":app:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD")
        alphaIs(dir, "return n + n;")
        run(dir, "stored", "selecting", *select, zone = "UTC")
        assertEquals(setOf("AlphaTest"), ran(dir))
        alphaIs(dir, "return 2 * n;")
        run(dir, "reused", "an edit in the same zone", *select, zone = "UTC")
        assertEquals(setOf("AlphaTest"), ran(dir))

        run(dir, "reused", "the same tree in another zone", *select, zone = "Asia/Tokyo")

        assertEquals(setOf("AlphaTest", "BetaTest", "LibTest"), ran(dir))
        assertEquals("environment-changed", decisionNotes(dir)["refusal-kind"])
    }

    /** Written by no task of the build, in a directory git's listing leaves out, so in no change set. */
    @Test
    fun `a selecting run sees a file a copy names that is there at last`(@TempDir root: File) {
        class Shape(val name: String, val from: String, val late: String, val before: (File) -> Unit = {})
        val emptyAtFirst = { build: File -> File(build, "notes").mkdirs(); File(build, "notes/one.txt").writeText("") }
        val missed = listOf(
            Shape("file", "\"../lib/build/one.txt\"", "one.txt"),
            Shape("directory", "\"../lib/build/notes\"", "notes/one.txt"),
            Shape("below the root of the repository", "fileTree(\"..\") { include(\"lib/**/one.txt\") }", ".late/one.txt") { File(it, ".late").mkdirs() },
            Shape("below the root, copied by its name", "\"..\") { include(\"lib/**/one.txt\") }; from(\"none\"", "notes/one.txt"),
            Shape("no longer empty", "\"../lib/build/notes\") { exclude { it.size == 0L } }; from(\"none\"", "notes/one.txt", emptyAtFirst),
            // A directory has the size 0 on Windows: excluded, nothing below it would be copied.
            Shape("no longer empty below the root", "fileTree(\"..\") { include(\"lib/**/one.txt\"); exclude { !it.isDirectory && it.size == 0L } }", "notes/one.txt", emptyAtFirst),
            Shape("a part of a tree", "files(\"../lib/build/notes\").asFileTree.filter { it.name == \"one.txt\" }", "notes/one.txt"),
            Shape("a tree less a file", "files(\"../lib/build/notes\").asFileTree - files(\"none\")", "notes/one.txt"),
        ).filter { shape ->
            val dir = File(root, shape.name).apply { mkdirs() }
            twoModules(dir) {
                File(dir, "app/build.gradle.kts").run { writeText(readText().replace("dependencies { implementation(project(\":lib\")) }", "")) }
                File(dir, "app/build.gradle.kts").appendText(
                    "val copied by tasks.registering(Copy::class) { from(${shape.from}); into(layout.buildDirectory.dir(\"copied\")) }\n" +
                        "tasks.test { inputs.files(copied) }\n",
                )
                File(dir, "app/src/test/java/dev/sample/LibTest.java").writeText(
                    """
                    package dev.sample;
                    import java.nio.file.Files;
                    import java.nio.file.Paths;
                    import org.junit.jupiter.api.Test;
                    import static org.junit.jupiter.api.Assertions.assertFalse;
                    class LibTest { @Test void passes() throws Exception {
                        new Alpha().twice(1);
                        if (Files.exists(Paths.get("build/copied"))) try (var copied = Files.walk(Paths.get("build/copied"))) {
                            assertFalse(copied.anyMatch(it -> it.endsWith("one.txt")));
                        }
                    } }
                    """.trimIndent(),
                )
                committed(dir)
            }
            val select = arrayOf(":app:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD")
            run(dir, "stored", "the recording", ":app:test")
            shape.before(File(dir, "lib/build"))
            File(dir, libClass).writeText(lib("return 2 - 1;"))
            runner(dir, *select).build()
            File(dir, "lib/build/${shape.late}").apply { parentFile.mkdirs() }.writeText("late")

            "LibTest > passes() FAILED" !in runner(dir, *select).run().output
        }
        assertEquals(emptyList(), missed.map { it.name }, "left out though the copied file breaks a test")
    }

    @Test
    fun `a task that reads two modules by one directory counts for both`(@TempDir root: File) {
        // Each of them alone, in a checkout of its own: which one a file system lists first differs, and the run records again.
        for (edited in listOf("one", "two")) {
            val dir = File(root, edited).apply { mkdirs() }
            fun source(module: String, body: String) = File(dir, "kit/$module/src/main/java/dev/$module/Kit.java")
                .apply { parentFile.mkdirs() }.writeText("package dev.$module;\npublic class Kit { int n() { return $body; } }\n")
            twoModules(dir) {
                listOf("one", "two").forEach { File(dir, "kit/$it").mkdirs(); File(dir, "kit/$it/note.txt").writeText(it) }
                listOf("one", "two").forEach { File(dir, "kit/$it/build.gradle.kts").writeText(minimalBuild); source(it, "2") }
                File(dir, "settings.gradle.kts").appendText("include(\"kit:one\", \"kit:two\")\n")
                File(dir, "app/build.gradle.kts").appendText(
                    "val reads by tasks.registering { inputs.files(files(\"..\").asFileTree.matching { include(\"**/note.txt\") }) }\n" +
                        "tasks.test { dependsOn(reads) }\n",
                )
                committed(dir)
            }
            run(dir, "stored", "the recording", ":app:test")
            source(edited, "1 + 1")

            run(dir, "stored", "selecting", ":app:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD")

            // Nothing tells what the task made of it, so no test is left out.
            assertEquals(setOf("AlphaTest", "BetaTest", "LibTest"), ran(dir))

            // `app` has none of it and is written to by this build, so a run whose output is new stores one more
            // entry. The results are deleted before each run here, or the next would store another for them.
            val again = arrayOf(":app:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD")
            source(edited, "3 - 1")
            File(dir, "app/build/test-results").deleteRecursively()
            runner(dir, *again).build()
            source(edited, "4 - 2")
            run(dir, "reused", "a further edit", *again)
            assertEquals(setOf("AlphaTest", "BetaTest", "LibTest"), ran(dir))
        }
    }

    /** `more` and `same` read one tree, which `app` reads in part; the late file is in no change set, as git ignores it. */
    @Test
    fun `test tasks that share what one tree holds each decide as if they had read it`(@TempDir dir: File) {
        val two = "kit/two/src/main/java/dev/two/Two.java"
        fun reads(names: String) = "\nval reads by tasks.registering { inputs.files(fileTree(\"..\") { include(\"$names\") }) }\ntasks.test { dependsOn(reads) }\n"
        fun write(path: String, text: String) = File(dir, path).apply { parentFile.mkdirs() }.writeText(text)
        fun twoIs(body: String) = write(two, "package dev.two;\npublic class Two { int two() { $body } }\n")
        twoModules(dir) {
            File(dir, "app/build.gradle.kts").appendText(reads("kit/one/**/note.txt"))
            listOf("more", "same").forEach { module ->
                write("$module/build.gradle.kts", minimalBuild + reads("kit/**/note.txt"))
                write("$module/${oneClass.first}", oneClass.second)
                write("$module/${oneTest.first}", oneTest.second)
            }
            write("kit/one/note.txt", "one")
            write("kit/two/build.gradle.kts", minimalBuild)
            twoIs("return 2;")
            File(dir, "settings.gradle.kts").appendText("include(\"more\", \"same\", \"kit:one\", \"kit:two\")\n")
            committed(dir)
        }
        val tests = arrayOf(":app:test", ":more:test", ":same:test", "--parallel")
        fun ranAfter(entry: String, step: String): Map<String, Set<String>> {
            listOf("more", "same").forEach { File(dir, "$it/build/test-results").deleteRecursively() }
            run(dir, entry, step, *tests, "-Pyoriwake.select", "-Pyoriwake.base=HEAD")
            return listOf("app", "more", "same").associateWith { ranTests(File(dir, it)) }
        }
        run(dir, "stored", "the recording", *tests)

        twoIs("return 1 + 1;")
        assertEquals(mapOf("app" to setOf(), "more" to setOf(), "same" to setOf<String>()), ranAfter("stored", "no task reads the changed module"))

        write("kit/two/build/note.txt", "late")
        val reached = mapOf("app" to setOf(), "more" to setOf("dev.sample.AlphaTest"), "same" to setOf("dev.sample.AlphaTest"))
        assertEquals(reached, ranAfter("stored", "two of them read it now"))
        twoIs("return 3 - 1;")
        assertEquals(reached, ranAfter("reused", "a further edit"))
    }

    /**
     * `more` and `same` copy one tree. The build writes a file of it, from a class of a module nothing else
     * ties to either test task, once `more` has been told what the tree holds and before `same` is.
     */
    @Test
    fun `a file the build writes as its task graph is ready counts for a test task that asks later`(@TempDir dir: File) {
        val two = "kit/two/src/main/java/dev/two/Two.java"
        fun write(path: String, text: String) = File(dir, path).apply { parentFile.mkdirs() }.writeText(text)
        fun twoIs(body: String) = write(two, "package dev.two;\npublic class Two { int two() { $body } }\n")
        val copies = "\nval copied by tasks.registering(Copy::class) { from(fileTree(\"..\") { include(\"kit/**/note.txt\") }); into(layout.buildDirectory.dir(\"copied\")); eachFile { path = name } }\n" +
            "tasks.test { dependsOn(copied) }\n"
        val writes = "tasks.test { gradle.taskGraph.whenReady { file(\"../kit/two/build/note.txt\").run { parentFile.mkdirs(); writeText(file(\"../$two\").readText()) } } }\n"
        twoModules(dir) {
            listOf("more", "same").forEach { module ->
                write("$module/build.gradle.kts", minimalBuild + copies + if (module == "same") writes else "")
                write("$module/${oneClass.first}", oneClass.second)
                write(
                    "$module/${oneTest.first}",
                    """
                    package dev.sample;
                    import java.nio.file.Files;
                    import java.nio.file.Paths;
                    import org.junit.jupiter.api.Test;
                    import static org.junit.jupiter.api.Assertions.assertFalse;
                    class AlphaTest { @Test void doubles() throws Exception {
                        new Alpha().twice(1);
                        var note = Paths.get("build/copied/note.txt");
                        assertFalse(Files.exists(note) && Files.readString(note).contains("broken"));
                    } }
                    """.trimIndent(),
                )
            }
            write("kit/two/build.gradle.kts", minimalBuild)
            twoIs("return 2;")
            // Gradle runs no listener a task configured here adds.
            write("build.gradle.kts", "if (providers.gradleProperty(\"eager\").isPresent) gradle.taskGraph.whenReady { subprojects { tasks.all { } } }\n")
            File(dir, "settings.gradle.kts").appendText("include(\"more\", \"same\", \"kit:two\")\n")
            committed(dir)
        }
        val broke = listOf("--no-configuration-cache", "--configuration-cache", "--no-configuration-cache -Peager").associateWith { cache ->
            // As in a fresh checkout: only the build writes it.
            fun fresh() = listOf("kit/two", "more", "same").forEach { File(dir, "$it/build").deleteRecursively() }
            fun runner(vararg more: String) = runner(dir).withArguments(":more:test", ":same:test", "--continue", "--stacktrace", "--no-watch-fs", *cache.split(" ").toTypedArray(), *more)
            fresh()
            twoIs("return 2;")
            runner("--rerun-tasks").build()
            fresh()
            twoIs("return 1 + 1;")
            runner("-Pyoriwake.select", "-Pyoriwake.base=HEAD").build()
            fresh()
            twoIs("int broken = 2; return broken;")
            // Twice more on what the first left, the last from the entry the one before it stored.
            val outputs = List(3) { runner("-Pyoriwake.select", "-Pyoriwake.base=HEAD").run().output }
            assertEquals(cache == "--configuration-cache", "Configuration cache entry reused" in outputs.last(), outputs.last())
            outputs.map { output -> Regex("(\\w+):test FAILED").findAll(output).map { it.groupValues[1] }.toSet() }
        }
        assertEquals(broke.mapValues { List(3) { setOf("more", "same") } }, broke)
    }

    @Test
    fun `a test left out stays left out where a listener of the build configures every task`(@TempDir dir: File) {
        twoModules(dir) {
            File(dir, "lib/build.gradle.kts").writeText(minimalBuild + "\ngradle.taskGraph.whenReady { rootProject.subprojects { tasks.all { } } }\n")
            File(dir, "app/build.gradle.kts").run { writeText(readText().replace("implementation(project(\":lib\"))", "")) }
            File(dir, "app/src/test/java/dev/sample/LibTest.java").delete()
            committed(dir)
        }
        val run = { more: Array<String> -> runner(dir).withArguments(":app:test", "--stacktrace", "--no-watch-fs", *more).build() }
        run(arrayOf())
        File(dir, libClass).writeText(lib("return 2 - 1;"))
        File(dir, "app/build/test-results").deleteRecursively()

        run(arrayOf("-Pyoriwake.select", "-Pyoriwake.base=HEAD"))

        assertEquals(emptySet(), ran(dir), "the changed module is none the tests or a task before them read")
    }

    /** `lib` as a submodule: git names the whole of it as one path, however many of its files changed. */
    @Test
    fun `an edit inside a submodule is seen on a reused entry`(@TempDir dir: File) {
        twoModules(dir) {
            File(dir, ".gitmodules").writeText("[submodule \"lib\"]\n\tpath = lib\n\turl = ./lib\n")
            File(dir, "lib/.gitignore").writeText("build/\n")
            git(File(dir, "lib"), "init")
            commit(File(dir, "lib"), "lib")
            committed(dir)
        }
        fun libIs(body: String) = File(dir, libClass).writeText(lib(body))

        run(dir, "stored", "first", ":app:test")
        libIs("return 2 - 1;")
        run(dir, "reused", "a recording after an edit", ":app:test")
        libIs("return 2;")
        assertContains(run(dir, "reused", "a recording after a break", ":app:test", fails = true), "LibTest > passes() FAILED")
        git(File(dir, "lib"), "checkout", "-q", "--", ".")
        File(dir, "lib/src/main/java/dev/lib/Other.java").writeText("package org.other;\nclass Other { }\n")
        assertContains(run(dir, "stored", "a new package", ":app:test"), "org.other.*")

        val select = arrayOf(":app:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD")
        libIs("return 2 - 1;")
        run(dir, "stored", "selecting", *select)
        libIs("return 2;")
        assertContains(run(dir, "reused", "selecting after a break", *select, fails = true), "LibTest > passes() FAILED")
    }

    @Test
    fun `a recording without a repository says what git could not answer`(@TempDir dir: File) {
        twoModules(dir) { }

        val output = run(dir, "stored", "first", ":app:test", ":app:yoriwakeAuditTest")

        assertContains(output, "git diff --name-only --no-renames --ignore-submodules=none --relative -z HEAD could not answer")
        assertContains(output, "git-unavailable")
        assertFalse(File(mapDir(dir), WorkingTree.SNAPSHOT_FILE).exists())
        alphaIs(dir, "return n + n;")
        assertContains(run(dir, "reused", "an edit", ":app:test", ":app:yoriwakeAuditTest"), "git-unavailable")
        committed(dir)
        run(dir, "stored", "git answers", ":app:test")
        assertEquals(head(dir), File(mapDir(dir), AgentContract.CAPTURE_COMMIT_FILE).readText().trim())
    }

    @Test
    fun `an included build's tests are scoped to its own packages`(@TempDir dir: File) {
        val inc = File(dir, "inc").apply { mkdirs() }
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest)
        build(
            inc, "build.gradle.kts" to minimalBuild,
            "src/main/java/org/inc/Inc.java" to "package org.inc;\npublic class Inc { public int one() { return 1; } }\n",
            "src/test/java/org/inc/IncTest.java" to """
                package org.inc;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class IncTest { @Test void passes() { assertEquals(1, new Inc().one()); } }
            """.trimIndent(),
        )
        File(inc, "settings.gradle.kts").writeText("rootProject.name = \"inc\"\n")
        File(dir, "settings.gradle.kts").appendText("\nincludeBuild(\"inc\")\n")
        committed(dir)

        val output = runner(dir, "test", ":inc:test").build().output

        // Both print the task's path within its own build.
        assertContains(output, Regex("""inc[/\\]\.gradle[/\\]yoriwake[/\\]\S+ scope=\S+ includes=\[org\.inc\.\*] """))
        assertContains(output, Regex("""(?<!inc)[/\\]\.gradle[/\\]yoriwake[/\\]\S+ scope=\S+ includes=\[dev\.sample\.\*] """))
    }

    @Test
    fun `a selecting run keeps its entry when a file appears in a build directory git does not ignore`(@TempDir dir: File) {
        twoModules(dir)
        File(dir, ".gitignore").writeText("")
        commit(dir, "nothing ignored")
        run(dir, "stored", "recording", ":app:test")
        alphaIs(dir, "return n + n;")
        val select = arrayOf(":app:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD")
        run(dir, "stored", "first selection", *select)
        File(dir, "app/build/new.txt").writeText("x")
        run(dir, "reused", "a new file under build", *select)
    }
}
