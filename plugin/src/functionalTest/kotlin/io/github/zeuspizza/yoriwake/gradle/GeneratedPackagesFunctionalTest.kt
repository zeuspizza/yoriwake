package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.wiring.StartScope
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A package only generated sources declare: in the host's JaCoCo report and in the map, from a clean build on. */
class GeneratedPackagesFunctionalTest : FunctionalTestSupport() {

    /** Copies `templates` into the build directory and compiles it with the main sources; every line must be covered. */
    private val generating = """

        val generate = tasks.register<Copy>("generate") {
            val factor = providers.gradleProperty("factor").getOrElse("2")
            inputs.property("factor", factor)
            from("templates")
            into(layout.buildDirectory.dir("gen"))
            expand("factor" to factor)
        }
        sourceSets.main { java.srcDir(generate) }
        tasks.jacocoTestReport { dependsOn(tasks.test); reports { xml.required.set(true) } }
        tasks.jacocoTestCoverageVerification {
            dependsOn(tasks.test)
            violationRules { rule { limit { minimum = "1.0".toBigDecimal() } } }
        }
    """.trimIndent()

    private val made = "templates/org/gen/Made.java" to """
        package org.gen;
        public class Made { public int times(int n) { return n * ${'$'}{factor}; } }
    """.trimIndent()

    private val madeTest = "src/test/java/dev/sample/MadeTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertTrue;
        class MadeTest { @Test void passes() { assertTrue(new org.gen.Made().times(1) > 0); } }
    """.trimIndent()

    /** Rewrites every jar on the classpaths of the project that applies it. */
    private val rewriting = """
        abstract class Rewrite : TransformAction<TransformParameters.None> {
            @get:InputArtifact abstract val input: Provider<FileSystemLocation>
            override fun transform(outputs: TransformOutputs) {
                input.get().asFile.let { it.copyTo(outputs.file("rewritten-" + it.name)) }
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

    private val checks = arrayOf("test", "jacocoTestReport", "jacocoTestCoverageVerification")

    private fun sample(dir: File, extra: String = "", script: String = minimalBuild) =
        build(dir, "build.gradle.kts" to script + "\n" + generating + "\n" + extra, oneClass, oneTest, made, madeTest)

    private fun report(dir: File) = File(dir, "build/reports/jacoco/test/jacocoTestReport.xml").readText()
        .replace(Regex("<sessioninfo[^>]*/>"), "")

    /** The report of a build without the plugin, whose verification passes; the build output is then deleted. */
    private fun withoutThePlugin(dir: File): String {
        runner(dir, *checks, "-Pyoriwake.disabled").build()
        return report(dir).also {
            assertContains(it, "org/gen/Made")
            File(dir, "build").deleteRecursively()
        }
    }

    private fun mapDir(dir: File) = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)

    private fun scopeOf(dir: File) = File(mapDir(dir), AgentContract.EFFECTIVE_SCOPE_FILE).takeIf(File::isFile)
        ?.readLines()?.filter { it.startsWith("include\t") }?.map { it.removePrefix("include\t") }

    private fun loadedScope(dir: File) = File(mapDir(dir), AgentContract.LOADED_SCOPE_FILE).takeIf(File::isFile)?.readLines()

    private fun BuildResult.outcome(task: String) = task(task)?.outcome

    @Test
    fun `a clean build's report and verification are those of a build without the plugin`(@TempDir dir: File) {
        sample(dir)
        val expected = withoutThePlugin(dir)

        val stored = runner(dir, *checks).build()

        assertEquals(expected, report(dir))
        assertContains(stored.output, "includes=[dev.sample.*, org.gen.*]")
        assertEquals(listOf("dev.sample.*", "org.gen.*"), scopeOf(dir))
        assertEquals(listOf("dev.sample", "org.gen"), loadedScope(dir))
        assertFalse(StartScope.file(mapDir(dir)).exists())
    }

