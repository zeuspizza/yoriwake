package io.github.zeuspizza.yoriwake.gradle

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A sibling's jar that reaches the test classpath through an artifact transform. Gradle runs a
 * transform when something lists the classpath, once a build, so one listed before the jar is built
 * fails the build, or hands the tests the classes an earlier build left.
 */
class EarlyClasspathFunctionalTest : FunctionalTestSupport() {

    /** Rewrites every jar on `app`'s classpaths, and notes one of a module that is not there yet, with who asked. */
    private val rewriting = """
        abstract class Rewrite : TransformAction<TransformParameters.None> {
            @get:InputArtifact abstract val input: Provider<FileSystemLocation>
            override fun transform(outputs: TransformOutputs) {
                val jar = input.get().asFile
                val root = generateSequence(jar) { it.parentFile }.firstOrNull { File(it, "settings.gradle.kts").isFile }
                if (root != null && !jar.exists()) {
                    val asked = Throwable().stackTrace.filter { "yoriwake" in it.className }.take(4).joinToString(" < ")
                    File(root, ".gradle/early.txt").appendText(jar.name + " by " + asked + "\n")
                }
                jar.copyTo(outputs.file("rewritten-" + jar.name))
            }
        }
        val rewritten = Attribute.of("rewritten", Boolean::class.javaObjectType)
        dependencies {
            attributesSchema { attribute(rewritten) }
            artifactTypes.getByName("jar") { attributes.attribute(rewritten, false) }
            registerTransform(Rewrite::class) { from.attribute(rewritten, false); to.attribute(rewritten, true) }
        }
        configurations.matching { it.isCanBeResolved && it.name.endsWith("Classpath", ignoreCase = true) }.configureEach {
            attributes.attribute(rewritten, true)
            attributes.attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        }
    """.trimIndent()

    private fun source(name: String, value: Int) = "package dev.$name;\npublic class Value { public int get() { return $value; } }\n"

    private fun testOf(name: String, module: String) = """
        package dev.app;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class $name { @Test void value() { assertEquals(1, new dev.$module.Value().get()); } }
    """.trimIndent()

    /**
     * Tasks the test task depends on, and an input of its own, that hold transformed jars as a copy, an
     * archive and a tree do: each lists them in its own way when it is asked for its files.
     */
    private val copying = """
        val measured by configurations.creating {
            isCanBeConsumed = false
            attributes.attribute(rewritten, true)
            attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
            attributes.attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        }
        dependencies { measured(project(":apart")) }
        val stage = tasks.register<Sync>("stage") { from(measured); from(configurations.testRuntimeClasspath); into(layout.buildDirectory.dir("stage")) }
        val pack = tasks.register<Zip>("pack") {
            from(measured) { include("*.jar") }
            destinationDirectory = layout.buildDirectory.dir("pack")
        }
        val unpack = tasks.register<Sync>("unpack") {
            from(measured.elements.map { it.toList() })
            into(layout.buildDirectory.dir("unpack"))
        }
        val rest = tasks.register<Sync>("rest") {
            from(files("build.gradle.kts") - measured)
            // Gradle schedules nothing for what is taken away.
            dependsOn(measured)
            into(layout.buildDirectory.dir("rest"))
        }
        val joined = tasks.register<Sync>("joined") {
            from(measured.elements.zip(providers.provider { 1 }) { jars, _ -> jars.toList() })
            from(measured.elements.orElse(emptySet()))
            from(measured.elements)
            // Gradle schedules nothing for either by itself.
            dependsOn(measured)
            into(layout.buildDirectory.dir("joined"))
        }
        tasks.named<Test>("test") { dependsOn(stage, pack, unpack, rest, joined); inputs.files(measured.asFileTree.matching { include("*.jar") }) }
    """.trimIndent()

    /** Under `-Pagent`, test JVMs that start with a Java agent yoriwake reviewed, whose class it looks for on their classpath. */
    private val attaching = """
        val agents by configurations.creating
        dependencies { agents("net.bytebuddy:byte-buddy-agent:1.18.17") }
        if (providers.gradleProperty("agent").isPresent) {
            tasks.withType<Test>().configureEach { jvmArgs("-javaagent:" + agents.singleFile.absolutePath) }
        }
    """.trimIndent()

