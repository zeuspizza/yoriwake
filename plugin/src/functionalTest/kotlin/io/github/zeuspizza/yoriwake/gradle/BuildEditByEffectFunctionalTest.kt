package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * A changed build file is judged by what it does to the test task: when the test task runs its
 * tests with what the map recorded, the classpath and the class bytes decide what runs; when its
 * settings, arguments, environment, actions or the files the tasks it depends on write differ, or
 * the map recorded none of them, every test runs. Each edit that breaks a test runs that test.
 */
class BuildEditByEffectFunctionalTest : FunctionalTestSupport() {

    private val catalog = "gradle/libs.versions.toml" to "[plugins]\nformatter = { id = \"dev.formatter\", version = \"1.0\" }\n"

    /** The two-class sample under [script], with [files], committed and captured. */
    private fun captured(dir: File, script: String = minimalBuild, vararg files: Pair<String, String>) {
        build(dir, "build.gradle.kts" to script, oneClass, oneTest, secondClass, secondTest, classOrderByName, catalog, *files)
        committed(dir)
        runner(dir, "test").build()
    }

    private fun selecting(dir: File): String {
        File(dir, "build/test-results").deleteRecursively()
        return runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output
    }

    private fun failing(dir: File): String {
        File(dir, "build/test-results").deleteRecursively()
        return runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").buildAndFail().output
    }

    private fun edit(dir: File, path: String, from: String, to: String) =
        File(dir, path).writeText(File(dir, path).readText().replace(from, to).also { check(it != File(dir, path).readText()) { "$from not in $path" } })