    @Test
    fun `a reused configuration and the build cache give the same report`(@TempDir dir: File) {
        sample(dir)
        val expected = withoutThePlugin(dir)
        // The first run unpacks the agent jar onto the classpath, so its result is not the next one's.
        runner(dir, *checks, "--build-cache").build()
        runner(dir, *checks, "--build-cache").build()
        File(dir, "build").deleteRecursively()
        runner(dir, *checks, "--build-cache").build()
        File(dir, "build").deleteRecursively()

        val cached = runner(dir, *checks, "--build-cache").build()

        assertEquals(TaskOutcome.FROM_CACHE, cached.outcome(":test"))
        assertEquals(expected, report(dir))
        runner(dir, *checks, "--rerun-tasks").build()
        val reused = runner(dir, *checks, "--rerun-tasks").build()
        assertContains(reused.output, "Configuration cache entry reused")
        assertEquals(expected, report(dir))
        assertEquals(listOf("dev.sample.*", "org.gen.*"), scopeOf(dir))
    }

    @Test
    fun `the build after a clean one runs no test again and reuses its configuration`(@TempDir dir: File) {
        sample(dir)
        // Unpacks the agent jar onto the classpath, which changes the task's inputs once per checkout.
        runner(dir, "test").build()
        File(dir, "build").deleteRecursively()
        File(dir, ".gradle/configuration-cache").deleteRecursively()
        runner(dir, *checks).build()
        val first = report(dir)

        val second = runner(dir, *checks).build()

        assertContains(second.output, "Configuration cache entry reused")
        assertEquals(TaskOutcome.UP_TO_DATE, second.outcome(":test"))
        assertEquals(first, report(dir))
        assertEquals(listOf("dev.sample.*", "org.gen.*"), scopeOf(dir))
    }

    @Test
    fun `a sibling module's generated package counts in the module that tests it`(@TempDir dir: File) {
        val conventions = minimalBuild.replace("repositories { mavenCentral() }", "")
        build(
            dir,
            "build.gradle.kts" to "",
            // Its jar lies in the root's build directory, not in its own.
            "lib/build.gradle.kts" to conventions + "\n" + generating +
                "\ntasks.jar { destinationDirectory = rootProject.layout.buildDirectory.dir(\"libs\") }",
            "lib/templates/org/gen/Made.java" to made.second,
            "lib/src/main/java/dev/lib/Used.java" to "package dev.lib;\npublic class Used { public int one() { return 1; } }",
            "off/build.gradle.kts" to conventions + "\n" + generating,
            "off/templates/org/off/Other.java" to "package org.off;\npublic class Other { }",
            "app/build.gradle.kts" to conventions + "\ndependencies { implementation(project(\":lib\")) }\n" +
                "// On the graph, not on the classpath.\ntasks.test { dependsOn(\":off:classes\") }",
            "app/${oneClass.first}" to oneClass.second,
            "app/${madeTest.first}" to madeTest.second,
        )
        File(dir, "settings.gradle.kts").writeText(
            "rootProject.name = \"sample\"\ndependencyResolutionManagement { repositories { mavenCentral() } }\n" +
                "include(\"lib\", \"app\", \"off\")\n",
        )

        val output = runner(dir, ":app:test").build().output

        assertContains(output, "includes=[dev.lib.*, dev.sample.*, org.gen.*] ")
        assertEquals(setOf("org/gen/Made"), classesHitIn(setOf("org/gen/Made"), File(dir, "app/build/jacoco/test.exec")))
    }

