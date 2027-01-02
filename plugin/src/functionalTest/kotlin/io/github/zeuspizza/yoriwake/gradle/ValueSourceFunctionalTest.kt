package io.github.zeuspizza.yoriwake.gradle

import org.gradle.util.GradleVersion
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * A value source with a build service among its parameters, as the IntelliJ Platform plugin has one behind
 * an argument provider of the test task. Gradle stores how to compute it, unless somebody computed it
 * before the configuration cache stored its entry: then it fails the build.
 */
class ValueSourceFunctionalTest : FunctionalTestSupport() {

    /** `found(path)` computes the absolute path of a file of the root's, with a service nothing can store. */
    private val source = """
        import java.io.File as JFile
        plugins { id("io.github.zeuspizza.yoriwake") apply false }
        abstract class Finder : BuildService<BuildServiceParameters.None> { fun find(root: String, path: String) = JFile(root, path).path }
        abstract class Found : ValueSource<String, Found.Asked> {
            interface Asked : ValueSourceParameters { val finder: Property<Finder>; val root: Property<String>; val path: Property<String> }
            override fun obtain(): String = parameters.finder.get().find(parameters.root.get(), parameters.path.get())
        }
        abstract class Reads : DefaultTask() {
            @get:InputFiles abstract val from: ConfigurableFileCollection
            @get:OutputFile abstract val to: RegularFileProperty
            @TaskAction fun copy() = to.get().asFile.writeText(from.asFileTree.files.filter { it.name.startsWith("max") }.joinToString("") { it.readText().trim() })
        }
        abstract class Writes : DefaultTask() { @get:OutputFile abstract val to: RegularFileProperty; @TaskAction fun write() = to.get().asFile.writeText("written") }
        abstract class Holds : DefaultTask() { @get:Internal abstract val file: RegularFileProperty; @TaskAction fun nothing() = Unit }
        class Arguments(@get:Input val value: Provider<String>) : CommandLineArgumentProvider { override fun asArguments() = listOf("-Dfound=" + value.get()) }
        class Unseen(@get:Internal val value: Provider<String>) : CommandLineArgumentProvider { override fun asArguments() = listOf("-Dfound=" + value.get()) }
        class OfFile(@get:Classpath val file: Provider<RegularFile>) : CommandLineArgumentProvider { override fun asArguments() = listOf("-Dfound=" + file.get().asFile) }
        class Plain(@get:Internal val variable: Provider<String>, @get:Input val more: List<String>, @get:Input val named: Map<String, String>) : CommandLineArgumentProvider {
            override fun asArguments() = more + named.map { "-D" + it.key + "=" + it.value } + ("-Dhome=" + variable.orNull)
        }
        // In pieces: a path a script of the build names counts for every module.
        val above = listOf("sh", "elf").joinToString("")
        val asked = above + listOf("/da", "ta/src/main/res", "ources/ma", "x.fix", "ture").joinToString("")
        fun found(path: String) = providers.of(Found::class) {
            parameters.finder.set(gradle.sharedServices.registerIfAbsent("finder", Finder::class.java) {})
            parameters.root.set(rootDir.path)
            parameters.path.set(path)
        }
        subprojects {
            if (path.startsWith(":she")) return@subprojects
            apply(plugin = "java")
            apply(plugin = "jacoco")
            apply(plugin = "io.github.zeuspizza.yoriwake")
            repositories { mavenCentral() }
            dependencies {
                "testImplementation"(platform("org.junit:junit-bom:5.11.4"))
                "testImplementation"("org.junit.jupiter:junit-jupiter")
                "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
            }
            val made = layout.buildDirectory.file("made/max.txt")
            val test = tasks.named<Test>("test") { useJUnitPlatform() }
            fun reads(files: Any) { val reads = tasks.register<Reads>("reads") { from.from(files); to.set(made) }; test { dependsOn(reads) } }
            when (name) {
    """.trimIndent()

    /** Where each module has the value, by its name. */
    private val shapes = mapOf(
        "argument" to "test { jvmArgumentProviders.add(Arguments(found(asked))) }",
        "unseen" to "test { jvmArgumentProviders.add(Unseen(found(asked))) }",
        "property" to "test { inputs.property(\"found\", found(asked)) }",
        "files" to "test { inputs.files(found(asked)) }",
        "ordered" to "test { inputs.files(found(asked)); mustRunAfter(\":other:jar\") }",
        "before" to "reads(found(asked))",
        "classpath" to "test { classpath += files(found(\"lib\")) }",
        // As the IntelliJ plugin has it: a file property of a task before the tests.
        "held" to """
            {
                val holds = tasks.register<Holds>("holds") { file.fileProvider(found(asked).map { JFile(it) }) }
                test { dependsOn(holds); jvmArgumentProviders.add(OfFile(holds.flatMap { it.file })) }
            }
        """.trimIndent(),
        "tree" to "reads(files(found(above)).asFileTree.matching { exclude(\"**/*.md\") })",
        // A function that refers to its own task: Gradle stores it for no other one.
        "tied" to """
            {
                val reads = tasks.register<Copy>("reads") { from(found(asked)); into(made.map { it.asFile.parentFile }); exclude { it.name == destinationDir.name }; rename { "max.txt" } }
                test { dependsOn(reads) }
            }
        """.trimIndent(),
        "output" to "{ val writes = tasks.register<Writes>(\"writes\") { to.fileProvider(found(project.name).map { JFile(it, \"build/written.txt\") }) }; test { dependsOn(writes) } }",
        "plain" to "test { jvmArgumentProviders.add(Plain(providers.environmentVariable(\"SOME_HOME\"), listOf(\"-Dmore=1\"), mapOf(\"named\" to \"2\"))) }",
    )

