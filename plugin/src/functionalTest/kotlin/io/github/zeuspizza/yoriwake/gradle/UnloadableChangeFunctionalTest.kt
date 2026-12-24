package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * A changed class no entry of a test task's classpath carries, such as another module's test class,
 * is no change for that task: its test JVM cannot load the class by any name.
 */
class UnloadableChangeFunctionalTest : FunctionalTestSupport() {

    /** `:b` tests against `:a`'s main output, with [extra] in its build script. */
    private fun twoModules(
        dir: File,
        extra: String = "",
        fixtures: Boolean = false,
        userTest: String = "assertEquals(1, new User().n());",
        separately: Boolean = false,
    ) {
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"two\"\ninclude(\"a\", \"b\")\n")
        val junit = """
            repositories { mavenCentral() }
            tasks.test { useJUnitPlatform() }
        """.trimIndent()
        val deps = """
            testImplementation(platform("org.junit:junit-bom:5.11.4"))
            testImplementation("org.junit.jupiter:junit-jupiter")
            testRuntimeOnly("org.junit.platform:junit-platform-launcher")
        """.trimIndent()
        write(dir, "a/build.gradle.kts", """
            plugins { `java-library`; jacoco; id("io.github.zeuspizza.yoriwake")${if (fixtures) "; `java-test-fixtures`" else ""} }
            dependencies {
            $deps
            }
            $junit
        """.trimIndent())
        write(dir, "b/build.gradle.kts", """
            plugins { java; jacoco; id("io.github.zeuspizza.yoriwake") }
            dependencies {
            $deps
                implementation(project(":a"))
                ${if (fixtures) "testImplementation(testFixtures(project(\":a\")))" else ""}
            }
            $junit
            $extra
        """.trimIndent())
        write(dir, "a/src/main/java/dev/a/Thing.java", "package dev.a;\npublic class Thing { public int n() { return 1; } }\n")
        write(dir, "a/src/test/java/dev/a/ThingTest.java", test("dev.a", "ThingTest", "assertEquals(1, new Thing().n());"))
        write(dir, "b/src/main/java/dev/b/User.java", "package dev.b;\npublic class User { public int n() { return new dev.a.Thing().n(); } }\n")
        write(dir, "b/src/test/java/dev/b/UserTest.java", test("dev.b", "UserTest", userTest))
        if (fixtures) write(dir, "a/src/testFixtures/java/dev/a/Fixture.java", "package dev.a;\npublic class Fixture { public static int one() { return 1; } }\n")
        ignoreBuildOutputs(dir)
        git(dir, "init", "-q")
        commit(dir, "base")
        // Separately when `:b:test` reads `:a`'s test output with no task dependency, which Gradle
        // refuses within one build that also compiles it.
        if (separately) listOf(":a:test", ":b:test").forEach { runner(dir, it).build() } else runner(dir, "test").build()
    }

    private fun test(pkg: String, name: String, body: String) = """
        package $pkg;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class $name { @Test void passes() { $body } }
    """.trimIndent() + "\n"

    private fun write(dir: File, path: String, text: String) =
        File(dir, path).apply { parentFile.mkdirs() }.writeText(text)

    /**
     * Selects `:b:test` after `a`'s test output is built, so the changed class is compiled. `a`'s test
     * classes are built in a build of their own: in one build Gradle may start `:b:test`, which does
     * not depend on them, while `:a:compileTestJava` is still rewriting its output.
     */
    private fun selectB(dir: File): String {
        runner(dir, ":a:testClasses").build()
        File(dir, "b/build/test-results").deleteRecursively()
        return runner(dir, ":b:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output
    }

    /** Selects `:b:test` with `a`'s test classes never built, as a run of `:b:test` alone leaves them. */
    private fun selectBUnbuilt(dir: File): String {
        File(dir, "a/build/classes/java/test").deleteRecursively()
        File(dir, "b/build/test-results").deleteRecursively()
        return runner(dir, ":b:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output
    }

    private fun ranInB(dir: File): Set<String> =
        File(dir, "b/build/test-results/test").listFiles { f: File -> f.name.endsWith(".xml") }.orEmpty()
            .mapTo(sortedSetOf()) { it.name.removePrefix("TEST-").removeSuffix(".xml") }

    @Test
    fun `another module's changed test class is no change for a task that cannot load it`(@TempDir dir: File) {
        twoModules(dir)
        write(dir, "a/src/test/java/dev/a/ThingTest.java", test("dev.a", "ThingTest", "assertEquals(2, new Thing().n() + 1);"))

        val output = selectB(dir)

        assertEquals(emptySet(), ranInB(dir), output)
        assertContains(output, "1 compiled to classes no entry of this task's classpath carries")
        assertFalse("still count as changes" in output, output)
    }

    @Test
    fun `under otherModulesStrict another module's changed test class counts for a task that cannot load it`(@TempDir dir: File) {
        twoModules(dir)
        write(dir, "a/src/test/java/dev/a/ThingTest.java", test("dev.a", "ThingTest", "assertEquals(2, new Thing().n() + 1);"))
        val narrowed = selectB(dir)
        assertEquals(emptySet(), ranInB(dir), narrowed)

        // The same change set again, with the setting on: the default's result must not be reused.
        val output = runner(dir, ":b:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pyoriwake.otherModulesStrict").build().output
        val explained = runner(dir, ":b:yoriwakeExplainTest", "-Pyoriwake.base=HEAD", "-Pyoriwake.otherModulesStrict").build().output

        assertFalse(":b:test UP-TO-DATE" in output, output)
        assertEquals(setOf("dev.b.UserTest"), ranInB(dir), output)
        assertFalse("compiled to classes no entry of this task's classpath carries" in output, output)
        assertFalse("no entry of this task's classpath carries" in explained, explained)
    }

    @Test
    fun `turning otherModulesStrict on runs the task again where the content of every changed path is already in its key`(@TempDir dir: File) {
        // With pathIgnore's defaults off the key holds every changed path's content, the setting on or off.
        twoModules(dir, extra = "yoriwake { pathIgnoreDefaults.set(false) }")
        write(dir, "a/src/test/java/dev/a/ThingTest.java", test("dev.a", "ThingTest", "assertEquals(2, new Thing().n() + 1);"))
        val narrowed = selectB(dir)
        assertEquals(emptySet(), ranInB(dir), narrowed)

        val output = runner(dir, ":b:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pyoriwake.otherModulesStrict").build().output

        assertFalse(":b:test UP-TO-DATE" in output, output)
        assertEquals(setOf("dev.b.UserTest"), ranInB(dir), output)
    }

    @Test
    fun `under otherModulesStrict a second edit of another module's test class runs the task again`(@TempDir dir: File) {
        twoModules(dir)
        val strict = arrayOf(":b:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pyoriwake.otherModulesStrict")
        write(dir, "a/src/test/java/dev/a/ThingTest.java", test("dev.a", "ThingTest", "assertEquals(2, new Thing().n() + 1);"))
        runner(dir, *strict).build()
        write(dir, "a/src/test/java/dev/a/ThingTest.java", test("dev.a", "ThingTest", "assertEquals(3, new Thing().n() + 2);"))

        val output = runner(dir, *strict).build().output

        assertFalse(":b:test UP-TO-DATE" in output, output)
    }

    @Test
    fun `under otherModulesStrict an untracked file that cannot be read does not fail the build`(@TempDir dir: File) {
        twoModules(dir)
        val file = File(dir, "docker-data/owned-by-root").apply { parentFile.mkdirs(); writeText("x") }
        org.junit.jupiter.api.Assumptions.assumeTrue(makeUnreadable(file))
        try {
            runner(dir, ":b:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pyoriwake.otherModulesStrict").build()
        } finally {
            makeReadable(file)
        }
    }

    @Test
    fun `another module's changed test class a path handed to the test JVM reaches still forces`(@TempDir dir: File) {
        twoModules(dir, extra = "tasks.test { systemProperty(\"a.tests\", rootDir.resolve(\"a/build/classes/java/test\").path) }")
        write(dir, "a/src/test/java/dev/a/ThingTest.java", test("dev.a", "ThingTest", "assertEquals(2, new Thing().n() + 1);"))

        val output = selectB(dir)

        assertEquals(setOf("dev.b.UserTest"), ranInB(dir), output)
        assertFalse("no entry of this task's classpath carries" in output, output)
        assertContains(output, Regex("""still count as changes \(.*\): a/src/test/java/dev/a/ThingTest\.java: [^;]*handed-path"""))
    }

    @Test
    fun `another module's changed test fixture on the classpath is still judged`(@TempDir dir: File) {
        twoModules(dir, fixtures = true)
        write(dir, "a/src/testFixtures/java/dev/a/Fixture.java", "package dev.a;\npublic class Fixture { public static int one() { return 2 - 1; } }\n")

        val output = selectB(dir)

        // Judged by coverage and absence as before, whatever that decides.
        assertFalse("no entry of this task's classpath carries" in output, output)
    }

    @Test
    fun `another module's changed test class never compiled is no change for a task that cannot load it`(@TempDir dir: File) {
        twoModules(dir)
        write(dir, "a/src/test/java/dev/a/ThingTest.java", test("dev.a", "ThingTest", "assertEquals(2, new Thing().n() + 1);"))

        val output = selectBUnbuilt(dir)

        assertEquals(emptySet(), ranInB(dir), output)
        assertContains(output, "1 changed class source(s) of which no compiled class was found")
        assertContains(output, "are no change: a/src/test/java/dev/a/ThingTest.java")
    }

    @Test
    fun `another module's never-compiled test class forces a task whose classpath names its output`(@TempDir dir: File) {
        twoModules(
            dir,
            extra = "dependencies { testRuntimeOnly(files(rootDir.resolve(\"a/build/classes/java/test\"))) }",
            separately = true,
        )
        write(dir, "a/src/test/java/dev/a/ThingTest.java", test("dev.a", "ThingTest", "assertEquals(2, new Thing().n() + 1);"))

        val output = selectBUnbuilt(dir)

        assertEquals(setOf("dev.b.UserTest"), ranInB(dir), output)
        assertFalse("of which no compiled class was found" in output, output)
    }

    @Test
    fun `another module's never-compiled test class a test of the task reads forces`(@TempDir dir: File) {
        twoModules(dir, userTest = "assertEquals(true, new java.io.File(\"../a/src/test/java/dev/a/ThingTest.java\").isFile());")
        write(dir, "a/src/test/java/dev/a/ThingTest.java", test("dev.a", "ThingTest", "assertEquals(2, new Thing().n() + 1);"))

        val output = selectBUnbuilt(dir)

        assertEquals(setOf("dev.b.UserTest"), ranInB(dir), output)
        assertFalse("of which no compiled class was found" in output, output)
        assertContains(output, Regex("""still count as changes \(.*\): a/src/test/java/dev/a/ThingTest\.java: [^;]*named-in-class"""))
    }

    @Test
    fun `another module's changed main class is judged as before when its tests were never built`(@TempDir dir: File) {
        twoModules(dir)
        write(dir, "a/src/main/java/dev/a/Thing.java", "package dev.a;\npublic class Thing { public int n() { return 2 - 1; } }\n")

        val output = selectBUnbuilt(dir)

        assertEquals(setOf("dev.b.UserTest"), ranInB(dir), output)
        assertFalse("of which no compiled class was found" in output, output)
        assertFalse("no entry of this task's classpath carries" in output, output)
        assertFalse("still count as changes" in output, output)
    }
}
