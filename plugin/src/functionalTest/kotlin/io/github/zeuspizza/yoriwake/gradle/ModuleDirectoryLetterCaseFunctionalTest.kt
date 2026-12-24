package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains

/**
 * A build script that names a module's directory in another letter case than the disk has, as macOS and
 * Windows let it. The module is still the one its files are read from, so an edit in it stays a change:
 * each edit breaks the test that reads it, so a skip is a passing build and a run is a failing one.
 */
class ModuleDirectoryLetterCaseFunctionalTest : FunctionalTestSupport() {

    @BeforeEach
    fun `the file system ignores case`(@TempDir dir: File) {
        File(dir, "probe").writeText("")
        assumeTrue(File(dir, "PROBE").exists(), "the file system tells letter cases apart")
    }

    private fun selectingFails(
        dir: File,
        vararg files: Pair<String, String>,
        changed: Pair<String, String>,
        tasks: List<String> = listOf("test"),
        failed: String = "FixtureTest > maxIsThree()",
    ) {
        build(
            dir,
            "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\")\n",
            "build.gradle.kts" to minimalBuild,
            "beta/build.gradle.kts" to "plugins { java }\n",
            oneClass, oneTest, *files,
        )
        committed(dir)
        runner(dir, *tasks.toTypedArray()).build()
        File(dir, changed.first).writeText(changed.second)
        File(dir, "build/test-results").deleteRecursively()
        val output = runner(dir, *tasks.toTypedArray(), "-Pyoriwake.select", "-Pyoriwake.base=HEAD").buildAndFail().output
        assertContains(output, "$failed FAILED")
    }

    /** Reads the first `.fixture` below [root] as `3`; no class names the file or the module. */
    private fun walkingTest(root: String) = "src/test/java/dev/sample/FixtureTest.java" to """
        package dev.sample;
        import java.nio.file.*;
        import java.util.stream.Stream;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class FixtureTest {
            @Test void maxIsThree() throws Exception {
                try (Stream<Path> files = Files.walk(Paths.get($root))) {
                    assertEquals("3", Files.readString(files.filter(p -> p.toString().endsWith(".fixture")).findFirst().get()).trim());
                }
            }
        }
    """.trimIndent()

    private val fixture = "beta/src/fixtures/max.fixture" to "3"

    /** beta's script, not the tested project's, wires the path, so no script the tested project reads names beta. */
    private fun wiredByBeta(line: String) = "beta/build.gradle.kts" to "plugins { java }\nrootProject.tasks.withType<Test>().configureEach { $line }\n"