    /** A test that passes, and where a task before it made a file of the fixture, wants a `3` in it. */
    private fun module(name: String) = "$name/src/test/java/dev/sample/MaxTest.java" to """
        package dev.sample;
        import java.nio.file.*;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class MaxTest {
            @Test void maxIsThree() throws Exception {
                Path made = Paths.get("build", "made", "max.txt");
                if (Files.exists(made)) assertEquals("3", new String(Files.readAllBytes(made)));
            }
        }
    """.trimIndent()

    private fun other(value: Int) = "other/src/main/java/dev/other/Other.java" to
        "package dev.other;\npublic class Other { public int value() { return $value; } }\n"

    /** A recorded build of [names], each a module of its shape, beside `shelf:data`, which holds the file, and `other`. */
    private fun recorded(dir: File, vararg names: String): String {
        val script = source + names.joinToString("") { "\n            \"$it\" -> ${shapes.getValue(it)}" } + "\n        }\n}\n"
        build(
            dir, "settings.gradle.kts" to "include(\"shelf:data\", \"other\", ${names.joinToString { "\"$it\"" }})\n", "build.gradle.kts" to script,
            "shelf/data/src/main/resources/max.fixture" to "3", "shelf/data/build.gradle.kts" to "plugins { java }\n",
            "lib/some.txt" to "some", other(1), *names.map(::module).toTypedArray(),
        )
        committed(dir)
        return runner(dir, *tests(*names)).build().output
    }

    private fun tests(vararg names: String) = names.map { ":$it:test" }.toTypedArray()

    private fun select(dir: File, vararg names: String) = runner(dir, *tests(*names), "--continue", "-Pyoriwake.select", "-Pyoriwake.base=HEAD")

    @Test
    fun `recording and selecting store an entry wherever a build has a value source that holds a service, and reuse it`(@TempDir dir: File) {
        val every = shapes.keys.toTypedArray()
        val recording = recorded(dir, *every)
        assertContains(recording, "Configuration cache entry stored")

        other(2).let { (path, text) -> File(dir, path).writeText(text) }
        assertContains(select(dir, *every).build().output, "Configuration cache entry stored")
        // Without the one that counts every change, whose run records again, so that the next stores again.
        val narrowed = shapes.keys.filter { it != "tied" }.toTypedArray()
        assertContains(select(dir, *narrowed).build().output, "Configuration cache entry stored")
        assertContains(select(dir, *narrowed).build().output, "Configuration cache entry reused")
    }

    @Test
    fun `a change in a module only a value source leads to runs the tests behind it, with the cache on and off`(@TempDir root: File) {
        for (cache in listOf("--configuration-cache", "--no-configuration-cache")) {
            val dir = File(root, cache).apply { mkdirs() }
            recorded(dir, "before", "tree", "tied", "plain")
            File(dir, "shelf/data/src/main/resources/max.fixture").writeText("4")
            val selecting = select(dir, "before", "tree", "tied", "plain").run { withArguments(arguments - "--configuration-cache" + cache) }.buildAndFail().output

            for (name in listOf("before", "tree", "tied")) {
                assertContains(selecting, ":$name:test FAILED")
                assertContains(selecting, ":$name:test of 1 tests discovered: full-run=1")
            }
            // Nothing leads there from this one: what runs the others is the value alone.
            assertContains(selecting, Regex(":plain:test: 1 changed file\\(s\\) of modules this task neither loads nor reaches"))
        }
    }

    @Test
    fun `explain, query, doctor and fetch-map read the value without an entry, or say why they cannot`(@TempDir dir: File) {
        val shapes = arrayOf("argument", "unseen", "property", "files", "held", "before", "classpath")
        recorded(dir, *shapes)
        other(2).let { (path, text) -> File(dir, path).writeText(text) }
        val degrades = GradleVersion.version(FunctionalGradle.version) >= GradleVersion.version("9.0")

        for ((task, answer) in listOf("yoriwakeExplainTest" to "no explanation", "yoriwakeDoctor" to "no report", "yoriwakeFetchMaps" to "nothing copied")) {
            val output = runner(dir, task, "--continue").build().output
            for (name in shapes) assertEquals(
                !degrades && name != "before", output.contains(Regex(":$name:test: $answer: .*Found.*--no-configuration-cache")), "$task of $name: $output",
            )
            if (degrades) assertContains(output, "not compatible with the configuration cache")
            val told = mapOf("yoriwakeExplainTest" to ":argument:test would run \\d of 1 known tests", "yoriwakeDoctor" to "framework: junit-platform").getOrDefault(task, "")
            if (degrades) assertContains(output, Regex(told))
            // What the refusal says to do gives the answer on every version.
            val without = runner(dir, task, "--continue").run { withArguments(arguments - "--configuration-cache" + "--no-configuration-cache") }.build().output
            assertFalse("$answer:" in without, without)
            assertContains(without, Regex(told))
        }
        val answers = File(dir, "build/answers")
        runner(dir, "yoriwakeQuery", "--output-dir=${answers.absolutePath}").build()
        val argument = answers.walk().filter(File::isFile).map(File::readText).first { "\"task\": \":argument:test\"" in it }
        assertEquals(!degrades, argument.contains("--no-configuration-cache"), argument)
    }

    @Test
    fun `explain keeps its entry where the arguments come of variables, lists and maps`(@TempDir dir: File) {
        recorded(dir, "plain")
        other(2).let { (path, text) -> File(dir, path).writeText(text) }

        assertContains(runner(dir, "yoriwakeExplainTest", "yoriwakeDoctor").build().output, "Configuration cache entry stored")
        val again = runner(dir, "yoriwakeExplainTest", "yoriwakeDoctor").build().output
        assertContains(again, "Configuration cache entry reused")
        assertFalse("Found" in again, again)
    }
}
