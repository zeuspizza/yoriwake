package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * A class whose compiled bytes change while its source does not -- a post-compile weaver, a
 * bytecode post-processor -- selects the tests that recorded it. `git diff` reports nothing for
 * such a class, so only the bytes can say it changed.
 */
class ChangedBytesFunctionalTest : FunctionalTestSupport() {

    /**
     * Stands in for a weaver: with `-Pweave=<Class>`, compileJava rewrites that class's string
     * constant "hello" after compiling it, leaving its source as it is.
     */
    private val weavingBuild = minimalBuild + "\n" + """
        tasks.compileJava {
            // Local, not a script val: the configuration cache cannot serialise script references.
            val weave = providers.gradleProperty("weave")
            inputs.property("weave", weave.orElse(""))
            val out = destinationDirectory
            doLast {
                val target = weave.orNull ?: return@doLast
                val file = out.get().file("dev/sample/" + target + ".class").asFile
                val bytes = file.readBytes()
                val from = "hello".toByteArray()
                val to = "HELLO".toByteArray()
                var i = 0
                while (i <= bytes.size - from.size) {
                    if ((from.indices).all { bytes[i + it] == from[it] }) to.copyInto(bytes, i)
                    i++
                }
                file.writeBytes(bytes)
            }
        }
    """.trimIndent()

    private val asmVersion = requireNotNull(System.getProperty("yoriwake.asmVersion")) {
        "the build did not pass yoriwake.asmVersion; run this through Gradle"
    }

    /**
     * Stands in for the AspectJ weaver, which writes its synthetic accessors in a different order on
     * each build: with `-Pshuffle=<Class>`, compileJava swaps that class's two synthetic methods,
     * keeping its constant pool as it was.
     */
    private val shufflingBuild = """
        buildscript {
            repositories { mavenCentral() }
            // The plugin's own ASM, so the fixture reads class files from every JDK the plugin supports.
            dependencies { classpath("org.ow2.asm:asm-tree:$asmVersion") }
        }
    """.trimIndent() + "\n" + minimalBuild + "\n" + """
        tasks.compileJava {
            val shuffle = providers.gradleProperty("shuffle")
            inputs.property("shuffle", shuffle.orElse(""))
            val out = destinationDirectory
            doLast {
                val target = shuffle.orNull ?: return@doLast
                val file = out.get().file("dev/sample/" + target + ".class").asFile
                val reader = org.objectweb.asm.ClassReader(file.readBytes())
                val node = org.objectweb.asm.tree.ClassNode()
                reader.accept(node, 0)
                val synthetic = node.methods.indices.filter { node.methods[it].access and org.objectweb.asm.Opcodes.ACC_SYNTHETIC != 0 }
                check(synthetic.size == 2) { "expected two synthetic methods in " + target }
                // Swapped by hand: inside the task block, `java` names the java extension, not the package.
                val first = node.methods[synthetic[0]]
                node.methods[synthetic[0]] = node.methods[synthetic[1]]
                node.methods[synthetic[1]] = first
                val writer = org.objectweb.asm.ClassWriter(reader, 0)
                node.accept(writer)
                file.writeBytes(writer.toByteArray())
            }
        }
    """.trimIndent()

    private fun source(name: String, body: String) =
        "src/main/java/dev/sample/$name.java" to "package dev.sample;\npublic class $name { $body }"

