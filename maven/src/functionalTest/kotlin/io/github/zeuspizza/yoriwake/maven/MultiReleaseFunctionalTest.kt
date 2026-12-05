package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * A source under a root a compiler execution compiles, beside `src/main/java`, maps as a class
 * source: a multi-release overlay compiled into `META-INF/versions/17` and handed to Surefire, and
 * its tests compiled from a second test root. A `java9` directory nothing compiles still forces.
 */
class MultiReleaseFunctionalTest : SelectionFunctionalFixture() {

    private val build = """
        <build>
          <plugins>
            <plugin>
              <artifactId>maven-compiler-plugin</artifactId>
              <executions>
                <execution>
                  <id>compile-overlay</id>
                  <phase>compile</phase>
                  <goals><goal>compile</goal></goals>
                  <configuration>
                    <compileSourceRoots><compileSourceRoot>${'$'}{project.basedir}/src/main/java17</compileSourceRoot></compileSourceRoots>
                    <multiReleaseOutput>true</multiReleaseOutput>
                  </configuration>
                </execution>
                <execution>
                  <id>test-compile-overlay</id>
                  <phase>test-compile</phase>
                  <goals><goal>testCompile</goal></goals>
                  <configuration>
                    <compileSourceRoots><compileSourceRoot>${'$'}{project.basedir}/src/test/java17</compileSourceRoot></compileSourceRoots>
                  </configuration>
                </execution>
              </executions>
            </plugin>
            <plugin>
              <artifactId>maven-surefire-plugin</artifactId>
              <configuration>
                <additionalClasspathElements>
                  <additionalClasspathElement>${'$'}{project.build.outputDirectory}/META-INF/versions/17</additionalClasspathElement>
                </additionalClasspathElements>
              </configuration>
            </plugin>
          </plugins>
        </build>
    """.trimIndent()

    private fun write(project: File, path: String, text: String) =
        File(project, path).apply { parentFile.mkdirs() }.writeText(text.trimIndent() + "\n")

    private fun notes(project: File): Map<String, String> =
        File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }
            .listFiles { file -> file.name.startsWith("decisions.tsv") }.orEmpty()
            .flatMap { it.readLines() }.filter { it.startsWith("#!") }
            .associate { line -> line.removePrefix("#!").split("\t", limit = 2).let { it[0] to it.getOrElse(1) { "" } } }

    /** What the selecting execution of lib printed from its selecting line on, its test classes' results included. */
    private fun ran(output: String): String =
        output.substringAfter("[yoriwake] lib surefire:test (default-test) selecting against ", "")

    private fun select(project: File, message: String): String {
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", message)
        return FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output
    }

    @Test
    fun `a change under a compiled multi-release root selects the tests that ran its classes`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "lib/pom.xml").edit { it.replace("</project>", "$build\n</project>") }
        write(project, "lib/src/main/java17/dev/demo/lib/Overlay.java", """
            package dev.demo.lib;

            public class Overlay {
                public String name() { return "overlay"; }
            }
        """)
        // Loaded by name, as a base release's code reaches an overlay class it cannot compile against.
        write(project, "lib/src/test/java17/dev/demo/lib/OverlayTest.java", """
            package dev.demo.lib;

            import static org.junit.jupiter.api.Assertions.assertEquals;

            import org.junit.jupiter.api.Test;

            class OverlayTest {
                @Test
                void named() throws Exception {
                    Object overlay = Class.forName("dev.demo.lib.Overlay").getConstructor().newInstance();
                    assertEquals("overlay", overlay.getClass().getMethod("name").invoke(overlay));
                }
            }
        """)
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a multi-release overlay")
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()

        File(project, "lib/src/main/java17/dev/demo/lib/Overlay.java").edit { it.replace("return \"overlay\";", "return \"over\" + \"lay\";") }
        val main = select(project, "an overlay edit")
        val mainRun = ran(main)
        assertContains(mainRun, "in dev.demo.lib.OverlayTest", message = main)
        assertFalse("in dev.demo.lib.GreeterTest" in mainRun, main)

        File(project, "lib/src/test/java17/dev/demo/lib/OverlayTest.java").edit { it.replace("void named()", "void isNamed()") }
        val test = select(project, "an overlay test edit")
        val testRun = ran(test)
        assertContains(testRun, "in dev.demo.lib.OverlayTest", message = test)
        assertFalse("in dev.demo.lib.CounterTest" in testRun, test)

        // No execution compiles it: a path below no compile root.
        write(project, "lib/src/main/java9/dev/demo/lib/Stray.java", "package dev.demo.lib;\n\nclass Stray {}")
        val stray = select(project, "an uncompiled source")
        assertContains(stray, "Tests run: 3, Failures: 0")
        assertEquals("unmappable-paths", notes(project)["full-run-kind"], stray)
    }
}
