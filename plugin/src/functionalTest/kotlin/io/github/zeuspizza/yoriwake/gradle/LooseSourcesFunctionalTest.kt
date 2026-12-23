package io.github.zeuspizza.yoriwake.gradle

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * `looseSourcesUnread` on a root project without a plugin beside its modules, with a script in
 * `.jbang/`: the script's change alone runs no test with the setting and every test without it.
 */
class LooseSourcesFunctionalTest : FunctionalTestSupport() {

    private val on = "-Pyoriwake.looseSourcesUnread"

    private val launcher = ".jbang/Launcher.java"

    private val everyTest = setOf("dev.sample.AlphaTest", "dev.sample.BetaTest", "dev.lib.LibTest")

    /** `app` and `lib`, neither using the other, and the launcher, with [files] written last; committed and recorded. */
    private fun recorded(dir: File, vararg files: Pair<String, String>) {
        build(
            dir,
            "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"app\", \"lib\")\n",
            "build.gradle.kts" to "",
            "app/build.gradle.kts" to minimalBuild,
            "lib/build.gradle.kts" to minimalBuild,
            *listOf(oneClass, oneTest, secondClass, secondTest, classOrderByName).map { (path, text) -> "app/$path" to text }.toTypedArray(),
            "lib/src/main/java/dev/lib/Lib.java" to "package dev.lib;\npublic class Lib { public int one() { return 1; } }\n",
            "lib/src/test/java/dev/lib/LibTest.java" to """
                package dev.lib;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class LibTest { @Test void one() { assertEquals(1, new Lib().one()); } }
            """.trimIndent(),
            launcher to "//DEPS org.example:tool:1\nclass Launcher {}\n",
            *files,
        )
        committed(dir)
        runner(dir, "test").build()
    }

    private fun bump(dir: File, version: Int = 2) = File(dir, launcher).writeText("//DEPS org.example:tool:$version\nclass Launcher {}\n")

    private fun ran(dir: File) = ranTests(File(dir, "app")) + ranTests(File(dir, "lib"))

    private fun select(dir: File, vararg args: String): String {
        listOf("app", "lib").forEach { File(dir, "$it/build/test-results").deleteRecursively() }
        return runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", *args).build().output
    }

    private fun mapDirOf(dir: File, module: String) =
        File(dir, ".gradle/yoriwake").listFiles()!!.single { it.isDirectory && module in it.name }

    private fun assertLeftOut(output: String) =
        assertContains(output, "pathIgnore left out 1 changed paths (1 by 'default:loose-source'): $launcher")

    private fun assertStays(output: String, protection: String) =
        assertContains(output, "pathIgnore entry 'default:loose-source' matches $launcher, which stays in the change set ($protection)")

    @Test
    fun `a changed script in no source set runs no test with the setting, and every test without it`(@TempDir dir: File) {
        recorded(dir)
        bump(dir)

        val doctor = runner(dir, ":app:yoriwakeDoctorTest", "-Pyoriwake.base=HEAD").build().output
        assertContains(doctor, "looseSourcesUnread narrows: ")
        assertContains(doctor, launcher)
        runner(dir, ":app:yoriwakeExplainTest", "-Pyoriwake.base=HEAD", on).build()
        assertContains(
            File(mapDirOf(dir, "app"), "explain.json").readText(),
            """{ "path": "$launcher", "entry": "loose-source", "evidence": "not-read", "default": true }""",
        )
        val query = File(dir.parentFile, "query-${dir.name}")
        runner(dir, ":app:yoriwakeQuery", "-Pyoriwake.base=HEAD", "--output-dir=${query.absolutePath}", "--variants=default,looseSourcesUnread").build()
        val answer = query.listFiles()!!.single { it.extension == "json" && !it.name.startsWith("project-") }.readText()
        assertContains(answer.substringAfter("\"variants\"").substringAfter("\"looseSourcesUnread\": "), "\"fullRun\": false")
        assertContains(answer.substringAfter("\"variants\"").substringAfter("\"default\": "), "\"fullRun\": true")

        val output = select(dir, on)
        assertEquals(emptySet(), ran(dir), output)
        assertLeftOut(output)

        // The same tree without the setting: the tasks are not up to date with the narrowed result.
        val without = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output
        assertEquals(everyTest, ran(dir), without)
    }

    @Test
    fun `a second edit runs the task again, and a script taken out of git counts`(@TempDir dir: File) {
        recorded(dir)
        val added = ".jbang/New.java"
        File(dir, added).writeText("class New {}\n")
        val untracked = select(dir, on)
        assertEquals(everyTest, ran(dir), untracked)

        git(dir, "add", added)
        val tracked = select(dir, on)
        assertEquals(emptySet(), ran(dir), tracked)
        assertContains(tracked, "(1 by 'default:loose-source'): $added")

        fun again() = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", on).build()
        assertEquals(TaskOutcome.UP_TO_DATE, again().task(":app:test")?.outcome)
        File(dir, added).writeText("class New { int two; }\n")
        val edited = again()
        assertEquals(TaskOutcome.SUCCESS, edited.task(":app:test")?.outcome, edited.output)
        assertEquals(emptySet(), ran(dir), edited.output)

        git(dir, "rm", "-q", "-f", "--cached", added)
        val removed = again().output
        assertEquals(everyTest, ran(dir), removed)
    }