    private val thing = "beta/src/main/java/dev/beta/Thing.java" to "package dev.beta; public class Thing { public int n() { return 3; } }"
    private val changedThing = thing.first to thing.second.replace("3", "4")
    private val thingTest = "src/test/java/dev/sample/FixtureTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class FixtureTest { @Test void maxIsThree() { assertEquals(3, new dev.beta.Thing().n()); } }
    """.trimIndent()

    @Test
    fun `an input of the test task`(@TempDir dir: File) = selectingFails(
        dir, wiredByBeta("inputs.dir(rootProject.file(\"Beta/src/fixtures\"))"), fixture, walkingTest("\"\""), changed = fixture.first to "4",
    )

    @Test
    fun `a system property`(@TempDir dir: File) = selectingFails(
        dir, wiredByBeta("systemProperty(\"fixtures\", rootProject.file(\"Beta/src/fixtures\").path)"), fixture,
        walkingTest("System.getProperty(\"fixtures\")"), changed = fixture.first to "4",
    )

    private val copied = "tasks.register<Copy>(\"copied\") {\n    from(fileTree(\"%s\") { include(\"**/*.fixture\") })\n" +
        "    into(layout.buildDirectory.dir(\"copied\"))\n}\n" +
        "tasks.test { dependsOn(\"copied\"); systemProperty(\"copied\", file(\"build/copied\").path) }\n"

    @Test
    fun `a pattern a task the test depends on copies by`(@TempDir dir: File) = selectingFails(
        dir, "build.gradle.kts" to minimalBuild + "\n" + copied.format("Beta/src"), fixture,
        walkingTest("System.getProperty(\"copied\")"), changed = fixture.first to "4",
    )

    @Test
    fun `a tree above the module a task the test depends on copies from`(@TempDir dir: File) = selectingFails(
        dir, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"libs:beta\")\n",
        "build.gradle.kts" to minimalBuild + "\n" + copied.format("Libs"),
        "libs/beta/build.gradle.kts" to "", "libs/${fixture.first}" to "3",
        walkingTest("System.getProperty(\"copied\")"), changed = "libs/${fixture.first}" to "4",
    )

    /** What an earlier build left there: an order alone, so the test task depends on no task of beta. */
    private fun afterBeta(task: String) = "listOf(\"compileTestJava\", \"test\").forEach { tasks.named(it) { mustRunAfter(\":beta:$task\") } }\n"

    @Test
    fun `an entry of the test classpath`(@TempDir dir: File) = selectingFails(
        dir, "build.gradle.kts" to minimalBuild + "\ndependencies { testImplementation(files(\"Beta/build/classes/java/main\")) }\n" + afterBeta("classes"),
        thing, thingTest, changed = changedThing, tasks = listOf(":beta:classes", ":test"),
    )

    @Test
    fun `a jar on the test classpath`(@TempDir dir: File) = selectingFails(
        dir, "build.gradle.kts" to minimalBuild + "\ndependencies { testImplementation(files(\"Beta/build/libs/beta.jar\")) }\n" + afterBeta("jar"),
        thing, thingTest, changed = changedThing, tasks = listOf(":beta:jar", ":test"),
    )

    @Test
    fun `a source directory`(@TempDir dir: File) = selectingFails(
        dir, "build.gradle.kts" to minimalBuild + "\nsourceSets.main { java.srcDir(\"Beta/src/main/java\") }\n",
        thing, thingTest, changed = changedThing,
    )

    @Test
    fun `a file the tested project's script reads as it configures`(@TempDir dir: File) = selectingFails(
        dir, "build.gradle.kts" to minimalBuild + "\ntasks.test { environment(\"FROM_BETA\", file(\"Beta/src/limits.txt\").readText().trim()) }\n",
        "beta/src/limits.txt" to "3",
        "src/test/java/dev/sample/FixtureTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class FixtureTest { @Test void maxIsThree() { assertEquals("3", System.getenv("FROM_BETA")); } }
        """.trimIndent(),
        changed = "beta/src/limits.txt" to "4",
    )

    /** What each `project(...).projectDir` line leaves of a dependency on the module. */
    private val onBeta = "build.gradle.kts" to minimalBuild + "\ndependencies { testImplementation(project(\":beta\")) }\n"

    private fun moved(path: String, to: String) = "project(\"$path\").projectDir = File(rootDir, \"$to\")\n"

    @Test
    fun `a project directory set in the settings`(@TempDir dir: File) = selectingFails(
        dir, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\")\n" + moved(":beta", "Beta"),
        onBeta, thing, thingTest, changed = changedThing,
    )

    /** A `package.json` in a directory no project holds makes it a Node project, whose files are no change. */
    @Test
    fun `a project directory set in the settings that holds a package json`(@TempDir dir: File) = selectingFails(
        dir, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\")\n" + moved(":beta", "Beta"),
        "beta/package.json" to "{}", "beta/data/max.fixture" to "3", onBeta,
        walkingTest("\"\""), changed = "beta/data/max.fixture" to "4",
    )

    /** The module above it, whose directory the settings spell as the disk does, is then the nearest one to the edited file. */
    @Test
    fun `a project directory set in the settings below another module's`(@TempDir dir: File) = selectingFails(
        dir, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"libs\", \"libs:beta\")\n" + moved(":libs:beta", "Libs/beta"),
        "build.gradle.kts" to minimalBuild + "\ndependencies { testImplementation(project(\":libs:beta\")) }\n",
        "libs/build.gradle.kts" to "", "libs/beta/build.gradle.kts" to "plugins { java }\n",
        "libs/${thing.first}" to thing.second, thingTest, changed = "libs/${thing.first}" to changedThing.second,
    )
}