    /** The second suite's jar is not built when the first suite starts: resolving it there would fail the build. */
    @Test
    fun `a sibling behind a transform has its generated package counted, and a later suite's is left alone`(@TempDir dir: File) {
        val conventions = minimalBuild.replace("repositories { mavenCentral() }", "")
        build(
            dir,
            "build.gradle.kts" to "",
            "lib/build.gradle.kts" to conventions + "\n" + generating,
            "lib/templates/org/gen/Made.java" to made.second,
            "other/build.gradle.kts" to conventions + "\n" + generating,
            "other/templates/org/other/Made.java" to made.second.replace("package org.gen;", "package org.other;"),
            "app/build.gradle.kts" to conventions + "\n" + """
                dependencies { testImplementation(project(":lib")) }
                testing {
                    suites {
                        register<JvmTestSuite>("integrationTest") {
                            useJUnitJupiter("5.11.4")
                            dependencies { implementation(project(":other")) }
                            targets.all { testTask { mustRunAfter(tasks.test) } }
                        }
                    }
                }
            """.trimIndent() + "\n" + rewriting,
            "app/${oneClass.first}" to oneClass.second,
            "app/${madeTest.first}" to madeTest.second,
            "app/src/integrationTest/java/dev/sample/OtherTest.java" to
                madeTest.second.replace("MadeTest", "OtherTest").replace("org.gen", "org.other"),
        )
        File(dir, "settings.gradle.kts").writeText(
            "rootProject.name = \"sample\"\ndependencyResolutionManagement { repositories { mavenCentral() } }\n" +
                "include(\"lib\", \"other\", \"app\")\n",
        )

        // Without the configuration cache, which has Gradle resolve a classpath before the build starts.
        val output = runner(dir).withArguments(":app:test", ":app:integrationTest", "--stacktrace").build().output

        assertContains(output, Regex(":app:test map=.* includes=\\[dev.sample.\\*, org.gen.\\*] "))
        assertContains(output, Regex(":app:integrationTest map=.* includes=\\[dev.sample.\\*, org.other.\\*] "))
        assertEquals(setOf("org/gen/Made"), classesHitIn(setOf("org/gen/Made"), File(dir, "app/build/jacoco/test.exec")))
    }

    @Test
    fun `a classpath only a task's output can list still has the modules in their build directories counted`(@TempDir dir: File) {
        val conventions = minimalBuild.replace("repositories { mavenCentral() }", "")
        build(
            dir,
            "build.gradle.kts" to "",
            "lib/build.gradle.kts" to conventions + "\n" + generating,
            "lib/templates/org/gen/Made.java" to made.second,
            // Its jar lies outside its build directory.
            "away/build.gradle.kts" to conventions + "\n" + generating + "\ntasks.jar { destinationDirectory = rootDir.resolve(\"jars\") }",
            "away/templates/org/away/Made.java" to made.second.replace("package org.gen;", "package org.away;"),
            "app/build.gradle.kts" to conventions + "\n" + """
                dependencies { implementation(project(":lib")); implementation(project(":away")) }
                val list = layout.buildDirectory.file("list.txt")
                val write = tasks.register("write") { outputs.file(list); doLast { list.get().asFile.writeText("extra") } }
                tasks.test { classpath += files(write.map { list.get().asFile.readLines() }) }
            """.trimIndent(),
            "app/${oneClass.first}" to oneClass.second,
            "app/${madeTest.first}" to madeTest.second,
        )
        File(dir, "settings.gradle.kts").writeText(
            "rootProject.name = \"sample\"\ndependencyResolutionManagement { repositories { mavenCentral() } }\n" +
                "include(\"lib\", \"away\", \"app\")\n",
        )

        val output = runner(dir).withArguments(":app:test", "--stacktrace").build().output

        assertContains(output, "includes=[dev.sample.*, org.away.*, org.gen.*] ")

        File(dir, "app/build.gradle.kts").appendText("\n" + rewriting)
        assertTrue(File(dir, "app/build/list.txt").delete())
        val rewritten = runner(dir).withArguments(":app:test", "--stacktrace").build().output

        assertContains(rewritten, "could not add the compiled packages to JaCoCo's scope (whether :away, :lib is on its classpath is not known)")
    }

    @Test
    fun `a change to a generated class runs the tests that ran it and leaves out the others`(@TempDir dir: File) {
        sample(dir, "tasks.test { setForkEvery(1) }")
        File(dir, "gradle.properties").writeText("factor=2\n")
        committed(dir)
        runner(dir, "test").build()

        File(dir, "gradle.properties").writeText("factor=3\n")
        File(dir, "build/test-results").deleteRecursively()
        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        assertEquals(setOf("dev.sample.MadeTest"), ranTests(dir), output)
    }

    @Test
    fun `a test that ran generated classes only is left out when another class changes`(@TempDir dir: File) {
        sample(dir, "tasks.test { setForkEvery(1) }")
        // In the generated package, so nothing it ran lies in one the sources declare.
        File(dir, madeTest.first).delete()
        File(dir, "src/test/java/org/gen/MadeTest.java").run {
            parentFile.mkdirs()
            writeText(madeTest.second.replace("package dev.sample;", "package org.gen;"))
        }
        committed(dir)
        runner(dir, "test").build()
        File(dir, oneClass.first).writeText(oneClass.second.replace("return ", "return 0 + "))
        File(dir, "build/test-results").deleteRecursively()

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        assertEquals(setOf("dev.sample.AlphaTest"), ranTests(dir), output)
    }

