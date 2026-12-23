package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * With `narrowDependencies` and a map that records no test inputs, a commit that only bumps library
 * versions runs the tests whose JVM reached the moved jars; without it, and for anything a bump can
 * do that nothing recorded bounds, every test runs. The libraries come from a file repository inside the build's root, where Gradle
 * uses their jars in place, so they lie under the root and must still count as libraries.
 */
class DependencyBumpFunctionalTest : FunctionalTestSupport() {

    /** `dev.lib:<name>:<version>` in the fixture's repository, holding [entries], depending on [dependencies]. */
    private fun library(dir: File, name: String, version: String, entries: Map<String, String>, dependencies: List<String> = emptyList()) {
        val base = File(dir, "repo/dev/lib/$name/$version").apply { mkdirs() }
        ZipOutputStream(File(base, "$name-$version.jar").outputStream()).use { zip ->
            for ((entry, content) in entries) {
                zip.putNextEntry(ZipEntry(entry))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        val deps = dependencies.joinToString("") { dependency ->
            val (artifact, depVersion) = dependency.split(':')
            "<dependency><groupId>dev.lib</groupId><artifactId>$artifact</artifactId><version>$depVersion</version></dependency>"
        }
        File(base, "$name-$version.pom").writeText(
            """<project><modelVersion>4.0.0</modelVersion><groupId>dev.lib</groupId><artifactId>$name</artifactId>""" +
                """<version>$version</version><dependencies>$deps</dependencies></project>"""
        )
    }

    private fun libraries(dir: File) {
        library(dir, "lib-json", "1.0", mapOf("lib/json/data.txt" to "1.0"))
        library(dir, "lib-json", "1.1", mapOf("lib/json/data.txt" to "1.1"))
        library(dir, "lib-json", "1.2", mapOf("lib/json/data.txt" to "1.2", "META-INF/services/dev.Spi" to "dev.Impl\n"))
        library(dir, "lib-json", "1.3", mapOf("lib/json/data.txt" to "1.3"), dependencies = listOf("lib-extra:1.0"))
        library(dir, "lib-extra", "1.0", mapOf("lib/extra/data.txt" to "1.0"))
        library(dir, "lib-math", "1.0", mapOf("lib/math/data.txt" to "1.0"))
        library(dir, "lib-math", "1.1", mapOf("lib/math/data.txt" to "1.0", "lib/math/Fast.class" to "not a class"))
        library(dir, "lib-agent", "1.0", mapOf("agent/data.txt" to "1.0"))
        library(dir, "lib-agent", "1.1", mapOf("agent/data.txt" to "1.1"))
    }

    private fun catalog(json: String = "1.0", math: String = "1.0", agent: String = "1.0", kotlin: String = "2.0.0") = """
        [versions]
        lib-json = "$json"
        kotlin = "$kotlin"

        [libraries]
        lib-json = { module = "dev.lib:lib-json", version.ref = "lib-json" }
        lib-math = { module = "dev.lib:lib-math", version = "$math" }
        lib-agent = { module = "dev.lib:lib-agent", version = "$agent" }

        [plugins]
        kotlin = { id = "org.jetbrains.kotlin.jvm", version.ref = "kotlin" }
    """.trimIndent()

    private fun buildScript(extra: String = "") = minimalBuild.replace(
        "repositories { mavenCentral() }",
        // dev.lib exists only in the fixture's file repository: asking Central for it first made the
        // suite fail whenever Central rate-limited the runner.
        """
        repositories {
            mavenCentral()
            exclusiveContent {
                forRepository { maven { url = uri("repo") } }
                filter { includeGroup("dev.lib") }
            }
        }
        """.trimIndent(),
    ) + """

        val agent by configurations.creating
        dependencies {
            testImplementation(libs.lib.json)
            testImplementation(libs.lib.math)
            agent(libs.lib.agent)
        }
    """.trimIndent() + "\n" + extra

    private fun javaTest(name: String, body: String) = "src/test/java/dev/sample/$name.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.*;
        class $name {
            @Test void runs() throws Exception { $body }
        }
    """.trimIndent()

    /** Runs first by name and reaches no library. */
    private val earlyTest = javaTest("AaEarlyTest", "assertEquals(2, new Alpha().twice(1));")
    private val jsonTest = javaTest("JsonTest", "assertNotNull(getClass().getResource(\"/lib/json/data.txt\"));")
    private val mathTest = javaTest("MathTest", "assertNotNull(getClass().getResource(\"/lib/math/data.txt\"));")

    /** Looks for an optional class and falls back when it is absent, reaching no library otherwise. */
    private val probeTest = javaTest(
        "ProbeTest",
        "boolean fast; try { Class.forName(\"lib.math.Fast\"); fast = true; } catch (Throwable absent) { fast = false; } assertTrue(fast || !fast);",
    )

    /** Asks every jar for a service file, as `ServiceLoader` does. */
    private val serviceTest = javaTest(
        "ServiceTest",
        "java.util.Collections.list(getClass().getClassLoader().getResources(\"META-INF/services/dev.Spi\"));",
    )

    /**
     * The fixture committed and captured in isolation, one JVM per test class, its record of the test
     * task's inputs then removed: a bump is judged by its text only where the map has no such record.
     */
    private fun captured(dir: File, extra: String = "", vararg tests: Pair<String, String>, keepRecord: Boolean = false) {
        libraries(dir)
        build(
            dir, "build.gradle.kts" to buildScript(extra), "gradle/libs.versions.toml" to catalog(),
            oneClass, earlyTest, jsonTest, mathTest, *tests,
        )
        committed(dir)
        runner(dir, "test", "-Pyoriwake.isolatedCapture").build()
        if (keepRecord) return
        File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory).let { mapDir ->
            File(mapDir, "test-inputs.tsv").delete()
            File(mapDir, "test-inputs-blocks.tsv").delete()
        }
    }

    private fun select(dir: File, vararg args: String): String {
        File(dir, "build/test-results").deleteRecursively()
        return runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", *args).build().output
    }

    private fun bump(dir: File, catalog: String) = File(dir, "gradle/libs.versions.toml").writeText(catalog)

    private val all = setOf("dev.sample.AaEarlyTest", "dev.sample.JsonTest", "dev.sample.MathTest")

    @Test
    fun `a catalog bump runs the tests that reached the moved jar, and only with the flag`(@TempDir dir: File) {
        captured(dir)
        bump(dir, catalog(json = "1.1"))

        val narrowed = select(dir, "-Pyoriwake.narrowDependencies")

        assertEquals(setOf("dev.sample.JsonTest"), ranTests(dir), narrowed)
        assertContains(narrowed, "change dependency versions only")

        val withoutFlag = select(dir)

        assertEquals(all, ranTests(dir), withoutFlag)
        assertContains(withoutFlag, "1 paths coverage cannot see")
    }

    @Test
    fun `turning narrowDependencies off again runs the tests it left out of the same bump`(@TempDir dir: File) {
        captured(dir)
        bump(dir, catalog(json = "1.1"))
        val narrowed = select(dir, "-Pyoriwake.narrowDependencies")
        assertEquals(setOf("dev.sample.JsonTest"), ranTests(dir), narrowed)

        // The results are left in place: deleting them would run the task again by itself.
        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        assertFalse(":test UP-TO-DATE" in output, output)
        assertEquals(all, ranTests(dir), output)
    }

    @Test
    fun `a catalog bump runs the class whose teardown is the first to use the moved jar`(@TempDir dir: File) {
        captured(
            dir, "",
            "src/test/java/dev/sample/TeardownTest.java" to """
                package dev.sample;
                import org.junit.jupiter.api.*;
                class TeardownTest {
                    @Test void passes() {}
                    @AfterAll static void tearDown() { TeardownTest.class.getResource("/lib/json/data.txt"); }
                }
            """.trimIndent(),
        )
        bump(dir, catalog(json = "1.1"))

        val output = select(dir, "-Pyoriwake.narrowDependencies")

        assertEquals(setOf("dev.sample.JsonTest", "dev.sample.TeardownTest"), ranTests(dir), output)
    }

    @Test
    fun `a query's narrowDependencies variant decides what the flag decides, beside the default's full run`(@TempDir dir: File) {
        captured(dir)
        bump(dir, catalog(json = "1.1"))

        val withVariants = queryAnswer(dir, "-Pyoriwake.base=HEAD", "--variants=default,narrowDependencies")
        val flagged = queryAnswer(dir, "-Pyoriwake.base=HEAD", "-Pyoriwake.narrowDependencies")

        assertContains(withVariants.substringAfter("\"default\": {").substringBefore("\n"), "\"fullRun\": true")
        assertEquals(setOf("dev.sample.JsonTest"), listedClasses(flagged), flagged)
        assertEquals(listedClasses(flagged), listedClasses(withVariants, "narrowDependencies"), withVariants)
    }

    @Test
    fun `a catalog bump under a map that records the test task's inputs runs the tests that reached the moved jar, flag or not`(@TempDir dir: File) {
        captured(dir, keepRecord = true)
        bump(dir, catalog(json = "1.1"))

        val output = select(dir)

        assertEquals(setOf("dev.sample.JsonTest"), ranTests(dir), output)
        assertContains(output, "leave what the test task runs its tests with as the map recorded it")
    }

    /**
     * Every jar of the test runtime classpath through a transform whose parameters list the
     * libraries' jars, as a transform that writes module descriptors does: one library's bump
     * writes every jar again, in another workspace. `jars` prints the classpath: an action of the
     * test task's own would keep the bump from being judged by its effect.
     */
    private val transformedClasspath = """
        val moduled = Attribute.of("moduled", Boolean::class.javaObjectType)
        abstract class ToModule : TransformAction<ToModule.Parameters> {
            interface Parameters : TransformParameters { @get:Input val jars: ListProperty<String> }
            @get:InputArtifact abstract val input: Provider<FileSystemLocation>
            override fun transform(outputs: TransformOutputs) {
                val jar = input.get().asFile
                jar.copyTo(outputs.file(jar.nameWithoutExtension + "-module.jar"))
            }
        }
        dependencies {
            attributesSchema { attribute(moduled) }
            artifactTypes.getByName("jar").attributes.attribute(moduled, false)
            registerTransform(ToModule::class) {
                from.attribute(moduled, false).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "jar")
                to.attribute(moduled, true).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "jar")
                parameters.jars.set(listOf(libs.lib.json, libs.lib.math).map { it.get().toString() })
            }
        }
        configurations.testRuntimeClasspath { attributes.attribute(moduled, true) }
        tasks.register("jars") {
            val jars = configurations.testRuntimeClasspath.get().incoming.files
            doLast { jars.files.forEach { println("[classpath] " + it.invariantSeparatorsPath) } }
        }
    """.trimIndent()

    private fun transformedInto(dir: File, jar: String) =
        runner(dir, "jars").build().output.lines().first { it.startsWith("[classpath] ") && it.endsWith("/$jar") }.also { assertContains(it, "/transforms/") }

    @Test
    fun `a bump that writes every transformed jar again runs only the tests that reached the bumped one`(@TempDir dir: File) {
        captured(dir, transformedClasspath, keepRecord = true)
        val before = transformedInto(dir, "lib-math-1.0-module.jar")
        bump(dir, catalog(json = "1.1"))

        val output = select(dir)

        assertNotEquals(before, transformedInto(dir, "lib-math-1.0-module.jar"))
        assertEquals(setOf("dev.sample.JsonTest"), ranTests(dir), output)
    }

    @Test
    fun `a version key a plugin shares runs every test, naming the plugin`(@TempDir dir: File) {
        captured(dir)
        bump(dir, catalog(kotlin = "2.0.1"))

        val output = select(dir, "-Pyoriwake.narrowDependencies")

        assertEquals(all, ranTests(dir), output)
        assertContains(output, "plugin")
    }

    @Test
    fun `a bump that puts a new library on the classpath runs every test`(@TempDir dir: File) {
        captured(dir)
        bump(dir, catalog(json = "1.3"))

        val output = select(dir, "-Pyoriwake.narrowDependencies")

        assertEquals(all, ranTests(dir), output)
        assertEquals("dependency-added", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
    }

    @Test
    fun `a class a test probed for and did not find runs that test when a bump adds it`(@TempDir dir: File) {
        captured(dir, "", probeTest)
        bump(dir, catalog(math = "1.1"))

        val output = select(dir, "-Pyoriwake.narrowDependencies")

        assertEquals(setOf("dev.sample.MathTest", "dev.sample.ProbeTest"), ranTests(dir), output)
    }

    @Test
    fun `a service file a bump adds runs the test that asked every jar for it`(@TempDir dir: File) {
        captured(dir, "", serviceTest)
        bump(dir, catalog(json = "1.2"))

        val output = select(dir, "-Pyoriwake.narrowDependencies")

        // Coarse, toward running: every JVM whose engine discovery asked for a service file in the
        // directory the bump changed runs too.
        assertTrue(ranTests(dir).containsAll(setOf("dev.sample.JsonTest", "dev.sample.ServiceTest")), output)
    }

    @Test
    fun `a version a build script expands into a resource runs every test, naming the script`(@TempDir dir: File) {
        captured(dir, "tasks.processTestResources { inputs.property(\"v\", libs.versions.lib.json.get()) }")
        bump(dir, catalog(json = "1.1"))

        val output = select(dir, "-Pyoriwake.narrowDependencies")

        assertEquals(all, ranTests(dir), output)
        assertContains(output, "build.gradle.kts reads the version `lib-json`")
    }

    @Test
    fun `a bump of a library only an agent configuration holds runs every test`(@TempDir dir: File) {
        captured(dir)
        bump(dir, catalog(agent = "1.1"))

        val output = select(dir, "-Pyoriwake.narrowDependencies")

        assertEquals(all, ranTests(dir), output)
        assertEquals("dependency-unlocated", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
    }

    @Test
    fun `a build script edit that is no version bump runs every test, flag or not`(@TempDir dir: File) {
        captured(dir)
        File(dir, "build.gradle.kts").writeText(File(dir, "build.gradle.kts").readText().replace("useJUnitPlatform()", "useJUnitPlatform { }"))

        val output = select(dir, "-Pyoriwake.narrowDependencies")

        assertEquals(all, ranTests(dir), output)
        assertContains(output, "is not a dependency version bump")
    }

    /** Reads its own module's build script as a file, as a test of a build's layout does. */
    private val scriptTest = javaTest("ScriptTest", "assertNotNull(java.nio.file.Files.readString(java.nio.file.Path.of(\"build.gradle.kts\")));")

    private fun bumpScript(dir: File, from: String, to: String) =
        File(dir, "build.gradle.kts").writeText(File(dir, "build.gradle.kts").readText().replace(from, to))

    @Test
    fun `a notation bump in a build script runs the tests that reached the moved jar or read the script, and only with the flag`(@TempDir dir: File) {
        captured(dir, "dependencies {\n    testImplementation(\"dev.lib:lib-math:1.0\")\n}", scriptTest)
        bumpScript(dir, "lib-math:1.0", "lib-math:1.1")

        val narrowed = select(dir, "-Pyoriwake.narrowDependencies")

        assertEquals(setOf("dev.sample.MathTest", "dev.sample.ScriptTest"), ranTests(dir), narrowed)
        assertContains(narrowed, "change dependency versions only")

        val withoutFlag = select(dir)

        assertEquals(all + "dev.sample.ScriptTest", ranTests(dir), withoutFlag)
        assertContains(withoutFlag, "1 paths coverage cannot see")
    }

    @Test
    fun `a notation bump in a sibling's script runs the tests that reached the moved jar, and only with the flag`(@TempDir dir: File) {
        val beta = """
            plugins { `java-library` }
            repositories {
                exclusiveContent {
                    forRepository { maven { url = uri(rootDir.resolve("repo")) } }
                    filter { includeGroup("dev.lib") }
                }
            }
            dependencies {
                implementation("dev.lib:lib-math:1.0")
            }
        """.trimIndent() + "\n"
        captured(
            dir, "dependencies {\n    testImplementation(project(\":beta\"))\n}",
            "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\")\n",
            "beta/build.gradle.kts" to beta,
        )
        File(dir, "beta/build.gradle.kts").writeText(beta.replace("lib-math:1.0", "lib-math:1.1"))

        val narrowed = select(dir, "-Pyoriwake.narrowDependencies")

        assertEquals(setOf("dev.sample.MathTest"), ranTests(dir), narrowed)
        assertContains(narrowed, "change dependency versions only")

        val withoutFlag = select(dir)

        assertEquals(all, ranTests(dir), withoutFlag)
        assertEquals("build-edit-inputs-unrecorded", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], withoutFlag)
    }

    @Test
    fun `a version value only notations read runs the tests that reached the moved jar`(@TempDir dir: File) {
        captured(dir, "val mathVersion = \"1.0\"\ndependencies {\n    testImplementation(\"dev.lib:lib-math:${'$'}mathVersion\")\n}")
        bumpScript(dir, "mathVersion = \"1.0\"", "mathVersion = \"1.1\"")

        val output = select(dir, "-Pyoriwake.narrowDependencies")

        assertEquals(setOf("dev.sample.MathTest"), ranTests(dir), output)
    }

    @Test
    fun `a version value also read outside a notation runs every test, naming it`(@TempDir dir: File) {
        captured(
            dir,
            "val mathVersion = \"1.0\"\ndependencies {\n    testImplementation(\"dev.lib:lib-math:${'$'}mathVersion\")\n}\n" +
                // A resource input, not a system property: the environment check would refuse that first.
                "tasks.processTestResources { inputs.property(\"math\", mathVersion) }",
        )
        bumpScript(dir, "mathVersion = \"1.0\"", "mathVersion = \"1.1\"")

        val output = select(dir, "-Pyoriwake.narrowDependencies")

        assertEquals(all, ranTests(dir), output)
        assertContains(output, "names the value `mathVersion` outside a dependency notation's version")
    }

    @Test
    fun `yoriwakeExplain names the declared path the run refuses on, not the bump it would have forced on`(@TempDir dir: File) {
        captured(dir, """yoriwake { dependsOn("test", "/gradle/libs.versions.toml") }""")
        bump(dir, catalog(json = "1.3"))

        File(dir, "build/test-results").deleteRecursively()
        runner(dir, "yoriwakeExplainTest", "-Pyoriwake.base=HEAD", "-Pyoriwake.narrowDependencies").build()
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        val explained = File(mapDir, "explain.json").readText()
        val output = select(dir, "-Pyoriwake.narrowDependencies")

        // The bump alone forces as dependency-added; the declaration covering the whole task wins.
        assertEquals("declared-path-changed", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        assertContains(explained, """"refusalKind": "declared-path-changed"""")
    }
}