    /** `app`, whose tests use `lib` and whose second suite, run after them, uses `other` as well. */
    private fun sample(dir: File, transforms: String = rewriting, plugins: String = "") {
        build(
            dir,
            "settings.gradle.kts" to "",
            "lib/build.gradle.kts" to "plugins { `java-library` }",
            "lib/src/main/java/dev/lib/Value.java" to source("lib", 1),
            "other/build.gradle.kts" to "plugins { `java-library` }",
            "other/src/main/java/dev/other/Value.java" to source("other", 1),
            // On no classpath of `app`.
            "apart/build.gradle.kts" to "plugins { `java-library` }",
            "apart/src/main/java/dev/apart/Value.java" to source("apart", 1),
            "app/build.gradle.kts" to """
                plugins { java; jacoco; id("io.github.zeuspizza.yoriwake")$plugins }
                testing {
                    suites {
                        val test by getting(JvmTestSuite::class) { useJUnitJupiter("5.11.4") }
                        register<JvmTestSuite>("integrationTest") {
                            useJUnitJupiter("5.11.4")
                            dependencies { implementation(project(":other")) }
                            targets.all { testTask { mustRunAfter(test) } }
                        }
                    }
                }
                dependencies { testImplementation(project(":lib")) }
            """.trimIndent() + "\n" + transforms,
            "app/src/main/java/dev/app/App.java" to "package dev.app;\npublic class App { }\n",
            "app/src/test/java/dev/app/LibTest.java" to testOf("LibTest", "lib"),
            "app/src/integrationTest/java/dev/app/OtherTest.java" to testOf("OtherTest", "other"),
        )
        File(dir, "settings.gradle.kts").writeText(
            """
            pluginManagement { repositories { gradlePluginPortal(); mavenCentral() } }
            dependencyResolutionManagement { repositories { mavenCentral() } }
            rootProject.name = "sample"
            include("lib", "other", "apart", "app")
            """.trimIndent(),
        )
        committed(dir)
    }

    /** As `runner`, without the configuration cache, which hides what a build resolved while it was configured. */
    private fun uncached(dir: File, vararg args: String) = runner(dir).withArguments(*args, "--stacktrace", "--no-watch-fs")

    private fun clean(dir: File) = listOf("lib", "other", "apart", "app").forEach { File(dir, "$it/build").deleteRecursively() }

    private fun breakLib(dir: File) = File(dir, "lib/src/main/java/dev/lib/Value.java").writeText(source("lib", 2))

    private val selecting = arrayOf("-Pyoriwake.select", "-Pyoriwake.base=HEAD")

    @Test
    fun `tests run on the jar this build makes, not on the one an earlier build left`(@TempDir dir: File) {
        for (mode in listOf(emptyArray(), selecting)) {
            val project = File(dir, "mode${mode.size}").apply { mkdirs() }
            sample(project)
            runner(project, ":app:test").build()
            breakLib(project)

            val broken = uncached(project, ":app:test", *mode).buildAndFail()

            assertEquals(TaskOutcome.FAILED, broken.task(":app:test")?.outcome, broken.output)
            assertContains(broken.output, "LibTest > value() FAILED")
        }
    }

    @Test
    fun `a clean build runs its tests`(@TempDir dir: File) {
        sample(dir)

        val recorded = uncached(dir, ":app:test", "--warning-mode=all").build()
        assertFalse("output of an artifact transform" in recorded.output, recorded.output)
        clean(dir)
        val selected = uncached(dir, ":app:test", *selecting).build()

        assertEquals(TaskOutcome.SUCCESS, recorded.task(":app:test")?.outcome)
        assertContains(recorded.output, "map updated")
        assertEquals(TaskOutcome.SUCCESS, selected.task(":app:test")?.outcome)
    }

    @Test
    fun `a later suite's classpath is not resolved as an earlier one starts`(@TempDir dir: File) {
        sample(dir)

        val both = uncached(dir, ":app:test", ":app:integrationTest").build()

        assertEquals(TaskOutcome.SUCCESS, both.task(":app:test")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, both.task(":app:integrationTest")?.outcome)
    }

