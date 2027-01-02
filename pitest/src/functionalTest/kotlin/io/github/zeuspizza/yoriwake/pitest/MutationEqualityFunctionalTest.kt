package io.github.zeuspizza.yoriwake.pitest

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** PIT narrowed by the answer reports each mutant as PIT over every test does, covered and killed by the same tests. */
class MutationEqualityFunctionalTest {

    private fun testClassesRun(output: String): Int = Regex("Sending (\\d+) test classes to minion").find(output)!!.groupValues[1].toInt()

    /** Runs PIT narrowed, then over every test for [changed], which the edit touched, and compares; returns the narrowed run's mutants and console. */
    private fun PitestBuild.comparedWithEveryTest(changed: Set<String>): Pair<Collection<Mutant>, String> {
        val output = run("pitest").output
        assertContains(output, "[yoriwake] PIT mutates ")
        val narrowed = mutants()
        val coverage = coverage(changed)
        val full = runWithEveryTest(changed).output
        assertContains(full, "[yoriwake] PIT runs as configured")
        assertTrue(testClassesRun(output) < testClassesRun(full), "every test was run for the coverage: $output")
        assertEquals(mutants(), narrowed)
        assertEquals(coverage(changed), coverage)
        assertTrue(coverage.isNotEmpty())
        assertEquals(changed, narrowed.keys.map { it.substringBefore(' ') }.toSet(), output)
        return narrowed.values to output
    }

    @ParameterizedTest
    @MethodSource("io.github.zeuspizza.yoriwake.pitest.Tools#both")
    fun `a changed class is mutated alone, covered by a new test, a nested one and one behind a static initialiser too`(tools: Tools, @TempDir dir: File) {
        val build = PitestBuild(dir, "demo", tools)
        build.write(
            "src/test/java/dev/demo/OuterTest.java",
            """
            package dev.demo;
            import org.junit.jupiter.api.*;
            class OuterTest {
                @Nested class Inner { @Test void greets() { Assertions.assertFalse(new Alpha().label().isEmpty()); } }
            }
            """.trimIndent(),
        )
        // Whichever of the two runs first uses the registry, and so the changed class; the other only follows it.
        build.write("src/main/java/dev/demo/Registry.java", "package dev.demo;\n\npublic class Registry {\n    static final int SIZE = new Alpha().twice(3);\n}\n")
        for (name in listOf("RegistryOneTest", "RegistryTwoTest")) build.write(
            "src/test/java/dev/demo/$name.java",
            "package dev.demo;\nclass $name { @org.junit.jupiter.api.Test void size() { org.junit.jupiter.api.Assertions.assertEquals(6, Registry.SIZE); } }\n",
        )
        build.recorded()
        build.edit("src/main/java/dev/demo/Alpha.java", "Alpha {\n", "Alpha {\n    static int sign(int n) { return n < 0 ? -1 : 1; }\n\n")
        build.write(
            "src/test/java/dev/demo/ZetaTest.java",
            """
            package dev.demo;
            class ZetaTest { @org.junit.jupiter.api.Test void signs() { org.junit.jupiter.api.Assertions.assertEquals(-1, Alpha.sign(-2)); } }
            """.trimIndent(),
        )

        val (mutants, _) = build.comparedWithEveryTest(setOf("dev.demo.Alpha"))

        val covering = mutants.flatMap { it.killingTests + it.succeedingTests }.joinToString()
        assertContains(covering, "ZetaTest")
        assertContains(covering, "Registry")
        assertContains(covering, "nested-class:Inner")
        assertTrue(mutants.any { it.status == "KILLED" } && mutants.any { it.status == "SURVIVED" }, mutants.toString())
    }

    @ParameterizedTest
    @MethodSource("io.github.zeuspizza.yoriwake.pitest.Tools#both")
    fun `a Kotlin file's own classes are mutated, its facade and nested ones too`(tools: Tools, @TempDir dir: File) {
        val build = PitestBuild(dir, "demo-kotlin", tools, plugin = "kotlin(\"jvm\") version \"2.1.20\"", extra = "dependencies { testImplementation(kotlin(\"test\")) }")
        build.write(
            "src/main/kotlin/dev/demokt/Shapes.kt",
            "package dev.demokt\n\nclass Shapes {\n    class Square(val side: Int) { fun area() = side * side }\n}\n\n" +
                "fun large(areas: List<Int>): List<Int> = areas.filter { it > 10 }\n",
        )
        build.write(
            "src/test/kotlin/dev/demokt/ShapesTest.kt",
            "package dev.demokt\n\nimport kotlin.test.*\n\nclass ShapesTest {\n    @Test fun area() = assertEquals(9, Shapes.Square(3).area())\n" +
                "    @Test fun large() = assertEquals(listOf(11), large(listOf(9, 11)))\n}\n",
        )
        build.recorded()
        build.edit("src/main/kotlin/dev/demokt/Shapes.kt", "it > 10", "it >= 11")

        build.comparedWithEveryTest(setOf("dev.demokt.Shapes\$Square", "dev.demokt.ShapesKt"))
    }

    @Test
    fun `a test the recording left out of a class it knows is among those that cover the change`(@TempDir dir: File) {
        val build = PitestBuild(
            dir, "demo", Tools.NEWEST,
            extra = "tasks.test { useJUnitPlatform { if (!project.hasProperty(\"all\")) excludeTags(\"slow\") } }",
        )
        build.write(
            "src/test/java/dev/demo/MixedTest.java",
            """
            package dev.demo;
            import org.junit.jupiter.api.*;
            import static org.junit.jupiter.api.Assertions.*;
            class MixedTest {
                @Test void quick() { assertEquals("Beta", new Beta().label()); }
                @Test @Tag("slow") void slow() { assertEquals(-1, Alpha.sign(-2)); }
            }
            """.trimIndent(),
        )
        build.edit("src/main/java/dev/demo/Alpha.java", "Alpha {\n", "Alpha {\n    static int sign(int n) { return n < 0 ? -1 : 1; }\n\n")
        build.recorded()
        build.edit("src/main/java/dev/demo/Alpha.java", "n < 0", "0 > n")

        val (mutants, _) = build.comparedWithEveryTest(setOf("dev.demo.Alpha"))

        assertTrue(mutants.any { mutant -> mutant.killingTests.any { "slow" in it } }, mutants.toString())
    }

    @Test
    fun `a project whose tests get its classes as a jar has its own classes mutated`(@TempDir dir: File) {
        val build = PitestBuild(dir, "demo", Tools.NEWEST, plugin = "java\n`java-test-fixtures`")
        build.recorded()
        build.edit("src/main/java/dev/demo/Alpha.java", "n * 2", "n + n")

        build.comparedWithEveryTest(setOf("dev.demo.Alpha"))
    }
}