    @Test
    fun `includes the build sets are not widened, whenever it sets them`(@TempDir dir: File) {
        val jacoco = "tasks.test { extensions.getByType<JacocoTaskExtension>().includes = listOf(\"dev.sample.*\") }"
        // As the build script runs, and once every task is configured: the packages yoriwake derives, too.
        for (script in listOf(jacoco, "gradle.taskGraph.whenReady { $jacoco }")) {
            sample(dir, script)

            val output = runner(dir, "test").build().output

            assertContains(output, "includes=[dev.sample.*] ", message = script)
            assertEquals(listOf("dev.sample.*"), scopeOf(dir), script)
            assertEquals(emptySet(), classesHitIn(setOf("org/gen/Made"), hostFile(dir)), script)
            dir.listFiles()!!.forEach { it.deleteRecursively() }
        }
    }

    @Test
    fun `a package the build takes out of the includes is not added back`(@TempDir dir: File) {
        sample(
            dir,
            """
            gradle.taskGraph.whenReady {
                tasks.test { (extensions.getByType<JacocoTaskExtension>().includes as MutableList<String>).remove("dev.extra.*") }
            }
            """.trimIndent(),
        )
        File(dir, "src/main/java/dev/extra").mkdirs()
        File(dir, "src/main/java/dev/extra/Extra.java").writeText("package dev.extra;\npublic class Extra { }\n")

        runner(dir, "test").build()

        assertEquals(listOf("dev.sample.*"), scopeOf(dir))
    }