    @Test
    fun `nothing asks for a module's jar before the build made it, whatever the run`(@TempDir dir: File) {
        sample(dir, rewriting + "\n" + copying + "\n" + attaching)
        val suites = arrayOf(":app:test", ":app:integrationTest")
        runner(dir, *suites).build()
        val early = File(dir, ".gradle/early.txt")
        val runs = listOf(
            "recording" to suites,
            "selecting" to arrayOf(*suites, *selecting),
            // The content of a changed path a tag may name, or the tests may have written, is judged by the classpath.
            "selecting past written files" to arrayOf(*suites, *selecting, "-Pyoriwake.testWrittenPathsUnread"),
            "explaining beside a selecting run" to arrayOf(":app:yoriwakeExplainTest", *suites, *selecting, "-Pyoriwake.testWrittenPathsUnread"),
            "explaining beside a selecting run whose test JVM starts with an agent" to
                arrayOf(":app:yoriwakeExplainTest", *suites, *selecting, "-Pyoriwake.javaAgentStrict", "-Pagent"),
            "observing" to arrayOf(*suites, "-Pyoriwake.observe", "-Pyoriwake.base=HEAD"),
            "budgeted" to arrayOf(*suites, "-Pyoriwake.isolatedCaptureBudget=3x"),
            "explaining" to arrayOf(":app:yoriwakeExplainTest", *suites, "-Pyoriwake.base=HEAD"),
            "asking" to arrayOf(":app:yoriwakeQuery", "--file=lib/src/main/java/dev/lib/Value.java", *suites),
            "checking up" to arrayOf(":app:yoriwakeDoctorTest", *suites),
            "auditing" to arrayOf(":app:yoriwakeAuditTest", *suites),
        )
        // A sibling's change is what has a selecting run ask which modules the task reaches, a build file's which tasks write for it.
        File(dir, "lib/src/main/java/dev/lib/Value.java").appendText("// changed\n")
        File(dir, "app/build.gradle.kts").appendText("\n// changed\n")
        File(dir, "app/out.log").writeText("written\n")
        val found = mutableListOf<String>()
        for ((name, arguments) in runs) for (cached in listOf(false, true)) {
            clean(dir)
            early.delete()
            val result = (if (cached) runner(dir, *arguments) else uncached(dir, *arguments)).run()
            val how = "$name, ${if (cached) "with" else "without"} the configuration cache"
            if (early.isFile) found += "$how: ${early.readText()}"
            for (suite in suites) {
                val outcome = result.task(suite)?.outcome
                if (outcome != TaskOutcome.SUCCESS) found += "$how: $suite $outcome\n${result.output.lines().takeLast(30).joinToString("\n")}"
            }
        }
        assertTrue(found.isEmpty(), found.joinToString("\n\n"))
    }

    /** Its test classes are the first suite's, its classpath its own: narrower, so not every task of that suite's has run. */
    @Test
    fun `a test task with a classpath of its own resolves no more than that`(@TempDir dir: File) {
        sample(
            dir,
            rewriting + "\n" + """
                val slimRuntimeOnly by configurations.creating {
                    attributes.attribute(rewritten, true)
                    attributes.attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
                }
                dependencies {
                    slimRuntimeOnly(project(":lib")); slimRuntimeOnly("org.junit.jupiter:junit-jupiter:5.11.4")
                    slimRuntimeOnly("org.junit.platform:junit-platform-launcher:1.11.4")
                    testRuntimeOnly(project(":apart"))
                }
                val slim = tasks.register<Test>("slim") {
                    useJUnitPlatform()
                    testClassesDirs = sourceSets.test.get().output.classesDirs
                    classpath = sourceSets.test.get().output + slimRuntimeOnly
                }
                tasks.test { mustRunAfter(slim) }
            """.trimIndent(),
        )

        val both = uncached(dir, ":app:slim", ":app:test").build()

        assertEquals(TaskOutcome.SUCCESS, both.task(":app:slim")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, both.task(":app:test")?.outcome)
        assertFalse(File(dir, ".gradle/early.txt").exists())
    }

    @Test
    fun `a sibling behind a transform still selects the tests that use it, and only a change it reaches`(@TempDir dir: File) {
        sample(dir)
        runner(dir, ":app:test").build()
        File(dir, "apart/src/main/java/dev/apart/Value.java").appendText("// changed\n")
        val unrelated = uncached(dir, ":app:test", *selecting).build().output
        // Whether the module reaches the task is asked of every input of the build: unknown, it would run everything.
        assertFalse("running everything" in unrelated, unrelated)
        assertFalse(File(dir, "app/build/test-results/test/TEST-dev.app.LibTest.xml").isFile, unrelated)
        File(dir, "lib/src/main/java/dev/lib/Value.java").writeText(source("lib", 1).replace("return 1", "return 2 - 1"))
        File(dir, "app/build/test-results").deleteRecursively()

        val output = uncached(dir, ":app:test", *selecting).build().output

        assertTrue(File(dir, "app/build/test-results/test/TEST-dev.app.LibTest.xml").isFile, output)
    }

