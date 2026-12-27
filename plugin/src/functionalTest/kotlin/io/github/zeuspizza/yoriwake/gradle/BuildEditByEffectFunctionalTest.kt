package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * A changed build file is judged by what it does to the test task: when the test task runs its
 * tests with what the map recorded, the classpath and the class bytes decide what runs; when its
 * settings, arguments, environment, actions or the files the tasks it depends on write differ, or
 * the map recorded none of them, every test runs. Each edit that breaks a test runs that test. A
 * sibling module's script is judged the same way, as its effect is in the same record.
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
    fun `explain counts a variable the build now removes that was not set when its entry was stored`(@TempDir dir: File) {
        captured(dir)
        edit(dir, "build.gradle.kts", "tasks.test { useJUnitPlatform() }", "tasks.test { useJUnitPlatform(); environment.remove(\"DB_MODE\") }")
        fun explained(environment: Map<String, String>): String {
            runner(dir, "yoriwakeExplainTest", "--configuration-cache", "-Pyoriwake.base=HEAD").withEnvironment(environment).build()
            return File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory).resolve("explain.json").readText()
        }

        assertFalse("build-edit-inputs-changed" in explained(System.getenv() - "DB_MODE"))
        assertContains(explained(System.getenv() + ("DB_MODE" to "b")), "build-edit-inputs-changed")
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
        assertContains(output, "(Execute doFirst {} action, from class Build_gradle)")
        assertContains(decisionNotes(dir)[AgentContract.FULL_RUN_REASON_NOTE].orEmpty(), "from class Build_gradle")
    }

    @Test
    fun `an unnamed action a Groovy script adds to the test task is named by that script`(@TempDir dir: File) {
        captured(
            dir, minimalBuild, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\")\n",
            "beta/build.gradle" to "rootProject.tasks.named('test') { doFirst { println 'from beta' } }\n",
        )
        File(dir, "beta/build.gradle").appendText("// a comment the build ignores\n")

        val output = selecting(dir)

        assertEquals(all, ranTests(dir), output)
        assertEquals("build-edit-task-actions", refusal(dir), output)
        assertContains(output, "(Execute doFirst {} action, from build file 'beta/build.gradle')")
    }

    /** [minimalBuild], its tests on the JDK `-Pjvm` names. */
    private val onAJdk = minimalBuild.replace(
        "tasks.test { useJUnitPlatform() }",
        "tasks.test { useJUnitPlatform(); executable = providers.gradleProperty(\"jvm\").get() }",
    )

    private fun launcher(home: File) = File(home, "bin/java.exe").takeIf { it.isFile } ?: File(home, "bin/java")

    /** The JDK running this test, installed again at [home]; its files are copies, so an edit reaches only them. */
    private fun installedAgain(home: File): File {
        val running = File(System.getProperty("java.home")).canonicalFile
        running.copyRecursively(home)
        // Which the copy does not keep.
        running.walk().filter { it.isFile && it.canExecute() }.forEach { File(home, it.relativeTo(running).path).setExecutable(true) }
        return home
    }

    private fun onAJdkSelecting(dir: File, home: File): String {
        edit(dir, "gradle/libs.versions.toml", "version = \"1.0\"", "version = \"1.1\"")
        File(dir, "build/test-results").deleteRecursively()
        return runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pjvm=${launcher(home).path}").build().output
    }

    private fun capturedOnAJdk(dir: File, home: File) {
        build(dir, "build.gradle.kts" to onAJdk, oneClass, oneTest, secondClass, secondTest, classOrderByName, catalog)
        committed(dir)
        runner(dir, "test", "-Pjvm=${launcher(home).path}").build()
    }

    @Test
    fun `a build edit runs nothing extra when the same JDK is installed under another path`(@TempDir dir: File, @TempDir jdks: File) {
        capturedOnAJdk(dir, File(System.getProperty("java.home")).canonicalFile)

        val again = installedAgain(File(jdks, "jdk"))
        val output = onAJdkSelecting(dir, again)
        runner(dir, "yoriwakeExplainTest", "-Pyoriwake.base=HEAD", "-Pjvm=${launcher(again).path}").build()

        assertEquals(emptySet(), ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        val explained = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory).resolve("explain.json").readText()
        assertFalse("build-edit-inputs-changed" in explained, explained)
    }

    @Test
    fun `a build edit runs every test when the JDK at another path has another security configuration`(@TempDir dir: File, @TempDir jdks: File) {
        capturedOnAJdk(dir, File(System.getProperty("java.home")).canonicalFile)
        val other = installedAgain(File(jdks, "jdk"))
        File(other, "conf/security/java.security").apply { setWritable(true); appendText("\nsample.setting=1\n") }

        val output = onAJdkSelecting(dir, other)

        assertEquals(all, ranTests(dir), output)
        assertEquals("build-edit-inputs-changed", refusal(dir), output)
        assertContains(output, "property:javaLauncher.metadata")
    }

    /**
     * [minimalBuild] with GraalVM's native plugin, which adds an action to the test task. The newest
     * release, pinned so a change in its internals shows up here first.
     */
    private val graalVmBuild = minimalBuild.replace(
        "id(\"io.github.zeuspizza.yoriwake\")",
        "id(\"org.graalvm.buildtools.native\") version \"1.1.21\"\n    id(\"io.github.zeuspizza.yoriwake\")",
    )

    @Test
    fun `a build edit that leaves the test task as recorded runs nothing extra, GraalVM's native plugin applied`(@TempDir dir: File) {
        captured(dir, graalVmBuild)
        File(dir, "build.gradle.kts").appendText("\n// a comment the build ignores\n")

        val output = selecting(dir)

        assertEquals(emptySet(), ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
    }

    @Test
    fun `a build edit that adds an action named as the GraalVM plugin's runs every test`(@TempDir dir: File) {
        captured(dir, graalVmBuild)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { doFirst(\"cleanup test ids\") { println(\"before the tests\") } }\n")

        val output = selecting(dir)

        assertEquals(all, ranTests(dir), output)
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

    /** The sample whose `test` depends on `front`, which has an action and an output, and that on what [behind] names. */
    private fun behindAnAction(declared: String, behind: String) = minimalBuild.replace(
        "tasks.test { useJUnitPlatform() }",
        """
        $declared
        val front = tasks.register("front") {
            val done = layout.buildDirectory.file("front.txt")
            outputs.file(done)
            dependsOn($behind)
            doLast { done.get().asFile.writeText("done") }
        }
        tasks.test { useJUnitPlatform(); dependsOn(front) }
        """.trimIndent(),
    )

    private fun writer(name: String, file: String, text: String) = """
        val $name = tasks.register("$name") {
            val out = $file
            outputs.file(out)
            doLast { out.parentFile.mkdirs(); out.writeText("$text") }
        }
    """.trimIndent()

    private fun fileTest(assertion: String) = "src/test/java/dev/sample/FixtureTest.java" to """
        package dev.sample;
        import java.io.File;
        import java.nio.file.Files;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class FixtureTest { @Test void one() throws Exception { $assertion } }
    """.trimIndent()

    @Test
    fun `a build edit to what a task writes behind another with an action runs every test, however the test meets the file`(@TempDir dir: File) {
        val made = "layout.buildDirectory.file(\"made/x.txt\").get().asFile"
        val cases = mapOf(
            "folder" to Triple(behindAnAction(writer("back", made, "one"), "back"), "assertEquals(\"x.txt\", String.join(\",\", new File(\"build/made\").list()));", "made/x.txt" to "made/y.txt"),
            "size" to Triple(behindAnAction(writer("back", made, "one"), "back"), "assertEquals(3, new File(\"build/made/x.txt\").length());", "\"one\"" to "\"three\""),
            "outside" to Triple(
                behindAnAction(writer("back", "rootDir.resolve(\"../made-outside.txt\")", "one"), "back"),
                "assertEquals(\"one\", Files.readString(new File(\"../made-outside.txt\").toPath()));", "\"one\"" to "\"two\"",
            ),
            "chain" to Triple(
                behindAnAction(
                    writer("back", made, "one") + "\nval between = tasks.register(\"between\") { dependsOn(back) }\n" +
                        writer("middle", "layout.buildDirectory.file(\"middle.txt\").get().asFile", "middle") + "\nmiddle { dependsOn(between) }",
                    "middle",
                ),
                "assertEquals(3, new File(\"build/made/x.txt\").length());", "\"one\"" to "\"three\"",
            ),
        )
        cases.forEach { (name, case) ->
            val root = File(dir, "$name/sample").apply { mkdirs() }
            val (script, assertion, change) = case
            captured(root, script, fileTest(assertion))
            edit(root, "build.gradle.kts", change.first, change.second)
            if (name == "folder") File(root, "build/made").deleteRecursively()

            val output = failing(root)

            assertContains(output, "FixtureTest > one() FAILED")
            assertEquals("build-edit-dependency-outputs", refusal(root), "$name: $output")
        }
    }

    @Test
    fun `a build edit to what a task of an included build writes behind another with an action runs every test`(@TempDir dir: File) {
        val made = "layout.buildDirectory.file(\"made/x.txt\").get().asFile"
        build(
            dir, "build.gradle.kts" to behindAnAction("", "gradle.includedBuild(\"tool\").task(\":back\")"), oneClass, oneTest, secondClass, secondTest,
            classOrderByName, "tool/settings.gradle.kts" to "rootProject.name = \"tool\"\n",
            "tool/build.gradle.kts" to writer("back", made, "\${System.getProperty(\"made\")}") +
                "\nback { inputs.property(\"text\", System.getProperty(\"made\")) }\n",
            "gradle.properties" to "systemProp.made=one\n", fileTest("assertEquals(3, new File(\"tool/build/made/x.txt\").length());"),
        )
        File(dir, "settings.gradle.kts").appendText("\nincludeBuild(\"tool\")\n")
        committed(dir)
        runner(dir, "test").build()
        // The included build's own files run every test anyway.
        edit(dir, "gradle.properties", "one", "three")

        val output = failing(dir)

        assertContains(output, "FixtureTest > one() FAILED")
        assertEquals("build-edit-dependency-outputs", refusal(dir), output)
    }

    @Test
    fun `a build edit still runs nothing extra where a task off the classpath takes in what the modules compile`(@TempDir dir: File) {
        // Behind `front`: a sibling's jar, made after a task that writes something else each time, a task without
        // outputs, and a `node_modules`. `late` is in no build here, and only an order ties `installed` to it.
        val script = behindAnAction(
            """
            val installed = tasks.register<Sync>("installed") { from(project(":beta").tasks.named("jar")); into(layout.buildDirectory.dir("installed")) }
            val lint = tasks.register("lint") { doLast { } }
            val npm = tasks.register("npm") {
                val out = layout.buildDirectory.dir("web/node_modules").get().asFile
                outputs.dir(out)
                outputs.upToDateWhen { false }
                doLast { File(out, "cache.txt").writeText(System.nanoTime().toString()) }
            }
            installed { dependsOn(lint, npm) }
            ${writer("late", "layout.buildDirectory.file(\"late.txt\").get().asFile", "one")}
            late { dependsOn("front") }
            installed { mustRunAfter(late) }
            """.trimIndent(),
            "installed",
        )
        build(
            dir, "build.gradle.kts" to script, oneClass, oneTest, secondClass, secondTest, classOrderByName, catalog,
            "beta/build.gradle.kts" to """
                plugins { `java-library` }
                val stamp = tasks.register("stamp") {
                    val out = layout.buildDirectory.file("stamp.txt")
                    outputs.file(out)
                    outputs.upToDateWhen { false }
                    doLast { out.get().asFile.writeText(System.nanoTime().toString()) }
                }
                tasks.jar { dependsOn(stamp) }
            """.trimIndent(),
            "beta/src/main/java/dev/beta/Beta.java" to "package dev.beta;\npublic class Beta { }\n",
        )
        File(dir, "settings.gradle.kts").appendText("\ninclude(\"beta\")\n")
        committed(dir)
        runner(dir, "test").build()
        edit(dir, "build.gradle.kts", "\"one\"", "\"two\"")

        val output = selecting(dir)

        assertEquals(emptySet(), ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
    }

    /**
     * The sample with a classpath entry Gradle cannot list before the task writing it ran, as AGP's
     * instrumented classes are, and a file another task writes that a test reads by path.
     */
    private val transformedClasspath = minimalBuild.replace(
        "tasks.test { useJUnitPlatform() }",
        """
        abstract class Transform : DefaultTask() {
            @get:OutputDirectory abstract val outDir: DirectoryProperty
            @TaskAction fun write() { outDir.get().dir("classes").asFile.mkdirs() }
        }
        val transform = tasks.register<Transform>("transform") { outDir.set(layout.buildDirectory.dir("transformed")) }
        val fixture = tasks.register("fixture") {
            val out = layout.buildDirectory.file("fixtures/value.txt")
            outputs.file(out)
            doLast { out.get().asFile.writeText("1") }
        }
        tasks.test {
            useJUnitPlatform()
            classpath += files(transform.flatMap { it.outDir }.map { it.dir("classes") })
            dependsOn(fixture)
        }
        """.trimIndent(),
    )

    private val fixtureReader = "src/test/java/dev/sample/FixtureTest.java" to """
        package dev.sample;
        import java.nio.file.Files;
        import java.nio.file.Path;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class FixtureTest { @Test void one() throws Exception { assertEquals("1", Files.readString(Path.of("build/fixtures/value.txt"))); } }
    """.trimIndent()

    @Test
    fun `a build edit that leaves the test task as recorded runs nothing extra, a classpath entry written by a task`(@TempDir dir: File) {
        captured(dir, transformedClasspath, fixtureReader)
        edit(dir, "gradle/libs.versions.toml", "version = \"1.0\"", "version = \"1.1\"")

        val output = selecting(dir)

        assertEquals(emptySet(), ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
    }

    @Test
    fun `a file a task the test task depends on writes runs every test when the build changes it, a classpath entry written by a task`(@TempDir dir: File) {
        captured(dir, transformedClasspath, fixtureReader)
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

    /** The two-class sample, with [script], beside a sibling `beta` built by [betaScript]; [files] added, committed and captured. */
    private fun capturedWithSibling(dir: File, betaScript: String, script: String = minimalBuild, vararg files: Pair<String, String>) =
        captured(
            dir, script,
            "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\")\n",
            "beta/build.gradle.kts" to betaScript,
            *files,
        )

    /** `beta` as a library on the tested classpath, with a class only [gammaTest] loads. */
    private val gammaClass = "beta/src/main/java/dev/beta/Gamma.java" to """
        package dev.beta;
        public class Gamma { public int add(int a, int b) { return a + b; } }
    """.trimIndent()

    private val gammaTest = "src/test/java/dev/sample/GammaTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class GammaTest { @Test void adds() { assertEquals(3, new dev.beta.Gamma().add(1, 2)); } }
    """.trimIndent()

    private val usesBeta = minimalBuild + "\ndependencies { implementation(project(\":beta\")) }\n"

    private val betaLibrary = "plugins { `java-library` }\ndescription = \"one\"\n"

    @Test
    fun `a sibling's script edit that leaves the test task as recorded runs nothing extra`(@TempDir dir: File) {
        capturedWithSibling(dir, betaLibrary, usesBeta, gammaClass, gammaTest)
        edit(dir, "beta/build.gradle.kts", "\"one\"", "\"two\"")

        val output = selecting(dir)

        assertEquals(emptySet(), ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        assertContains(output, "beta/build.gradle.kts leave what the test task runs its tests with as the map recorded it")
    }

    @Test
    fun `a sibling's compiler option that rewrites its classes runs the tests that loaded one`(@TempDir dir: File) {
        capturedWithSibling(dir, betaLibrary, usesBeta, gammaClass, gammaTest)
        File(dir, "beta/build.gradle.kts").appendText("tasks.withType<JavaCompile>().configureEach { options.compilerArgs.add(\"-parameters\") }\n")

        val output = selecting(dir)

        assertEquals(setOf("dev.sample.GammaTest"), ranTests(dir), output)
    }

    /** Off the tested classpath, the sibling's script names the tested project's test output, which keeps its edits. */
    @Test
    fun `a sibling's script that names the tested project, edited without reaching its test task, runs nothing extra`(@TempDir dir: File) {
        val beta = """
            plugins { java }
            repositories { mavenCentral() }
            val tested = project(":").the<SourceSetContainer>()["test"].output
            dependencies {
                testImplementation(tested)
                testImplementation(platform("org.junit:junit-bom:5.11.4"))
                testImplementation("org.junit.jupiter:junit-jupiter")
            }
        """.trimIndent() + "\n"
        capturedWithSibling(dir, beta)
        edit(dir, "beta/build.gradle.kts", "    testImplementation(\"org.junit.jupiter:junit-jupiter\")\n", "")

        val output = selecting(dir)

        assertEquals(emptySet(), ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
    }

    @Test
    fun `a sibling's script that sets a variable on every test task runs every test, and the test it breaks fails`(@TempDir dir: File) {
        val reader = "src/test/java/dev/sample/EnvironmentTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class EnvironmentTest { @Test void variable() { assertEquals("1", System.getenv("FROM_BETA")); } }
        """.trimIndent()
        val beta = "plugins { java }\nrootProject.allprojects { tasks.withType<Test>().configureEach { environment(\"FROM_BETA\", \"1\") } }\n"
        capturedWithSibling(dir, beta, minimalBuild, reader)
        edit(dir, "beta/build.gradle.kts", "\"FROM_BETA\", \"1\"", "\"FROM_BETA\", \"2\"")

        val output = failing(dir)

        assertContains(output, "EnvironmentTest > variable() FAILED")
        assertEquals("build-edit-inputs-changed", refusal(dir), output)
    }

    @Test
    fun `a sibling's script that adds an action to the test task runs every test`(@TempDir dir: File) {
        capturedWithSibling(dir, "plugins { java }\n")
        File(dir, "beta/build.gradle.kts").appendText("rootProject.tasks.named<Test>(\"test\") { doFirst { println(\"from beta\") } }\n")

        val output = selecting(dir)

        assertEquals(all, ranTests(dir), output)
        assertEquals("build-edit-task-actions", refusal(dir), output)
    }

    /** Beside the root, where no read is recorded: only the task's action says what it writes, and it declares no outputs. */
    @Test
    fun `a sibling's task without outputs that the test task depends on runs every test when its script changes, and the test it breaks fails`(@TempDir dir: File) {
        val reader = "src/test/java/dev/sample/SeedTest.java" to """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class SeedTest {
                @Test void one() throws Exception {
                    Path root = Path.of("").toAbsolutePath();
                    assertEquals("1", Files.readString(root.resolveSibling(root.getFileName() + "-seed.txt")));
                }
            }
        """.trimIndent()
        val beta = """
            tasks.register("seed") {
                val seeded = rootDir.parentFile.resolve(rootDir.name + "-seed.txt")
                doLast { seeded.writeText("1") }
            }
        """.trimIndent() + "\n"
        val script = minimalBuild.replace("tasks.test { useJUnitPlatform() }", "tasks.test { useJUnitPlatform(); dependsOn(\":beta:seed\") }")
        capturedWithSibling(dir, beta, script, reader)
        edit(dir, "beta/build.gradle.kts", "writeText(\"1\")", "writeText(\"2\")")

        val output = failing(dir)

        assertContains(output, "SeedTest > one() FAILED")
        assertEquals("build-edit-task-actions", refusal(dir), output)
    }

    /** A test reading `value` from [resource] on its classpath, as [expected]. */
    private fun valueTest(resource: String, expected: String = "1") = "src/test/java/dev/sample/ValueTest.java" to """
        package dev.sample;
        import java.util.Properties;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class ValueTest {
            @Test void one() throws Exception {
                Properties properties = new Properties();
                try (var in = getClass().getResourceAsStream("/$resource")) { properties.load(in); }
                assertEquals("$expected", properties.getProperty("value"));
            }
        }
    """.trimIndent()

    // Declared as an input, as Gradle does not track what `expand` is given: else the task stays up to date.
    private val expanded = "val value = \"1\"\ntasks.processResources { inputs.property(\"value\", value); expand(\"value\" to value) }\n"

    @Test
    fun `a sibling's jar a build edit changes runs every test, a classpath entry written by a task`(@TempDir dir: File) {
        val versionTest = "src/test/java/dev/sample/VersionTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class VersionTest { @Test void one() { assertEquals("1", dev.beta.Gamma.class.getPackage().getImplementationVersion()); } }
        """.trimIndent()
        val stamped = betaLibrary + "tasks.jar { manifest { attributes(\"Implementation-Version\" to \"1\") } }\n"
        capturedWithSibling(
            dir, stamped, transformedClasspath + "\ndependencies { implementation(project(\":beta\")) }\n",
            gammaClass, versionTest, fixtureReader,
        )
        edit(dir, "beta/build.gradle.kts", "to \"1\"", "to \"2\"")

        val output = failing(dir)

        assertContains(output, "VersionTest > one() FAILED")
        assertEquals("build-edit-dependency-outputs", refusal(dir), output)
    }

    @Test
    fun `a build edit runs every test, naming why, when a task the test task depends on declares no outputs, whatever its inputs`(@TempDir dir: File) {
        val script = minimalBuild.replace(
            "tasks.test { useJUnitPlatform() }",
            """
            // Gradle fingerprints the value by serializing it; only its text cannot be read.
            class Opaque : java.io.Serializable { override fun toString(): String = error("no text for this value") }
            val prepare = tasks.register("prepare") {
                inputs.property("opaque", Opaque())
                doLast { }
            }
            tasks.test { useJUnitPlatform(); dependsOn(prepare) }
            """.trimIndent(),
        )
        captured(dir, script)
        File(dir, "build.gradle.kts").appendText("\n// a comment the build ignores\n")

        val output = selecting(dir)

        assertEquals(all, ranTests(dir), output)
        assertEquals("build-edit-task-actions", refusal(dir), output)
        assertContains(output, ":prepare, which declares no outputs")
    }

    @Test
    fun `a resource a sibling's script expands differently runs the test that reads it, and it fails`(@TempDir dir: File) {
        capturedWithSibling(
            dir, betaLibrary + expanded, usesBeta,
            "beta/src/main/resources/beta.properties" to "value=${'$'}{value}\n", valueTest("beta.properties"),
        )
        edit(dir, "beta/build.gradle.kts", "val value = \"1\"", "val value = \"2\"")

        val output = failing(dir)

        assertContains(output, "ValueTest > one() FAILED")
    }

    @Test
    fun `a resource the tested module's script expands differently runs the test that reads it, and it fails`(@TempDir dir: File) {
        captured(dir, minimalBuild + "\n" + expanded, "src/main/resources/own.properties" to "value=${'$'}{value}\n", valueTest("own.properties"))
        edit(dir, "build.gradle.kts", "val value = \"1\"", "val value = \"2\"")

        val output = failing(dir)

        assertContains(output, "ValueTest > one() FAILED")
    }

    @Test
    fun `a sibling's jar a build edit gives directory entries runs the test that looked for the directory, and it fails`(@TempDir dir: File) {
        // Gradle's jar task writes an entry for every directory, so the sibling writes its jar again as a tool that writes none.
        val packing = "import java.util.zip.ZipEntry\nimport java.util.zip.ZipFile\nimport java.util.zip.ZipOutputStream\n" + betaLibrary + """
            tasks.jar {
                val listed = false
                inputs.property("listed", listed)
                doLast {
                    val file = outputs.files.singleFile
                    val kept = ZipFile(file).use { zip ->
                        zip.entries().asSequence().filter { listed || !it.isDirectory }.map { it.name to zip.getInputStream(it).readBytes() }.toList()
                    }
                    ZipOutputStream(file.outputStream()).use { out ->
                        for ((name, content) in kept) {
                            out.putNextEntry(ZipEntry(name))
                            out.write(content)
                            out.closeEntry()
                        }
                    }
                }
            }
        """.trimIndent() + "\n"
        val folderTest = "src/test/java/dev/sample/FolderTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertNull;
            class FolderTest { @Test void none() { assertNull(getClass().getClassLoader().getResource("templates/")); } }
        """.trimIndent()
        capturedWithSibling(dir, packing, usesBeta, gammaClass, gammaTest, "beta/src/main/resources/templates/a.txt" to "a", folderTest)
        edit(dir, "beta/build.gradle.kts", "val listed = false", "val listed = true")

        val output = failing(dir)

        assertContains(output, "FolderTest > none() FAILED")
        assertEquals("classpath-files-changed", refusal(dir), output)
        assertContains(output, "beta.jar (its directory entries changed)")
    }

    @Test
    fun `a package an incremental build leaves empty in a sibling's jar runs nothing extra`(@TempDir dir: File) {
        val beta = "plugins { kotlin(\"jvm\") }\nrepositories { mavenCentral() }\nkotlin { jvmToolchain(21) }\n"
        val kept = "beta/src/main/kotlin/dev/beta/Kept.kt" to "package dev.beta\n\nclass Kept\n"
        capturedWithSibling(dir, beta, kotlinBuild + "\ndependencies { implementation(project(\":beta\")) }\n", kept)
        val extra = File(dir, "beta/src/main/kotlin/dev/extra").apply { mkdirs() }
        File(extra, "Extra.kt").writeText("package dev.extra\n\nclass Extra\n")
        runner(dir, ":beta:jar").build()
        extra.deleteRecursively()
        // An empty change set runs every test.
        changeBeta(dir)

        val output = selecting(dir)

        val names = java.util.zip.ZipFile(File(dir, "beta/build/libs/beta.jar")).use { zip -> zip.entries().asSequence().map { it.name }.toList() }
        assertContains(names, "dev/extra/", "the compiler leaves no empty directory, so this shows nothing")
        assertFalse("dev/extra/Extra.class" in names, names.toString())
        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
    }

    /** The project's version, set in the root `gradle.properties`, names `beta`'s jar on the tested classpath. */
    private val versioned = "gradle.properties" to "version=1.2\n"

    @Test
    fun `a version bump that renames a sibling's jar runs nothing extra`(@TempDir dir: File) {
        capturedWithSibling(dir, betaLibrary, usesBeta, gammaClass, gammaTest, versioned)
        edit(dir, "gradle.properties", "1.2", "1.3")

        val output = selecting(dir)

        assertEquals(emptySet(), ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        assertContains(output, "gradle.properties leave what the test task runs its tests with as the map recorded it")
    }

    @Test
    fun `a version bump that renames a sibling's jar runs the test reading a resource it moved, and it fails`(@TempDir dir: File) {
        val betaScript = betaLibrary +
            "val value = version.toString()\ntasks.processResources { inputs.property(\"value\", value); expand(\"value\" to value) }\n"
        capturedWithSibling(
            dir, betaScript, usesBeta, gammaClass, gammaTest, versioned,
            "beta/src/main/resources/beta.properties" to "value=${'$'}{value}\n", valueTest("beta.properties", "1.2"),
        )
        edit(dir, "gradle.properties", "1.2", "1.3")

        val output = failing(dir)

        assertContains(output, "ValueTest > one() FAILED")
        assertEquals(setOf("dev.sample.ValueTest"), ranTests(dir), output)
    }

    @Test
    fun `a version bump that renames a sibling's jar stamping it in its manifest runs every test`(@TempDir dir: File) {
        val betaScript = betaLibrary + "tasks.jar { manifest { attributes(\"Implementation-Version\" to version.toString()) } }\n"
        capturedWithSibling(dir, betaScript, usesBeta, gammaClass, gammaTest, versioned)
        edit(dir, "gradle.properties", "1.2", "1.3")

        val output = selecting(dir)

        assertEquals(all + "dev.sample.GammaTest", ranTests(dir), output)
        assertEquals("classpath-files-changed", refusal(dir), output)
    }

    @Test
    fun `a sibling's own gradle properties edit that leaves the test task as recorded runs nothing extra`(@TempDir dir: File) {
        capturedWithSibling(dir, betaLibrary, usesBeta, gammaClass, gammaTest, "beta/gradle.properties" to "POM_NAME=one\n")
        edit(dir, "beta/gradle.properties", "one", "two")

        val output = selecting(dir)

        assertEquals(emptySet(), ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        assertContains(output, "beta/gradle.properties leave what the test task runs its tests with as the map recorded it")
    }

    @Test
    fun `a sibling's own gradle properties key the test task reads runs every test`(@TempDir dir: File) {
        val beta = "plugins { java }\nval flag = property(\"flag\").toString()\n" +
            "rootProject.allprojects { tasks.withType<Test>().configureEach { environment(\"FLAG\", flag) } }\n"
        capturedWithSibling(dir, beta, minimalBuild, "beta/gradle.properties" to "flag=1\n")
        edit(dir, "beta/gradle.properties", "flag=1", "flag=2")

        val output = selecting(dir)

        assertEquals(all, ranTests(dir), output)
        assertEquals("build-edit-inputs-changed", refusal(dir), output)
    }

    @Test
    fun `under doFirstEnvironmentStrict a build edit runs every test of a task with a listener of its own`(@TempDir dir: File) {
        val strict = "-Pyoriwake.doFirstEnvironmentStrict"
        // Outside the root, where no read is recorded: only the listener's body says what it writes.
        val reader = "src/test/java/dev/sample/FlagTest.java" to """
            package dev.sample;
            import java.nio.file.*;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class FlagTest {
                @Test void one() throws Exception {
                    Path flag = Path.of(System.getProperty("flag"));
                    System.out.println("for a listener of the output");
                    for (int i = 0; i < 50 && !(Files.exists(flag) && Files.size(flag) > 0); i++) Thread.sleep(100);
                    assertEquals("1", Files.readString(flag));
                }
            }
        """.trimIndent()
        val listeners = mapOf(
            "suite" to "beforeSuite(KotlinClosure1<TestDescriptor, Unit>({ flag.writeText(\"1\") }))",
            "each" to "beforeTest(KotlinClosure1<TestDescriptor, Unit>({ flag.writeText(\"1\") }))",
            "object" to """addTestListener(object : TestListener {
                    override fun beforeSuite(suite: TestDescriptor) { flag.writeText("1") }
                    override fun afterSuite(suite: TestDescriptor, result: TestResult) {}
                    override fun beforeTest(testDescriptor: TestDescriptor) {}
                    override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {}
                })""",
            "output" to "addTestOutputListener { _, _ -> flag.writeText(\"1\") }",
            "gone" to "beforeSuite(KotlinClosure1<TestDescriptor, Unit>({ flag.writeText(\"1\") })) // gone",
        )
        val script = "import org.gradle.api.tasks.testing.TestDescriptor\nimport org.gradle.api.tasks.testing.TestListener\n" +
            "import org.gradle.api.tasks.testing.TestResult\n$minimalBuild\n" + listeners.entries.joinToString("\n") { (name, listener) ->
                """
                tasks.register<Test>("$name") {
                    useJUnitPlatform()
                    testClassesDirs = sourceSets.test.get().output.classesDirs
                    classpath = sourceSets.test.get().runtimeClasspath
                    val flag = rootDir.parentFile.resolve(rootDir.name + "-$name.txt")
                    systemProperty("flag", flag.absolutePath)
                    $listener
                }
                """.trimIndent()
            }
        build(dir, "build.gradle.kts" to script, oneClass, reader)
        committed(dir)
        val tasks = listeners.keys.toTypedArray()
        runner(dir, *tasks).build()
        val build = File(dir, "build.gradle.kts")
        fun edit() = build.writeText(build.readText().lines().filterNot { it.endsWith("// gone") }.joinToString("\n").replace("writeText(\"1\")", "writeText(\"2\")"))
        fun run(vararg arguments: String): Pair<Set<String>, String> {
            File(dir, "build/test-results").deleteRecursively()
            listeners.keys.forEach { File(dir.parentFile, "${dir.name}-$it.txt").delete() }
            val output = runner(dir, *tasks, "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "--continue", *arguments).run().output
            return tasks.filterTo(sortedSetOf()) { task -> File(dir, "build/test-results/$task").listFiles { f: File -> f.name.endsWith(".xml") }.orEmpty().isNotEmpty() } to output
        }

        edit()
        val (without, narrowed) = run()
        assertEquals(emptySet(), without, "the setting is what counts them\n$narrowed")
        build.writeText(script)
        runner(dir, *tasks, strict).build()
        edit()
        val (ran, output) = run(strict)

        assertEquals(listeners.keys.toSortedSet(), ran, output)
        assertEquals(emptyList(), tasks.filterNot { "Execution failed for task ':$it'" in output }, output)
        for (named in listOf("beforeSuite {}", "beforeTest {}", "addTestListener(Build_gradle)", "addTestOutputListener(Build_gradle)")) {
            assertContains(output, "(listener $named), whose code no record shows")
        }
        assertContains(output, "differs from the map's record (setting:listeners)")
        val doctor = runner(dir, "yoriwakeDoctorSuite").build().output
        assertContains(doctor, "doFirstEnvironmentStrict closes a gap")
        assertContains(doctor, "listener beforeSuite {}")
    }

    @Test
    fun `a wrapper edit keeps forcing`(@TempDir dir: File) {
        captured(dir, minimalBuild, "gradle/wrapper/gradle-wrapper.properties" to "distributionUrl=https\\://services.gradle.org/distributions/gradle-9.0-bin.zip\n")
        edit(dir, "gradle/wrapper/gradle-wrapper.properties", "9.0", "9.1")

        val output = selecting(dir)

        assertEquals(all, ranTests(dir), output)
        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"], output)
    }

    @Test
    fun `a build edit to a secret property recorded under a key still runs every test, and shows neither value`(@TempDir dir: File) {
        val environment = System.getenv() + ("YORIWAKE_FINGERPRINT_KEY" to "0123456789abcdef0123456789abcdef")
        // Left out of the environment comparison, so only the test task's record holds it.
        val script = minimalBuild.replace(
            "tasks.test { useJUnitPlatform() }",
            "tasks.test { useJUnitPlatform(); systemProperty(\"db.password\", \"hunter2\") }\nyoriwake { systemPropertyIgnore.add(\"db.password\") }",
        )
        build(dir, "build.gradle.kts" to script, oneClass, oneTest, secondClass, secondTest, classOrderByName, catalog)
        committed(dir)
        runner(dir, "test").withEnvironment(environment).build()
        val blocks = File(dir, ".gradle/yoriwake").walk().single { it.name == "test-inputs-blocks.tsv" }.readText()
        assertContains(blocks, "secret:system-properties/db.password\thmac:")
        edit(dir, "build.gradle.kts", "hunter2", "hunter3")
        File(dir, "build/test-results").deleteRecursively()

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").withEnvironment(environment).build().output

        assertEquals(all, ranTests(dir), output)
        assertEquals("build-edit-inputs-changed", refusal(dir), output)
        assertContains(output, "secret:system-properties/db.password")
        assertEquals(false, "hunter" in output, output)
    }
}