    @Test
    fun `a test that only read a class file runs when the build's own action widened its includes to everything`(@TempDir dir: File) {
        sample(
            dir,
            """
            tasks.test {
                setForkEvery(1)
                val coverage = extensions.getByType<JacocoTaskExtension>()
                coverage.includes = listOf("dev.sample.*")
                doFirst { coverage.includes = listOf("*") }
            }
            """.trimIndent(),
        )
        val extra = File(dir, "src/main/java/dev/extra/Extra.java").apply { parentFile.mkdirs() }
        extra.writeText("package dev.extra;\npublic class Extra { public int one() { return 1; } }\n")
        File(dir, "src/test/java/dev/sample/ReadingTest.java").writeText(
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            class ReadingTest {
                @Test void reads() throws Exception {
                    try (java.io.InputStream in = ReadingTest.class.getResourceAsStream("/dev/extra/Extra.class")) {
                        assertTrue(in.readAllBytes().length > 0);
                    }
                }
            }
            """.trimIndent(),
        )
        committed(dir)
        runner(dir, "test").build()
        assertEquals(listOf("*"), scopeOf(dir))
        extra.writeText("package dev.extra;\npublic class Extra { public int one() { return 2; } }\n")
        File(dir, "build/test-results").deleteRecursively()

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        assertTrue("dev.sample.ReadingTest" in ranTests(dir), output)
    }

    @Test
    fun `a run whose start scope is lost leaves the map without a scope and a union`(@TempDir dir: File) {
        sample(
            dir,
            """
            val lose = tasks.register("lose") {
                mustRunAfter(tasks.test)
                val maps = layout.projectDirectory.dir(".gradle/yoriwake").asFile
                doLast { check(maps.walk().filter { it.name.startsWith("start-scope") }.toList().all { it.delete() }) }
            }
            tasks.matching { it.name == "yoriwakeDecodeTest" }.configureEach { dependsOn(lose) }
            """.trimIndent(),
        )

        val output = runner(dir, "test").build().output

        assertContains(output, "keeps no loaded-class union: the scope its test JVMs started with was not recorded")
        assertEquals(null, scopeOf(dir))
        assertEquals(null, loadedScope(dir))
        assertTrue(File(mapDir(dir), AgentContract.COVERAGE_FILE).readText().isNotEmpty())
    }

    @Test
    fun `includes the build's own action narrows are the map's scope, on a stored and a reused configuration`(@TempDir dir: File) {
        sample(
            dir,
            """
            tasks.test {
                val coverage = extensions.getByType<JacocoTaskExtension>()
                doFirst { coverage.includes = listOf("org.gen.*") }
            }
            """.trimIndent(),
        )

        runner(dir, "test").build()
        assertEquals(listOf("org.gen.*"), scopeOf(dir))

        runner(dir, "test", "--rerun-tasks").build()
        val reused = runner(dir, "test", "--rerun-tasks").build()
        assertContains(reused.output, "Configuration cache entry reused")
        assertEquals(listOf("org.gen.*"), scopeOf(dir))
    }

    @Test
    fun `an action the build runs after yoriwake's last look leaves the map without a scope`(@TempDir dir: File) {
        sample(
            dir,
            """
            gradle.taskGraph.whenReady {
                tasks.test {
                    val coverage = extensions.getByType<JacocoTaskExtension>()
                    val own = actions.indexOfFirst { (it as? Describable)?.displayName == "Execute executeTests" }
                    actions.add(own, Action<Task> { coverage.includes = listOf("dev.sample.*") })
                }
            }
            """.trimIndent(),
        )

        runner(dir, "test").build()

        assertEquals(null, scopeOf(dir))
    }

    @Test
    fun `a run declined over Develocity reports the generated class too`(@TempDir dir: File) {
        sample(
            dir,
            """
            class StandInFeature(val enabled: Property<Boolean>)
            class StandInDevelocity(val testDistribution: StandInFeature, val predictiveTestSelection: StandInFeature)
            tasks.test {
                val feature = { on: Boolean -> StandInFeature(objects.property(Boolean::class.java).convention(on)) }
                extensions.add("develocity", StandInDevelocity(feature(true), feature(false)))
            }
            """.trimIndent(),
        )
        val expected = withoutThePlugin(dir)

        val output = runner(dir, *checks).build().output

        assertContains(output, "develocity-test-distribution")
        assertEquals(expected, report(dir))
        assertFalse(StartScope.file(mapDir(dir)).exists())
    }

    @Test
    fun `more packages than a command line may hold leave the scope as the sources declare it, with a warning`(@TempDir dir: File) {
        sample(dir)
        repeat(700) { n ->
            File(dir, "templates/org/gen/part$n/of/many").mkdirs()
            File(dir, "templates/org/gen/part$n/of/many/Part.java").writeText("package org.gen.part$n.of.many;\npublic class Part { }\n")
        }
        File(dir, made.first).delete()
        File(dir, madeTest.first).delete()

        val output = runner(dir, "test").build().output

        assertContains(output, "more packages than a command line may hold")
        assertContains(output, "includes=[dev.sample.*] ")
        assertEquals(listOf("dev.sample.*"), scopeOf(dir))
    }

    @Test
    fun `a source in the default package leaves the union to speak for the generated package`(@TempDir dir: File) {
        sample(dir)
        File(dir, "src/main/java/Top.java").writeText("public class Top { }\n")

        runner(dir, "test").build()

        assertEquals(listOf("*"), scopeOf(dir))
        assertEquals(listOf("dev.sample", "org.gen"), loadedScope(dir))
    }

    @Test
    fun `a budgeted recording hands its companion the widened agent`(@TempDir dir: File) {
        sample(dir, "tasks.test { systemProperty(\"junit.jupiter.testclass.order.default\", \"org.junit.jupiter.api.ClassOrderer\\\$ClassName\") }")
        File(dir, madeTest.first).writeText(
            madeTest.second.replace("@Test void passes()", "@Test void again() { assertTrue(new org.gen.Made().times(2) > 0); }\n@Test void passes()"),
        )
        committed(dir)
        runner(dir, "test").build()

        val output = runner(dir, "test", "-Pyoriwake.isolatedCaptureBudget=20x", "-Pyoriwake.isolatedCaptureForks=1").build().output

        assertContains(output, "recording 1 test classes, each in its own JVM")
        assertEquals(listOf("dev.sample.*", "org.gen.*"), scopeOf(dir))
        val coverage = File(mapDir(dir), AgentContract.COVERAGE_FILE).readLines()
        assertTrue(coverage.any { "MadeTest" in it && "org.gen.Made" in it }, coverage.joinToString("\n"))
    }
}