    private fun test(name: String, assertion: String) =
        "src/test/java/dev/sample/${name}Test.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class ${name}Test {
                @Test void works() { $assertion }
            }
        """.trimIndent()

    private val greeter = source("Greeter", """public String greet() { return "hello"; }""")
    private val other = source("Other", "public int two() { return 2; }")
    private val third = source("Third", "public int three() { return 3; }")
    /** Executed by no test, so no test recorded it. */
    private val unused = source("Unused", """public String word() { return "hello"; }""")

    private val all = setOf("dev.sample.GreeterTest", "dev.sample.OtherTest", "dev.sample.ThirdTest")

    /** Captures, edits Other's source, and leaves the selecting run to the caller. */
    private fun capturedWithOtherChanged(
        dir: File,
        greeterTest: Pair<String, String> = test("Greeter", """assertEquals("hello", new Greeter().greet());"""),
        buildScript: String = weavingBuild,
        greeterSource: Pair<String, String> = greeter,
    ) {
        build(
            dir, "build.gradle.kts" to buildScript, greeterSource, other, third, unused, classOrderByName,
            greeterTest,
            test("Other", "assertEquals(2, new Other().two());"),
            test("Third", "assertEquals(3, new Third().three());"),
        )
        committed(dir)
        runner(dir, "test").build()
        assertEquals(all, ranTests(dir))

        val edited = File(dir, other.first)
        edited.writeText(edited.readText().replace("return 2;", "return 1 + 1;"))
        File(dir, "build/test-results").deleteRecursively()
    }

    private fun mapDir(dir: File) = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)

    @Test
    fun `a class rewritten after compilation selects the tests that recorded it`(@TempDir dir: File) {
        capturedWithOtherChanged(dir)

        // GreeterTest fails on the rewritten bytes, so the build failing is the test having run.
        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pweave=Greeter")
            .buildAndFail().output

        // Greeter's test runs first, so every later test ran after Greeter was first loaded and
        // runs too. The bytes rule is what the reason column credits for GreeterTest.
        assertEquals(all, ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        assertEquals(
            "REACHES_CHANGE",
            decisionReasons(dir)["[engine:junit-jupiter]/[class:dev.sample.GreeterTest]/[method:works()]"],
            output,
        )
    }

    @Test
    fun `a rewritten class no test recorded forces a full run`(@TempDir dir: File) {
        capturedWithOtherChanged(dir)

        // The explanation reads whatever bytes the build directory holds, so compiled first.
        runner(dir, "classes", "yoriwakeExplainTest", "-Pyoriwake.base=HEAD", "-Pweave=Unused").build()
        val explained = File(mapDir(dir), "explain.json").readText()
        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pweave=Unused")
            .build().output

        assertContains(explained, "\"fullRunKind\": \"no-coverage-for-changed-bytes\"")
        assertEquals(all, ranTests(dir), output)
        assertEquals("no-coverage-for-changed-bytes", decisionNotes(dir)["full-run-kind"], output)
    }

    @Test
    fun `bytes that match the capture add nothing`(@TempDir dir: File) {
        capturedWithOtherChanged(dir)

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        // ThirdTest ran after Other was first loaded; GreeterTest ran before and stays out.
        assertEquals(setOf("dev.sample.OtherTest", "dev.sample.ThirdTest"), ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
    }

    @Test
    fun `a class whose synthetic methods only changed order adds nothing`(@TempDir dir: File) {
        // Two lambdas: javac writes each body as a synthetic method with a name of its own.
        val withLambdas = source(
            "Greeter",
            """
            public String greet() { return "hello"; }
            public java.util.function.Supplier<String> one() { return () -> "1"; }
            public java.util.function.Supplier<String> two() { return () -> "2"; }
            """,
        )
        capturedWithOtherChanged(dir, buildScript = shufflingBuild, greeterSource = withLambdas)
        val compiled = File(dir, "build/classes/java/main/dev/sample/Greeter.class")
        val captured = compiled.readBytes()

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pshuffle=Greeter").build().output

        check(!compiled.readBytes().contentEquals(captured)) { "the shuffle left Greeter's bytes as they were" }
        // GreeterTest ran before Other was first loaded, so only Greeter's bytes could run it.
        assertEquals(setOf("dev.sample.OtherTest", "dev.sample.ThirdTest"), ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
    }

    @Test
    fun `a test class with a boolean-array annotation value is not reported as changed bytes`(@TempDir dir: File) {
        // The class file holds the two booleans as one array, which is read anew on every run.
        capturedWithOtherChanged(
            dir,
            "src/test/java/dev/sample/GreeterTest.java" to """
                package dev.sample;
                import org.junit.jupiter.api.Test;
                import org.junit.jupiter.params.ParameterizedTest;
                import org.junit.jupiter.params.provider.ValueSource;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class GreeterTest {
                    @Test void works() { assertEquals("hello", new Greeter().greet()); }
                    @ParameterizedTest @ValueSource(booleans = {true, false})
                    void greetsEitherWay(boolean loud) { assertEquals("hello", new Greeter().greet()); }
                }
            """.trimIndent(),
        )

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        // GreeterTest ran before Other was first loaded, so only a report of its own bytes runs it.
        assertContains(output, "0 changed with no source change behind them")
        assertEquals(setOf("dev.sample.OtherTest", "dev.sample.ThirdTest"), ranTests(dir), output)
    }
}