    @Test
    fun `a test that read the script runs with those after it in its JVM, and no other JVM's`(@TempDir dir: File) {
        val name = "../$launcher".reversed()
        recorded(
            dir,
            "app/src/test/java/dev/sample/BaReadsTest.java" to """
                package dev.sample;
                import java.nio.file.Files;
                import java.nio.file.Path;
                import org.junit.jupiter.api.Test;
                class BaReadsTest {
                    @Test void reads() throws Exception { Files.readString(Path.of(new StringBuilder("$name").reverse().toString())); }
                }
            """.trimIndent(),
        )
        bump(dir)

        val output = select(dir, on)

        assertEquals(setOf("dev.sample.BaReadsTest", "dev.sample.BetaTest"), ran(dir), output)
        assertContains(output, "$launcher was read at capture")
    }

    @Test
    fun `a script added to a directory a test reads whole runs every test`(@TempDir dir: File) {
        val name = "../.jbang".reversed()
        recorded(
            dir,
            "app/src/test/java/dev/sample/WalksTest.java" to """
                package dev.sample;
                import java.nio.file.Files;
                import java.nio.file.Path;
                import java.util.stream.Stream;
                import org.junit.jupiter.api.Test;
                class WalksTest {
                    @Test void walks() throws Exception {
                        try (Stream<Path> files = Files.walk(Path.of(new StringBuilder("$name").reverse().toString()))) {
                            for (Path file : (Iterable<Path>) files::iterator) if (Files.isRegularFile(file)) Files.readString(file);
                        }
                    }
                }
            """.trimIndent(),
        )
        File(dir, ".jbang/Added.java").writeText("class Added {}\n")
        git(dir, "add", ".jbang/Added.java")

        val output = select(dir, on)

        assertContains(ranTests(File(dir, "app")), "dev.sample.WalksTest", output)
        assertContains(output, "matches .jbang/Added.java, which stays in the change set (read-at-capture)")
        assertEquals(emptySet(), ranTests(File(dir, "lib")), output)
    }

    @Test
    fun `a class that holds the script's name, or a build script that names its directory, keeps it`(@TempDir dir: File) {
        val names = "app/src/test/java/dev/sample/NamesTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            class NamesTest { @Test void names() { "Launcher.java".length(); } }
        """.trimIndent()
        val named = File(dir, "named").apply { mkdirs() }
        recorded(named, names)
        bump(named)
        val inClass = select(named, on)
        assertContains(ran(named), "dev.sample.AlphaTest", inClass)
        assertStays(inClass, "named-in-classes")

        val scripted = File(dir, "scripted").apply { mkdirs() }
        recorded(scripted, "app/build.gradle.kts" to minimalBuild + "\nval launchers = \"\$rootDir/.jbang\"\n")
        bump(scripted)
        val inScript = select(scripted, on)
        assertEquals(everyTest, ran(scripted), inScript)
        assertStays(inScript, "named-in-build")
    }

    @Test
    fun `a convention plugin of an included build that names the script does not keep it`(@TempDir dir: File) {
        recorded(
            dir,
            "settings.gradle.kts" to
                "pluginManagement { includeBuild(\"build-logic\") }\nrootProject.name = \"sample\"\ninclude(\"app\", \"lib\")\n",
            "build-logic/settings.gradle.kts" to "",
            "build-logic/build.gradle.kts" to "plugins { `groovy-gradle-plugin` }\n",
            "build-logic/src/main/groovy/conventions.gradle" to "// formats .jbang/*.java\n",
            "app/build.gradle.kts" to minimalBuild.replace("jacoco\n", "jacoco\n            id(\"conventions\")\n"),
        )
        bump(dir)

        val output = select(dir, on)

        assertEquals(emptySet(), ran(dir), output)
        assertLeftOut(output)
    }

    @Test
    fun `a main class edited with the script runs that class's tests`(@TempDir dir: File) {
        recorded(dir)
        bump(dir)
        changeBeta(File(dir, "app"))

        val output = select(dir, "-Pyoriwake.looseSourcesUnread=true")

        assertEquals(setOf("dev.sample.BetaTest"), ran(dir), output)
        assertLeftOut(output)
    }

    @Test
    fun `a file of a module the tests do not reach, whose name the settings hold, runs nothing with the setting or without it`(@TempDir dir: File) {
        recorded(
            dir,
            "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"app\", \"lib\", \"tools\")\n",
            "tools/build.gradle.kts" to "",
            "tools/gen/Gen.java" to "class Gen {}\n",
        )
        File(dir, "tools/gen/Gen.java").writeText("class Gen { int two; }\n")

        val off = select(dir)
        assertEquals(emptySet(), ran(dir), off)

        val output = select(dir, on)
        assertEquals(emptySet(), ran(dir), output)
        assertEquals("narrowed", File(mapDirOf(dir, "app"), "decisions.tsv").readLines().first { it.startsWith("#!outcome\t") }.substringAfter('\t'))
    }
}