    private fun refusal(dir: File) = decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE]

    private val all = setOf("dev.sample.AlphaTest", "dev.sample.BetaTest")

    @Test
    fun `a build edit that leaves the test task as recorded runs nothing extra, JaCoCo applied`(@TempDir dir: File) {
        captured(dir)
        edit(dir, "gradle/libs.versions.toml", "version = \"1.0\"", "version = \"1.1\"")
        File(dir, "build.gradle.kts").appendText("\n// a comment the build ignores\n")

        val output = selecting(dir)

        assertEquals(emptySet(), ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        assertContains(output, "build.gradle.kts, gradle/libs.versions.toml leave what the test task runs its tests with as the map recorded it")
    }

    @Test
    fun `a build edit to the test task's settings, environment or working directory runs every test`(@TempDir dir: File) {
        val edits = listOf(
            "tasks.test { useJUnitPlatform() }" to "tasks.test { useJUnitPlatform { excludeTags(\"slow\") } }",
            "tasks.test { useJUnitPlatform() }" to "tasks.test { useJUnitPlatform(); environment(\"FEATURE\", \"on\") }",
            "tasks.test { useJUnitPlatform() }" to "tasks.test { useJUnitPlatform(); environment.remove(\"PATH\") }",
            "tasks.test { useJUnitPlatform() }" to "tasks.test { useJUnitPlatform(); workingDir = file(\"src\") }",
        )
        edits.forEachIndexed { index, (from, to) ->
            val root = File(dir, "case$index").apply { mkdirs() }
            captured(root)
            edit(root, "build.gradle.kts", from, to)

            val output = selecting(root)

            assertEquals(all, ranTests(root), "$to: $output")
            assertEquals("build-edit-inputs-changed", refusal(root), "$to: $output")
        }
    }

    @Test
    fun `an action the build adds to the test task runs every test when a build file changes, and the test it breaks fails`(@TempDir dir: File) {
        // Outside the root, where no read is recorded: only the action's body says what it writes.
        val reader = "src/test/java/dev/sample/FlagTest.java" to """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class FlagTest { @Test void one() throws Exception { assertEquals("1", Files.readString(Path.of(System.getProperty("flag")))); } }
        """.trimIndent()
        val script = minimalBuild.replace(
            "tasks.test { useJUnitPlatform() }",
            """
            tasks.test {
                useJUnitPlatform()
                val flag = rootDir.parentFile.resolve(rootDir.name + "-flag.txt")
                systemProperty("flag", flag.absolutePath)
                doFirst { flag.writeText("1") }
            }
            """.trimIndent(),
        )
        captured(dir, script, reader)
        edit(dir, "build.gradle.kts", "writeText(\"1\")", "writeText(\"2\")")

        val output = failing(dir)

        assertContains(output, "FlagTest > one() FAILED")
        assertEquals("build-edit-task-actions", refusal(dir), output)
    }

    @Test
    fun `a file a task the test task depends on writes, read by path, runs every test when the build changes it`(@TempDir dir: File) {
        val reader = "src/test/java/dev/sample/FixtureTest.java" to """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class FixtureTest { @Test void one() throws Exception { assertEquals("1", Files.readString(Path.of("build/fixtures/value.txt"))); } }
        """.trimIndent()
        val script = minimalBuild.replace(
            "tasks.test { useJUnitPlatform() }",
            """
            val fixture = tasks.register("fixture") {
                val out = layout.buildDirectory.file("fixtures/value.txt")
                outputs.file(out)
                doLast { out.get().asFile.writeText("1") }
            }
            tasks.test { useJUnitPlatform(); dependsOn(fixture) }
            """.trimIndent(),
        )
        captured(dir, script, reader)
        edit(dir, "build.gradle.kts", "writeText(\"1\")", "writeText(\"2\")")

        val output = failing(dir)

        assertContains(output, "FixtureTest > one() FAILED")
        assertEquals("build-edit-dependency-outputs", refusal(dir), output)
    }

    @Test
    fun `a file the build writes while configuring, read by path, runs its reader when the build changes it`(@TempDir dir: File) {
        val reader = "src/test/java/dev/sample/ZuluConfigTest.java" to """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class ZuluConfigTest { @Test void one() throws Exception { assertEquals("1", Files.readString(Path.of("build/conf/value.txt"))); } }
        """.trimIndent()
        val script = minimalBuild + "\nfile(\"build/conf\").mkdirs(); file(\"build/conf/value.txt\").writeText(\"1\")\n"
        captured(dir, script, reader)
        edit(dir, "build.gradle.kts", "writeText(\"1\")", "writeText(\"2\")")

        val output = failing(dir)

        assertContains(output, "ZuluConfigTest > one() FAILED")
        assertContains(output, "file(s) the build writes run from that read")
    }

    @Test
    fun `a compiler option that rewrites every class runs every test that loaded one`(@TempDir dir: File) {
        captured(dir)
        File(dir, "build.gradle.kts").appendText("\ntasks.withType<JavaCompile>().configureEach { options.compilerArgs.add(\"-parameters\") }\n")

        val output = selecting(dir)

        assertEquals(all, ranTests(dir), output)
    }

    @Test
    fun `a library a build edit adds to the classpath runs every test`(@TempDir dir: File) {
        captured(dir)
        edit(dir, "build.gradle.kts", "testImplementation(\"org.junit.jupiter:junit-jupiter\")", "testImplementation(\"org.junit.jupiter:junit-jupiter\")\n    testImplementation(\"org.junit.jupiter:junit-jupiter-migrationsupport\")")

        val output = selecting(dir)

        assertEquals(all, ranTests(dir), output)
        assertEquals("dependency-added", refusal(dir), output)
    }

    @Test
    fun `a map recorded without the test task's inputs runs every test on a build edit, and the next capture records them`(@TempDir dir: File) {
        captured(dir)
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        File(mapDir, "test-inputs.tsv").delete()
        File(mapDir, "test-inputs-blocks.tsv").delete()
        File(dir, "build.gradle.kts").appendText("\n// one\n")

        val first = selecting(dir)

        assertEquals(all, ranTests(dir), first)
        assertEquals("build-edit-inputs-unrecorded", refusal(dir), first)

        runner(dir, "test").build()
        File(dir, "build.gradle.kts").appendText("// two\n")
        val second = selecting(dir)

        assertEquals(emptySet(), ranTests(dir), second)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], second)
        assertContains(second, "leave what the test task runs its tests with as the map recorded it")
    }

    @Test
    fun `a wrapper edit keeps forcing`(@TempDir dir: File) {
        captured(dir, minimalBuild, "gradle/wrapper/gradle-wrapper.properties" to "distributionUrl=https\\://services.gradle.org/distributions/gradle-9.0-bin.zip\n")
        edit(dir, "gradle/wrapper/gradle-wrapper.properties", "9.0", "9.1")

        val output = selecting(dir)

        assertEquals(all, ranTests(dir), output)
        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"], output)
    }
}