    @Test
    fun `a module whose jar only a dependency of the test task transforms still counts as reached`(@TempDir dir: File) {
        sample(dir, rewriting + "\ntasks.test { dependsOn(\":lib:measure\") }")
        // In another project: `app` declares no dependency on `apart`, and no task of `apart` is among its test task's.
        File(dir, "lib/build.gradle.kts").writeText(
            "plugins { `java-library` }\n" + rewriting + "\n" + """
                val measured by configurations.creating {
                    isCanBeConsumed = false
                    attributes.attribute(rewritten, true)
                    attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
                    attributes.attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
                }
                dependencies { measured(project(":apart")) }
                tasks.register("measure") {
                    val jars: FileCollection = measured
                    val size = layout.buildDirectory.file("size.txt")
                    inputs.files(jars)
                    outputs.file(size)
                    doLast { size.get().asFile.writeText(jars.sumOf { it.length() }.toString()) }
                }
            """.trimIndent(),
        )
        commit(dir, "a sibling's task measures another's jar")
        runner(dir, ":app:test").build()
        File(dir, "apart/src/main/java/dev/apart/Value.java").writeText(source("apart", 2))
        File(dir, "app/build/test-results").deleteRecursively()

        val output = uncached(dir, ":app:test", *selecting).build().output

        // What the tests read of it by path, no record shows.
        assertTrue(File(dir, "app/build/test-results/test/TEST-dev.app.LibTest.xml").isFile, output)
    }

    @Test
    fun `a module whose transformed jar the test task takes by its elements counts as reached, from a reused configuration too`(@TempDir root: File) {
        val published = "dependencies { api(project(\":apart\")) }"
        // No resolution of the tool names what its jar holds, only the tasks that make it.
        val bundled = "val inside by configurations.creating\ndependencies { inside(project(\":apart\")) }\ntasks.jar { from(inside) }"
        for ((cached, uses) in listOf(true to published, false to published, true to bundled)) {
            val dir = File(root, "$cached${uses.length}").apply { mkdirs() }
            sample(
                dir,
                rewriting + "\n" + """
                    val tool by configurations.creating {
                        isCanBeConsumed = false
                        attributes.attribute(rewritten, true)
                        attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
                        attributes.attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
                    }
                    dependencies { tool(project(":other")) }
                    tasks.test { inputs.files(tool.elements) }
                """.trimIndent(),
            )
            // `app` declares `other` for the tool alone, and names `apart` nowhere.
            File(dir, "other/build.gradle.kts").appendText("\n$uses\n")
            File(dir, "app/build.gradle.kts").run { writeText(readText().replace("dependencies { implementation(project(\":other\")) }", "")) }
            File(dir, "app/src/integrationTest").deleteRecursively()
            commit(dir, "the tests start with a tool of another module's")
            fun run(vararg arguments: String) = if (cached) runner(dir, *arguments) else uncached(dir, *arguments)
            run(":app:test").build()

            File(dir, "apart/src/main/java/dev/apart/Value.java").writeText(source("apart", 2))

            fun tested(): String {
                File(dir, "app/build/test-results").deleteRecursively()
                val output = run(":app:test", *selecting).build().output
                assertTrue(File(dir, "app/build/test-results/test/TEST-dev.app.LibTest.xml").isFile, "cached=$cached, $uses\n$output")
                return output
            }
            tested()
            // Stores the entry over the map that run recorded, for the next one to load.
            assertEquals(TaskOutcome.UP_TO_DATE, run(":app:test", *selecting).build().task(":app:test")?.outcome)
            val again = tested()
            if (cached) {
                assertContains(again, "Reusing configuration cache")
                // The first edit since that recording joins the change set; the next keeps the entry it stored.
                File(dir, "apart/src/main/java/dev/apart/Value.java").writeText(source("apart", 3))
                tested()
                File(dir, "apart/src/main/java/dev/apart/Value.java").writeText(source("apart", 4))
                assertContains(tested(), "Reusing configuration cache")
            }
        }
    }

    @Test
    fun `a plugin that turns a module's jar into a Java module has its tests run on the jar this build makes`(@TempDir dir: File) {
        sample(
            dir,
            "extraJavaModuleInfo { failOnMissingModuleInfo.set(false); automaticModule(\"lib.jar\", \"dev.lib\"); automaticModule(\"other.jar\", \"dev.other\") }",
            "; id(\"org.gradlex.extra-java-module-info\") version \"1.9\"",
        )
        uncached(dir, ":app:test").build()
        breakLib(dir)

        val broken = uncached(dir, ":app:test").buildAndFail()

        assertContains(broken.output, "LibTest > value() FAILED")
    }
}
