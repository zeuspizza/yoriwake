package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains

/**
 * A POM that names a module's directory in another letter case than the disk has, as macOS and Windows
 * let it. The module is still the one its files are read from, so an edit in it stays a change.
 */
class ModuleDirectoryLetterCaseFunctionalTest : SelectionFunctionalFixture() {

    @BeforeEach
    fun `the file system ignores case`(@TempDir dir: File) {
        File(dir, "probe").writeText("")
        assumeTrue(File(dir, "PROBE").exists(), "the file system tells letter cases apart")
    }

    /** modp, which does not depend on lib, with [xml] in its POM and a [test] of its own; committed and captured. */
    private fun modpWith(dir: File, xml: String, test: String = "", vararg files: Pair<String, String>): File = committed(dir).also { project ->
        intoPom(project, "modp", xml)
        if (test.isNotEmpty()) File(project, "modp/src/test/java/dev/demo/modp/ReachesTest.java").writeText(
            "package dev.demo.modp;\nclass ReachesTest {\n    @org.junit.jupiter.api.Test\n    void reaches() throws Exception { $test }\n}\n",
        )
        files.forEach { (path, text) -> File(project, path).apply { parentFile.mkdirs() }.writeText(text) }
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "modp reaches lib")
        FunctionalMaven.run(maven, project, "verify").succeeded()
    }

    /** Edits lib's `Greeter`, or [file], and selects over lib and modp: the edit fails the modp [test] that reads it, unless it is left out. */
    private fun assertFails(
        project: File,
        test: String = "ReachesTest",
        file: String = "lib/src/main/java/dev/demo/lib/Greeter.java",
        edit: (String) -> String = { it.replace("\"Hello, \"", "\"Hi, \"") },
        modules: String = "lib,modp",
    ) {
        File(project, file).edit(edit)
        git(project, "commit", "-q", "-am", "an edit")
        val output = FunctionalMaven.run(
            maven, project, "verify", "-pl", modules, "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", "-Dmaven.test.failure.ignore",
        ).output
        assertContains(output, Regex("Tests run: 1, Failures: 1.*$test"))
    }

    private fun surefire(configuration: String) =
        "<build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId><configuration>$configuration</configuration></plugin></plugins></build>"

    @Test
    fun `a system property`(@TempDir dir: File) = assertFails(
        modpWith(
            dir, surefire("<systemPropertyVariables><lib.dir>../Lib/src/main/java/dev/demo/lib</lib.dir></systemPropertyVariables>"),
            """for (java.io.File file : new java.io.File(System.getProperty("lib.dir")).listFiles())
                if (java.nio.file.Files.readString(file.toPath()).contains("Hi, ")) throw new AssertionError(file);""",
        ),
    )

    private val greets = "if (!new dev.demo.lib.Greeter().greet(\"Ada\").equals(\"Hello, Ada\")) throw new AssertionError();"

    private val greetsByName = """Object greeter = Class.forName("dev.demo.lib.Greeter").getConstructor().newInstance();
        if (!greeter.getClass().getMethod("greet", String.class).invoke(greeter, "Ada").equals("Hello, Ada")) throw new AssertionError();"""

    private fun onClasspath(entry: String) = surefire(
        "<additionalClasspathElements><additionalClasspathElement>\${project.basedir}/../Lib/target/$entry</additionalClasspathElement></additionalClasspathElements>",
    )

    @Test
    fun `an entry of the test classpath`(@TempDir dir: File) = assertFails(modpWith(dir, onClasspath("classes"), greetsByName))

    @Test
    fun `a jar on the test classpath`(@TempDir dir: File) = assertFails(modpWith(dir, onClasspath("lib-1.0.jar"), greetsByName))

    @Test
    fun `a source directory`(@TempDir dir: File) {
        val helper = "<build><plugins><plugin><groupId>org.codehaus.mojo</groupId><artifactId>build-helper-maven-plugin</artifactId>" +
            "<version>3.6.0</version><executions><execution><id>add</id><phase>generate-sources</phase><goals><goal>add-source</goal></goals>" +
            "<configuration><sources><source>\${project.basedir}/../Lib/src/main/java</source></sources></configuration></execution></executions></plugin></plugins></build>"
        assertFails(modpWith(dir, helper, greets))
    }

    @Test
    fun `a resource filter`(@TempDir dir: File) {
        val values = "lib/src/main/filters/values.properties"
        val project = modpWith(
            dir,
            "<build><filters><filter>../Lib/src/main/filters/values.properties</filter></filters><testResources><testResource>" +
                "<directory>src/test/resources</directory><filtering>true</filtering></testResource></testResources></build>",
            """if (!new String(getClass().getResourceAsStream("/filtered.txt").readAllBytes()).trim().equals("1")) throw new AssertionError();""",
            values to "value=1\n", "modp/src/test/resources/filtered.txt" to "\${value}\n",
        )
        assertFails(project, file = values, edit = { it.replace("1", "2") })
    }

    /** The module's directory is then no reactor module's by its name, and one that holds a POM is another build's. No class names `greetings`. */
    @Test
    fun `a module element`(@TempDir dir: File) {
        val project = committed(dir)
        check(File(project, "lib").renameTo(File(project, "greetings")))
        File(project, "pom.xml").edit { it.replace("<module>lib</module>", "<module>Greetings</module>") }
        git(project, "add", "-A")
        git(project, "commit", "-q", "-m", "the reactor names Greetings")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        assertFails(project, "AppTest", "greetings/src/main/java/dev/demo/lib/Greeter.java", modules = "Greetings,app")
    }
}
