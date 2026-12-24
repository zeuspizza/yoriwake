package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A class the capture did not hold runs only the tests of what calls it, unless some test did
 * something that could have found it: then every test runs, as before listings were recorded.
 */
class NewClassFunctionalTest : FunctionalTestSupport() {

    /** One JVM per test class, so a test is not run for sharing one with the caller of the new class. */
    private val forkingBuild = "$minimalBuild\ntasks.test { setForkEvery(1) }\n"

    private fun main(name: String, body: String, type: String = "public class") =
        "src/main/java/dev/sample/$name.java" to "package dev.sample;\n$type $name { $body }\n"

    private fun test(name: String, body: String, head: String = "") = "src/test/java/dev/sample/$name.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.*;
        $head
        class $name { @Test void t() throws Exception { $body } }
    """.trimIndent()

    private val sources = arrayOf(
        main("Caller", "public int n() { return 1; }"),
        main("Other", "public int n() { return 1; }"),
        "src/main/java/dev/sample/Internal.java" to """
            package dev.sample;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.CLASS) public @interface Internal { }
        """.trimIndent(),
        "src/main/java/dev/sample/Visible.java" to """
            package dev.sample;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME) public @interface Visible { }
        """.trimIndent(),
        test("CallerTest", "assertTrue(new Caller().n() > 0);"),
        test("OtherTest", "assertEquals(1, new Other().n());"),
    )
    private val callerTest = setOf("dev.sample.CallerTest")
    private val both = callerTest + "dev.sample.OtherTest"

    /** Records [sources] and [extra], adds [added] and has Caller call `New` when there is one, then selects. */
    private fun select(
        dir: File,
        extra: List<Pair<String, String>> = emptyList(),
        added: List<Pair<String, String>>,
        script: String = forkingBuild,
        before: () -> Unit = {},
        vararg args: String,
    ): String {
        build(dir, "build.gradle.kts" to script, *sources, *extra.toTypedArray())
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "sample")
        runner(dir, "test", *args).build()
        File(dir, "build/test-results").deleteRecursively()
        for ((path, text) in added) File(dir, path).apply { parentFile.mkdirs() }.writeText(text)
        if (added.any { it.first.endsWith("/New.java") }) {
            File(dir, "src/main/java/dev/sample/Caller.java")
                .writeText("package dev.sample;\npublic class Caller { public int n() { return New.one(); } }\n")
        }
        before()
        return runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", *args).build().output
    }

    private fun new(annotation: String = "") = listOf(main("New", "static int one() { return 1; }", "$annotation public class"))

    private fun assertNarrowed(dir: File, output: String) {
        assertEquals(callerTest, ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        assertEquals(null, decisionNotes(dir)["refusal-kind"], output)
    }

    @Test
    fun `a new class with an annotation only its class file keeps runs the tests of its caller`(@TempDir dir: File) {
        assertNarrowed(dir, select(dir, added = new("@Internal")))
    }

    @Test
    fun `a new class with no annotation runs the tests of its caller`(@TempDir dir: File) {
        assertNarrowed(dir, select(dir, added = new()))
    }

    @Test
    fun `a new class with an annotation a scan can read runs every test`(@TempDir dir: File) {
        val output = select(dir, added = new("@Visible"))

        assertEquals(both, ranTests(dir), output)
        assertEquals("annotations-unrecorded", decisionNotes(dir)["refusal-kind"], output)
        assertContains(output, "carries an annotation that can be read at run time")
    }

    @Test
    fun `a new class runs every test once one walked the sources`(@TempDir dir: File) {
        val walk = test(
            "WalkTest",
            "try (var files = java.nio.file.Files.walk(java.nio.file.Paths.get(\"src/main/java\"))) { assertTrue(files.count() > 0); }",
        )
        val output = select(dir, extra = listOf(walk), added = new())

        assertEquals(both + "dev.sample.WalkTest", ranTests(dir), output)
        assertEquals("no-coverage-for-changed", decisionNotes(dir)["full-run-kind"], output)
        assertEquals("dev.sample.New=new-class", decisionNotes(dir)["uncovered"], output)
    }

    @Test
    fun `an annotated new class runs every test once one walked the sources, saying which directory`(@TempDir dir: File) {
        val walk = test("ListTest", "assertTrue(new java.io.File(\"src/main/java/dev/sample\").list().length > 0);")
        val output = select(dir, extra = listOf(walk), added = new("@Internal"))

        assertEquals(both + "dev.sample.ListTest", ranTests(dir), output)
        assertContains(output, "a test JVM listed the directory src/main/java/dev/sample")
    }

    @Test
    fun `a new class runs every test when a test read a list of classes the test task itself writes`(@TempDir dir: File) {
        val script = """
            $minimalBuild
            tasks.test {
                val classes = sourceSets["main"].output.classesDirs
                val index = layout.buildDirectory.file("index.txt").get().asFile
                doFirst { index.writeText(classes.asFileTree.files.joinToString("\n") { it.name }) }
            }
        """.trimIndent()
        val index = test("IndexTest", "assertTrue(java.nio.file.Files.readAllLines(java.nio.file.Paths.get(\"build/index.txt\")).size() > 0);")
        val output = select(
            dir, extra = listOf(index), added = new(), script = script,
            before = { File(dir, "build/index.txt").delete() },
        )

        assertEquals(both + "dev.sample.IndexTest", ranTests(dir), output)
    }

    @Test
    fun `a new class runs every test once one asked for its file by a name joined at run time`(@TempDir dir: File) {
        val ask = test(
            "AskTest",
            "String name = \"Ne\".concat(\"w\"); assertNull(getClass().getClassLoader().getResource(\"dev/sample/\" + name + \".class\"));",
        )
        // The test fails once the class is there, which is the point: it depends on it.
        build(dir, "build.gradle.kts" to minimalBuild, *sources, ask)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "sample")
        runner(dir, "test").build()
        File(dir, new().single().first).writeText(new().single().second)

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").buildAndFail().output

        assertContains(output, "AskTest > t() FAILED")
        assertEquals("no-coverage-for-changed", decisionNotes(dir)["full-run-kind"], output)
    }

    @Test
    fun `a new class runs every test when a test listed a directory the test task itself fills`(@TempDir dir: File) {
        val script = """
            $minimalBuild
            tasks.test {
                val classes = sourceSets["main"].output.classesDirs
                val exploded = layout.buildDirectory.dir("exploded").get().asFile
                doFirst { classes.files.forEach { it.copyRecursively(exploded, overwrite = true) } }
            }
        """.trimIndent()
        val exploded = test("ExplodedTest", "assertTrue(new java.io.File(\"build/exploded/dev/sample\").list().length > 0);")
        val output = select(
            dir, extra = listOf(exploded), added = new(), script = script,
            before = { File(dir, "build/exploded").deleteRecursively() },
        )

        assertEquals(both + "dev.sample.ExplodedTest", ranTests(dir), output)
    }

    @Test
    fun `a new class in a package that did not exist runs every test`(@TempDir dir: File) {
        val output = select(dir, added = listOf("src/main/java/dev/fresh/Lone.java" to "package dev.fresh;\npublic class Lone { int n() { return 1; } }\n"))

        assertEquals(both, ranTests(dir), output)
    }

    /** As 0.11.0 left it, which did not record what the test JVMs listed. */
    @Test
    fun `a new class runs every test on a map without listings, saying so`(@TempDir dir: File) {
        val output = select(
            dir, added = new(),
            before = { assertTrue(File(dir, ".gradle/yoriwake").walk().single { it.name == AgentContract.LISTING_TOUCH_FILE }.delete()) },
        )

        assertEquals(both, ranTests(dir), output)
        assertEquals("no-coverage-for-changed", decisionNotes(dir)["full-run-kind"], output)
        assertContains(output, "does not record what the test JVMs listed")
    }

    @Test
    fun `under loadedClassesStrict a new class runs every test`(@TempDir dir: File) {
        val output = select(dir, added = new("@Internal"), args = arrayOf("-Pyoriwake.loadedClassesStrict"))

        assertEquals(both, ranTests(dir), output)
        assertEquals("annotations-unrecorded", decisionNotes(dir)["refusal-kind"], output)
    }
}
