package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertFalse

/**
 * A module whose tests are a module of their own runs them on the module path, where Surefire puts
 * the agent too: its tests start, are captured, and a selecting run narrows them.
 */
class ModulePathFunctionalTest : SelectionFunctionalFixture() {

    /** The demo with a module `jpms` whose tests declare a module requiring the main one, committed. */
    private fun modular(dir: File): File = FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
        File(project, "pom.xml").edit { it.replace("<module>modp</module>", "<module>modp</module>\n    <module>jpms</module>") }
        val module = File(project, "jpms")
        mapOf(
            "pom.xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                    <groupId>dev.demo</groupId>
                    <artifactId>demo-maven</artifactId>
                    <version>1.0</version>
                  </parent>
                  <artifactId>jpms</artifactId>
                </project>
            """,
            "src/main/java/module-info.java" to "module dev.demo.jpms { exports dev.demo.jpms; }",
            "src/main/java/dev/demo/jpms/Alpha.java" to "package dev.demo.jpms; public class Alpha { public int value() { return 1; } }",
            "src/main/java/dev/demo/jpms/Beta.java" to "package dev.demo.jpms; public class Beta { public int value() { return 2; } }",
            "src/test/java/module-info.java" to
                "open module dev.demo.jpms.test { requires dev.demo.jpms; requires org.junit.jupiter.api; }",
            "src/test/java/dev/demo/jpms/test/AlphaTest.java" to """
                package dev.demo.jpms.test;
                class AlphaTest {
                    @org.junit.jupiter.api.Test void value() { org.junit.jupiter.api.Assertions.assertEquals(1, new dev.demo.jpms.Alpha().value()); }
                }
            """,
            // By name, so AlphaTest runs before Beta is first loaded and a change to Beta leaves it out.
            "src/test/resources/junit-platform.properties" to
                "junit.jupiter.testclass.order.default=org.junit.jupiter.api.ClassOrderer${'$'}ClassName",
            "src/test/java/dev/demo/jpms/test/BetaTest.java" to """
                package dev.demo.jpms.test;
                class BetaTest {
                    @org.junit.jupiter.api.Test void value() { org.junit.jupiter.api.Assertions.assertEquals(2, new dev.demo.jpms.Beta().value()); }
                }
            """,
        ).forEach { (path, text) -> File(module, path).apply { parentFile.mkdirs() }.writeText(text.trimIndent() + "\n") }
        File(project, ".gitignore").writeText("target/\n")
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "demo")
    }

    @Test
    fun `tests on the module path are captured and a selecting run narrows them`(@TempDir dir: File) {
        val project = modular(dir)

        val recording = FunctionalMaven.run(maven, project, "verify", "-pl", "jpms").succeeded().output
        assertContains(recording, "Running dev.demo.jpms.test.AlphaTest")
        assertContains(recording, "Running dev.demo.jpms.test.BetaTest")
        assertContains(recording, "[yoriwake] jpms surefire:test (default-test) map updated: ")

        File(project, "jpms/src/main/java/dev/demo/jpms/Beta.java").edit { it.replace("return 2;", "return 3 - 1;") }
        git(project, "commit", "-q", "-am", "an edit")

        val selecting = FunctionalMaven.run(maven, project, "verify", "-pl", "jpms", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output
        assertContains(selecting, "Running dev.demo.jpms.test.BetaTest")
        assertFalse("Running dev.demo.jpms.test.AlphaTest" in selecting, selecting)
    }
}
