package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A selecting run on Maven judges an edit in a module or a sibling by what the tested execution can see of it. */
class SiblingSelectionFunctionalTest : SelectionFunctionalFixture() {

    /**
     * kotlin does not reach lib: a comment and a dependency version in lib's POM, then a resource of
     * lib, are no change for it. A file of lib outside `src` that no default leaves out keeps forcing.
     * Maven 4's reactor root among the user properties reaches no module.
     */
    @ParameterizedTest(name = "Maven {0}")
    @ValueSource(strings = ["3.9.16", "4.0.0-rc-7"])
    fun `a module's pom or resource edit selects nothing for executions off its classpath`(maven: String, @TempDir dir: File) {
        val project = committed(dir)
        intoPom(
            project, "lib",
            "<dependencies><dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter-api</artifactId>" +
                "<version>5.11.4</version><scope>test</scope></dependency></dependencies>",
        )
        git(project, "commit", "-q", "-am", "lib names its test API")
        FunctionalMaven.run(maven, project, "verify").succeeded()

        File(project, "lib/pom.xml").edit {
            it.replace("<version>5.11.4</version>", "<version>5.11.3</version>")
                .replace("<artifactId>lib</artifactId>", "<artifactId>lib</artifactId>\n  <!-- touched -->")
        }
        val pom = selectingAgainstHead(project, "kotlin", maven)

        assertContains(selectingLine(pom, "kotlin"), "0 paths coverage cannot see, 1 in modules that are not on this task's classpath", message = pom)
        assertContains(pom, "are no change: lib/pom.xml")
        assertFalse("Running dev.demo.kt.AreaTest" in pom, pom)

        val explained = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:explain", "-pl", "kotlin", "-Dyoriwake.base=HEAD")
            .succeeded().output
        val map = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-kotlin-") }
        assertContains(File(map, "explain.json").readText(), "\"offClasspath\": 1,", message = explained)

        write(project, "lib/src/main/resources/x.json", "{}\n")
        val resource = selectingAgainstHead(project, "kotlin", maven)

        assertContains(resource, "are no change: lib/pom.xml, lib/src/main/resources/x.json")
        assertFalse("Running dev.demo.kt.AreaTest" in resource, resource)

        write(project, "lib/notes.txt", "lib\n")
        val readme = selectingAgainstHead(project, "kotlin", maven)

        assertContains(selectingLine(readme, "kotlin"), "1 paths coverage cannot see", message = readme)
        assertContains(readme, "Running dev.demo.kt.AreaTest")
    }

    /**
     * With `-pl kotlin -am` only kotlin and its parent are built, but lib still counts as a module of
     * the reactor, so its POM is no change for kotlin.
     */
    @ParameterizedTest(name = "Maven {0}")
    @ValueSource(strings = ["3.9.16", "4.0.0-rc-7"])
    fun `a sibling outside a -pl -am selection is owned as in a whole-reactor run`(maven: String, @TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify").succeeded()
        File(project, "lib/pom.xml").edit { it.replace("<artifactId>lib</artifactId>", "<artifactId>lib</artifactId>\n  <!-- touched -->") }

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "kotlin", "-am", "-Dyoriwake.select", "-Dyoriwake.base=HEAD")
            .succeeded().output

        assertContains(selectingLine(output, "kotlin"), "1 in modules that are not on this task's classpath", message = output)
        assertContains(output, "are no change: lib/pom.xml")
        assertFalse("Running dev.demo.kt.AreaTest" in output, output)
    }

    /**
     * Run from kotlin's POM, with a `.mvn` directory keeping the reactor root and its maps where
     * they were, the reactor is kotlin alone: lib, with a POM of its own, is a build this one does
     * not include, so its files are left out. Maven 4's directory it was started from is not compared
     * with the capture's.
     */
    @ParameterizedTest(name = "Maven {0}")
    @ValueSource(strings = ["3.9.16", "4.0.0-rc-7"])
    fun `a sibling's pom is another build's file in a reactor of one module`(maven: String, @TempDir dir: File) {
        val project = committed(dir).also { project ->
            write(project, ".mvn/.gitkeep", "")
            git(project, "add", ".")
            git(project, "commit", "-q", "-m", "a reactor root marker")
            FunctionalMaven.run(maven, project, "verify").succeeded()
        }
        File(project, "lib/pom.xml").edit { it.replace("<artifactId>lib</artifactId>", "<artifactId>lib</artifactId>\n  <!-- touched -->") }

        val output = FunctionalMaven.run(maven, project, "verify", "-f", "kotlin/pom.xml", "-Dyoriwake.select", "-Dyoriwake.base=HEAD")
            .succeeded().output

        assertFalse("not on this task's classpath" in selectingLine(output, "kotlin"), output)
        assertContains(selectingLine(output, "kotlin"), "0 paths coverage cannot see", message = output)
        assertContains(output, "lib holds a build of its own that this build neither includes nor builds, so its files are left out")
        assertFalse("Running dev.demo.kt.AreaTest" in output, output)
    }

    /**
     * lib's POM, edited in three ways that each keep it forcing for kotlin: a value naming the
     * parent's directory, a plugin added, and a build extension declared.
     */
    @Test
    fun `a sibling's pom that names its parent's directory, adds a plugin or declares an extension still forces`(@TempDir dir: File) {
        val project = captured(dir)
        listOf(
            "<properties><shared>${'$'}{project.parent.basedir}/shared</shared></properties>",
            "<build><plugins><plugin><artifactId>maven-help-plugin</artifactId></plugin></plugins></build>",
            "<build><extensions><extension><groupId>org.jacoco</groupId><artifactId>jacoco-maven-plugin</artifactId>" +
                "<version>0.8.12</version></extension></extensions></build>",
        ).forEach { xml ->
            intoPom(project, "lib", xml)
            val output = selectingAgainstHead(project, "kotlin")

            assertContains(selectingLine(output, "kotlin"), "1 paths coverage cannot see", message = "$xml\n$output")
            assertContains(output, "Running dev.demo.kt.AreaTest", message = xml)
            git(project, "checkout", "--", "lib/pom.xml")
        }
    }

    /**
     * modp, which does not depend on lib, filters its test resources with a file of lib's: a change
     * to it keeps forcing modp, though no fork value and no class of modp names lib.
     */
    @Test
    fun `a sibling's file the build reads as a resource filter still forces`(@TempDir dir: File) =
        assertFilterForces(dir, "../lib/src/main/filters/values.properties")

    @Test
    fun `a sibling's resource filter still forces in a checkout whose path holds a space`(@TempDir dir: File) =
        assertFilterForces(File(dir, "First Last").apply { mkdirs() }, "\${project.basedir}/../lib/src/main/filters/values.properties")

    private fun assertFilterForces(dir: File, filter: String) {
        val project = committed(dir)
        intoPom(
            project, "modp",
            "<build><filters><filter>$filter</filter></filters>" +
                "<testResources><testResource><directory>src/test/resources</directory><filtering>true</filtering></testResource></testResources></build>",
        )
        write(project, "lib/src/main/filters/values.properties", "value=1\n")
        write(project, "modp/src/test/resources/filtered.txt", "${'$'}{value}\n")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "modp filters with lib's values")
        FunctionalMaven.run(maven, project, "verify").succeeded()

        write(project, "lib/src/main/filters/values.properties", "value=2\n")
        val output = selectingAgainstHead(project, "modp")

        assertContains(selectingLine(output, "modp"), "1 paths coverage cannot see", message = output)
        assertContains(output, "Running dev.demo.modp.ModTest")
    }

    /**
     * modp, which does not depend on lib, has a profile a file of lib's activates: adding that file
     * keeps forcing modp, though the profile names lib in nothing the build hands the fork.
     */
    @Test
    fun `a sibling's file that activates a profile still forces`(@TempDir dir: File) {
        val project = committed(dir)
        intoPom(
            project, "modp",
            "<profiles><profile><id>marked</id><activation><file><exists>${'$'}{basedir}/../lib/src/main/resources/marker</exists></file></activation>" +
                "<build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId><configuration><environmentVariables>" +
                "<MARKED>yes</MARKED></environmentVariables></configuration></plugin></plugins></build></profile></profiles>",
        )
        git(project, "commit", "-q", "-am", "a file of lib's marks modp")
        FunctionalMaven.run(maven, project, "verify").succeeded()

        write(project, "lib/src/main/resources/marker", "")
        val output = selectingAgainstHead(project, "modp")

        assertContains(selectingLine(output, "modp"), "1 paths coverage cannot see", message = output)
        assertContains(output, "Running dev.demo.modp.ModTest")
    }

    /**
     * modp, which does not depend on lib, with [configuration] in its Surefire's `<configuration>`
     * and [test] and [files] beside its own, [resources] in its `<build>`; committed and captured with
     * [capture] on the command line.
     */
    private fun modpWith(
        dir: File,
        configuration: String,
        test: Pair<String, String>,
        files: Map<String, String> = emptyMap(),
        capture: List<String> = emptyList(),
        resources: String = "",
        maven: String = this.maven,
    ): File = committed(dir).also { project ->
        File(project, "modp/pom.xml").edit {
            it.replace(
                "<artifactId>modp</artifactId>",
                "<artifactId>modp</artifactId>\n  <build>$resources<plugins>$configuration</plugins></build>",
            )
        }
        File(project, "modp/src/test/java/dev/demo/modp/${test.first}.java").writeText(test.second)
        files.forEach { (path, text) -> File(project, path).writeText(text) }
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "modp reaches lib")
        FunctionalMaven.run(maven, project, "verify", *capture.toTypedArray()).succeeded()
    }

    /** A modp test that loads lib's Greeter by name, so only the classes added to its classpath reach it. */
    private val greeterByName = "LibByNameTest" to """
        package dev.demo.modp;

        import static org.junit.jupiter.api.Assertions.assertEquals;

        import org.junit.jupiter.api.Test;

        class LibByNameTest {
            @Test
            void greets() throws Exception {
                Object greeter = Class.forName("dev.demo.lib.Greeter").getConstructor().newInstance();
                assertEquals("Hello, Ada", greeter.getClass().getMethod("greet", String.class).invoke(greeter, "Ada"));
            }
        }
    """.trimIndent()

    private fun surefireAdding(element: String) =
        "<plugin><artifactId>maven-surefire-plugin</artifactId><configuration><additionalClasspathElements>" +
            "<additionalClasspathElement>$element</additionalClasspathElement></additionalClasspathElements></configuration></plugin>"

    /**
     * lib builds into `out`, not `target`, and modp, which does not depend on lib, has a test that
     * loads lib's classes from there by path.
     */
    @Test
    fun `a sibling's own build directory a test reads by path keeps its source edits`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId>\n  <build><directory>${'$'}{project.basedir}/out</directory></build>",
            )
        }
        File(project, ".gitignore").appendText("out/\n")
        File(project, "modp/src/test/java/dev/demo/modp/LibOutTest.java").writeText(
            """
            package dev.demo.modp;

            import static org.junit.jupiter.api.Assertions.assertEquals;

            import java.net.URL;
            import java.net.URLClassLoader;
            import java.nio.file.Path;
            import org.junit.jupiter.api.Test;

            class LibOutTest {
                @Test
                void greets() throws Exception {
                    URL classes = Path.of("..", "lib/out/classes").toUri().toURL();
                    try (URLClassLoader loader = new URLClassLoader(new URL[] { classes }, null)) {
                        Object greeter = loader.loadClass("dev.demo.lib.Greeter").getConstructor().newInstance();
                        assertEquals("Hello, Ada", greeter.getClass().getMethod("greet", String.class).invoke(greeter, "Ada"));
                    }
                }
            }
            """.trimIndent(),
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "lib builds into out")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "modp", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertFalse("not on this task's classpath" in selectingLine(output, "modp"), output)
        assertContains(output, "Running dev.demo.modp.LibOutTest")
    }

    /**
     * lib builds into the root's `build/lib`, outside its own directory, and modp, which does not
     * depend on lib, has a test that loads lib's classes from there by path.
     */
    @Test
    fun `a sibling's build directory outside its own directory keeps its source edits`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId>\n  <build><directory>${'$'}{project.basedir}/../build/lib</directory></build>",
            )
        }
        File(project, ".gitignore").appendText("build/\n")
        File(project, "modp/src/test/java/dev/demo/modp/LibOutTest.java").writeText(
            """
            package dev.demo.modp;

            import static org.junit.jupiter.api.Assertions.assertEquals;

            import java.net.URL;
            import java.net.URLClassLoader;
            import java.nio.file.Path;
            import org.junit.jupiter.api.Test;

            class LibOutTest {
                @Test
                void greets() throws Exception {
                    URL classes = Path.of("..", "build/lib/classes").toUri().toURL();
                    try (URLClassLoader loader = new URLClassLoader(new URL[] { classes }, null)) {
                        Object greeter = loader.loadClass("dev.demo.lib.Greeter").getConstructor().newInstance();
                        assertEquals("Hello, Ada", greeter.getClass().getMethod("greet", String.class).invoke(greeter, "Ada"));
                    }
                }
            }
            """.trimIndent(),
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "lib builds into the root's build directory")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "modp", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertFalse("not on this task's classpath" in selectingLine(output, "modp"), output)
        assertContains(output, "Running dev.demo.modp.LibOutTest")
    }

    @Test
    fun `a sibling's classes added to the fork's classpath keep its edits`(@TempDir dir: File) {
        val project = modpWith(dir, surefireAdding("\${project.basedir}/../lib/target/classes"), greeterByName)
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "modp", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertFalse("not on this task's classpath" in selectingLine(output, "modp"), output)
        assertContains(output, "Running dev.demo.modp.LibByNameTest")
    }

    @Test
    fun `a sibling on the fork's classpath through an unresolvable expression keeps its edits`(@TempDir dir: File) {
        val project = modpWith(dir, surefireAdding("\${project.parent.basedir}/lib/target/classes"), greeterByName)
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "modp", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertFalse("not on this task's classpath" in selectingLine(output, "modp"), output)
        assertContains(output, "Running dev.demo.modp.LibByNameTest")
    }

    /** A modp test that reads lib's sources through the path the system property `lib.dir` holds, naming no file of lib. */
    private val libDirReader = "LibDirTest" to """
        package dev.demo.modp;

        import static org.junit.jupiter.api.Assertions.assertTrue;

        import java.io.File;
        import org.junit.jupiter.api.Test;

        class LibDirTest {
            @Test
            void readsLib() {
                assertTrue(new File(System.getProperty("lib.dir")).isDirectory());
            }
        }
    """.trimIndent()

    /** [libDirReader], taking the path from the JUnit Platform configuration parameter `lib.dir`. */
    private val libDirParameterReader = "LibDirTest" to """
        package dev.demo.modp;

        import static org.junit.jupiter.api.Assertions.assertTrue;

        import java.io.File;
        import org.junit.jupiter.api.Test;
        import org.junit.jupiter.api.extension.BeforeAllCallback;
        import org.junit.jupiter.api.extension.RegisterExtension;

        class LibDirTest {
            static String dir;

            @RegisterExtension
            static BeforeAllCallback parameter = context -> dir = context.getConfigurationParameter("lib.dir").orElseThrow();

            @Test
            void readsLib() {
                assertTrue(new File(dir).isDirectory());
            }
        }
    """.trimIndent()

    private fun surefireConfigured(configuration: String) =
        "<plugin><artifactId>maven-surefire-plugin</artifactId><configuration>$configuration</configuration></plugin>"

    /** Edits lib's Greeter and runs modp alone, selecting; asserts modp's path into lib kept the edit. */
    private fun assertLibDirKeepsEdits(project: File, vararg select: String, maven: String = this.maven) {
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "modp", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", *select)
            .succeeded().output

        assertFalse("not on this task's classpath" in selectingLine(output, "modp"), output)
        assertContains(output, "Running dev.demo.modp.LibDirTest")
    }

    @Test
    fun `a sibling's path in systemProperties keeps its edits`(@TempDir dir: File) {
        val configuration = surefireConfigured("<systemProperties><lib.dir>../lib/src/main/java</lib.dir></systemProperties>")
        assertLibDirKeepsEdits(modpWith(dir, configuration, libDirReader))
    }

    @Test
    fun `a sibling's path in Surefire's configurationParameters keeps its edits`(@TempDir dir: File) {
        val configuration = surefireConfigured(
            "<properties><configurationParameters>lib.dir=../lib/src/main/java</configurationParameters></properties>",
        )
        assertLibDirKeepsEdits(modpWith(dir, configuration, libDirParameterReader))
    }

    @Test
    fun `a sibling's path in systemProperties' property form keeps its edits`(@TempDir dir: File) {
        val configuration = surefireConfigured(
            "<systemProperties><property><name>lib.dir</name><value>../lib/src/main/java</value></property></systemProperties>",
        )
        assertLibDirKeepsEdits(modpWith(dir, configuration, libDirReader))
    }

    @Test
    fun `a sibling's path in the systemPropertiesFile keeps its edits`(@TempDir dir: File) {
        val configuration = surefireConfigured("<systemPropertiesFile>\${project.basedir}/fork.properties</systemPropertiesFile>")
        val files = mapOf("modp/fork.properties" to "lib.dir=../lib/src/main/java\n")
        assertLibDirKeepsEdits(modpWith(dir, configuration, libDirReader, files))
    }

    @Test
    fun `a systemPropertiesFile named through an unresolvable expression keeps a sibling's edits`(@TempDir dir: File) {
        val configuration = surefireConfigured("<systemPropertiesFile>\${project.parent.basedir}/modp/fork.properties</systemPropertiesFile>")
        val files = mapOf("modp/fork.properties" to "lib.dir=../lib/src/main/java\n")
        assertLibDirKeepsEdits(modpWith(dir, configuration, libDirReader, files))
    }

    @Test
    fun `a sibling's path in systemPropertyVariables keeps its edits`(@TempDir dir: File) {
        val configuration = surefireConfigured("<systemPropertyVariables><lib.dir>../lib/src/main/java</lib.dir></systemPropertyVariables>")
        assertLibDirKeepsEdits(modpWith(dir, configuration, libDirReader))
    }

    @ParameterizedTest(name = "Maven {0}")
    @ValueSource(strings = ["3.9.16", "4.0.0-rc-7"])
    fun `a sibling outside a -pl -am selection that a test reads by path keeps its edits`(maven: String, @TempDir dir: File) {
        val configuration = surefireConfigured("<systemPropertyVariables><lib.dir>../lib/src/main/java</lib.dir></systemPropertyVariables>")
        assertLibDirKeepsEdits(modpWith(dir, configuration, libDirReader, maven = maven), "-am", maven = maven)
    }

    @Test
    fun `a sibling's path in a user property keeps its edits`(@TempDir dir: File) {
        val property = "-Dlib.dir=../lib/src/main/java"
        assertLibDirKeepsEdits(modpWith(dir, "", libDirReader, capture = listOf(property)), property)
    }

    @Test
    fun `a sibling's path in the argLine keeps its edits`(@TempDir dir: File) {
        val configuration = surefireConfigured("<argLine>@{argLine} -Dlib.dir=../lib/src/main/java</argLine>")
        assertLibDirKeepsEdits(modpWith(dir, configuration, libDirReader))
    }

    /** [libDirReader], taking the path out of the brackets of a list. */
    private val listedLibDirReader = libDirReader.first to
        libDirReader.second.replace("System.getProperty(\"lib.dir\")", "System.getProperty(\"lib.dir\").replaceAll(\"[\\\\[\\\\]]\", \"\")")

    @ParameterizedTest(name = "Maven {0}")
    @ValueSource(strings = ["3.9.16", "4.0.0-rc-7"])
    fun `a sibling's path in systemPropertyVariables keeps its edits in a checkout whose path holds a space`(maven: String, @TempDir dir: File) {
        val configuration = surefireConfigured("<systemPropertyVariables><lib.dir>\${project.basedir}/../lib/src/main/java</lib.dir></systemPropertyVariables>")
        assertLibDirKeepsEdits(modpWith(File(dir, "First - Last").apply { mkdirs() }, configuration, libDirReader, maven = maven), maven = maven)
    }

    @Test
    fun `a sibling's path quoted in the argLine keeps its edits in a checkout whose path holds a space`(@TempDir dir: File) {
        val configuration = surefireConfigured("<argLine>@{argLine} \"-Dlib.dir=\${project.basedir}/../lib/src/main/java\" -Dother=1</argLine>")
        assertLibDirKeepsEdits(modpWith(File(dir, "First Last").apply { mkdirs() }, configuration, libDirReader))
    }

    @Test
    fun `a sibling's path in a list keeps its edits`(@TempDir dir: File) {
        val configuration = surefireConfigured("<systemPropertyVariables><lib.dir>[\${project.basedir}/../lib/src/main/java]</lib.dir></systemPropertyVariables>")
        assertLibDirKeepsEdits(modpWith(dir, configuration, listedLibDirReader))
    }

    /** `project.baseUri` writes the comma as it is, and the blank as an escape. */
    @Test
    fun `a sibling's path in a file URL keeps its edits in a checkout whose path holds a comma`(@TempDir dir: File) {
        val configuration = surefireConfigured("<systemPropertyVariables><lib.dir>\${project.baseUri}../lib/src/main/java</lib.dir></systemPropertyVariables>")
        val reader = libDirReader.first to libDirReader.second.replace("System.getProperty(\"lib.dir\")", "java.net.URI.create(System.getProperty(\"lib.dir\"))")
        assertLibDirKeepsEdits(modpWith(File(dir, "a, b").apply { mkdirs() }, configuration, reader))
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "a link needs a right there")
    fun `a sibling's path a link of the module's own leads to keeps its edits`(@TempDir dir: File) {
        val project = committed(dir)
        val configuration = surefireConfigured("<systemPropertyVariables><lib.dir>\${project.basedir}/shared</lib.dir></systemPropertyVariables>")
        intoPom(project, "modp", "<build><plugins>$configuration</plugins></build>")
        write(project, "modp/src/test/java/dev/demo/modp/${libDirReader.first}.java", libDirReader.second)
        Files.createSymbolicLink(File(project, "modp/shared").toPath(), Path.of("../lib/src/main/java"))
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "modp links to lib")
        FunctionalMaven.run(maven, project, "verify").succeeded()

        assertLibDirKeepsEdits(project)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "a link needs a right there")
    fun `a sibling's files a tracked link gives the module keep their edits, a new one too`(@TempDir dir: File) {
        val project = committed(dir)
        write(project, "modp/src/test/java/dev/demo/modp/LinkedTest.java", listingTest("\"src/test/data\""))
        write(project, "lib/src/fixtures/max.dat", "3\n")
        Files.createSymbolicLink(File(project, "modp/src/test/data").toPath(), Path.of("../../../lib/src/fixtures"))
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "modp links to lib's fixtures")

        assertBothRun(project, "lib/src/fixtures")
    }

    /** The reactor names gamma by a link; git names its files where they lie, in what looks like a build of its own. */
    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "a link needs a right there")
    fun `a file of a module the reactor reaches through a link keeps its edits where the tests are handed the module's path`(@TempDir dir: File) {
        val project = committed(dir)
        write(
            project, "shared/gamma/pom.xml",
            "<project><modelVersion>4.0.0</modelVersion><parent><groupId>dev.demo</groupId><artifactId>${parentOf(project)}</artifactId><version>1.0</version>" +
                "<relativePath>../../pom.xml</relativePath></parent><artifactId>gamma</artifactId><packaging>pom</packaging></project>\n",
        )
        write(project, "shared/gamma/src/fixtures/max.dat", "3\n")
        File(project, "links").mkdirs()
        Files.createSymbolicLink(File(project, "links/gamma").toPath(), Path.of("../shared/gamma"))
        File(project, "pom.xml").edit { it.replace("<module>modp</module>", "<module>modp</module>\n    <module>links/gamma</module>") }
        val configuration = surefireConfigured("<systemPropertyVariables><data>\${project.basedir}/../links/gamma/src/fixtures</data></systemPropertyVariables>")
        intoPom(project, "modp", "<build><plugins>$configuration</plugins></build>")
        write(project, "modp/src/test/java/dev/demo/modp/LinkedTest.java", listingTest("System.getProperty(\"data\")"))
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "gamma through a link")

        assertBothRun(project, "shared/gamma/src/fixtures")
    }

    private fun parentOf(project: File) = Regex("<artifactId>([^<]+)</artifactId>").find(File(project, "pom.xml").readText())!!.groupValues[1]

    /** Expects `3` in each file of the directory [at]. */
    private fun listingTest(at: String) = """
        package dev.demo.modp;
        import java.nio.file.*;
        class LinkedTest {
            @org.junit.jupiter.api.Test void isThree() throws Exception {
                try (DirectoryStream<Path> files = Files.newDirectoryStream(Path.of($at))) {
                    for (Path file : files) org.junit.jupiter.api.Assertions.assertEquals("3", Files.readString(file).trim());
                }
            }
        }
    """.trimIndent()

    /** Records [project], then edits max.dat in [at], and in its place adds a file beside it: modp's LinkedTest runs for each. */
    private fun assertBothRun(project: File, at: String) {
        FunctionalMaven.run(maven, project, "verify").succeeded()
        fun selecting() = FunctionalMaven.run(maven, project, "verify", "-pl", "modp", "-Dyoriwake.select", "-Dyoriwake.base=HEAD").output

        write(project, "$at/max.dat", "4\n")
        assertContains(selecting(), "LinkedTest.isThree")
        write(project, "$at/max.dat", "3\n")
        write(project, "$at/more.dat", "4\n")
        assertContains(selecting(), "LinkedTest.isThree")
    }

    /** Each hands over a directory the model does not name, and the test names no file of it. */
    @Test
    fun `a sibling's data file reached through an argument file, a user property or a properties file keeps its edits`(@TempDir dir: File) {
        val reader = libDirReader.first to libDirReader.second.replace(
            "assertTrue(new File(System.getProperty(\"lib.dir\")).isDirectory());",
            "for (File file : new File(System.getProperty(\"lib.dir\")).listFiles()) assertTrue(file.length() == 2);",
        )
        val handed = "lib.dir=../lib/src/fixtures"
        for ((name, configuration, property) in listOf(
            Triple("arguments", "<argLine>@{argLine} @\${project.basedir}/fork.args</argLine>", null),
            Triple("user", "", "-D$handed"),
            Triple("properties", "<systemPropertiesFile>\${project.basedir}/fork.properties</systemPropertiesFile>", null),
        )) {
            val project = committed(File(dir, name).apply { mkdirs() })
            intoPom(project, "modp", "<build><plugins>${surefireConfigured(configuration)}</plugins></build>")
            write(project, "modp/src/test/java/dev/demo/modp/${reader.first}.java", reader.second)
            write(project, "modp/fork.args", "-D$handed\n")
            write(project, "modp/fork.properties", "$handed\n")
            write(project, "lib/src/fixtures/limits.dat", "1\n")
            git(project, "add", ".")
            git(project, "commit", "-q", "-m", "modp reads lib's files")
            val given = listOfNotNull(property).toTypedArray()
            FunctionalMaven.run(maven, project, "verify", *given).succeeded()
            write(project, "lib/src/fixtures/limits.dat", "10\n")

            val output = FunctionalMaven.run(maven, project, "verify", "-pl", "modp", "-Dyoriwake.select", "-Dyoriwake.base=HEAD", *given).output

            assertContains(output, "Running dev.demo.modp.LibDirTest", message = "$name: $output")
        }
    }

    /** What a cut leaves of a pattern, such as `../`, is no directory handed over. */
    @Test
    fun `a pattern the fork is handed reaches no module`(@TempDir dir: File) {
        val configuration = surefireConfigured("<systemPropertyVariables><files>../{x,y}/src</files><names>/[a-z]+</names></systemPropertyVariables>")
        val passes = "LibDirTest" to "package dev.demo.modp;\nclass LibDirTest { @org.junit.jupiter.api.Test void passes() { } }\n"
        val project = modpWith(dir, configuration, passes)
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "modp", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1").succeeded().output

        assertContains(selectingLine(output, "modp"), "not on this task's classpath", message = output)
        assertFalse("Running dev.demo.modp.LibDirTest" in output, output)
    }

    @Test
    fun `a sibling's path in a file the argLine names keeps its edits`(@TempDir dir: File) {
        val configuration = surefireConfigured("<argLine>@{argLine} @\${project.basedir}/fork.args</argLine>")
        val files = mapOf("modp/fork.args" to "-Dlib.dir=../lib/src/main/java\n")
        assertLibDirKeepsEdits(modpWith(dir, configuration, libDirReader, files))
    }

    @Test
    fun `a sibling a plugin copies into the build keeps its edits`(@TempDir dir: File) {
        val copy = """
            <plugin>
              <artifactId>maven-dependency-plugin</artifactId>
              <version>3.8.1</version>
              <executions><execution>
                <id>copy-lib</id>
                <phase>generate-test-resources</phase>
                <goals><goal>copy</goal></goals>
                <configuration>
                  <artifactItems><artifactItem>
                    <groupId>dev.demo</groupId><artifactId>lib</artifactId><version>1.0</version>
                  </artifactItem></artifactItems>
                  <outputDirectory>${'$'}{project.build.directory}/copied</outputDirectory>
                  <stripVersion>true</stripVersion>
                </configuration>
              </execution></executions>
            </plugin>
        """.trimIndent()
        val reader = "CopiedLibTest" to """
            package dev.demo.modp;

            import static org.junit.jupiter.api.Assertions.assertNotNull;

            import java.util.jar.JarFile;
            import org.junit.jupiter.api.Test;

            class CopiedLibTest {
                @Test
                void holdsGreeter() throws Exception {
                    try (JarFile jar = new JarFile("target/copied/lib.jar")) {
                        assertNotNull(jar.getEntry("dev/demo/lib/Greeter.class"));
                    }
                }
            }
        """.trimIndent()
        val project = modpWith(dir, copy, reader)
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib,modp", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertFalse("not on this task's classpath" in selectingLine(output, "modp"), output)
        assertContains(output, "Running dev.demo.modp.CopiedLibTest")
    }

    /** build-helper adding [root] as a source root of the module whose build holds it. */
    private fun buildHelperAdding(root: String) = """
        <plugin>
          <groupId>org.codehaus.mojo</groupId>
          <artifactId>build-helper-maven-plugin</artifactId>
          <version>3.6.0</version>
          <executions><execution>
            <id>add-sibling-source</id>
            <phase>generate-sources</phase>
            <goals><goal>add-source</goal></goals>
            <configuration><sources><source>$root</source></sources></configuration>
          </execution></executions>
        </plugin>
    """.trimIndent()

    /** A modp test that calls lib's Greeter, which only a source root of modp's own compiles in. */
    private val greeterCompiledIn = "CompiledGreeterTest" to """
        package dev.demo.modp;

        import static org.junit.jupiter.api.Assertions.assertEquals;

        import org.junit.jupiter.api.Test;

        class CompiledGreeterTest {
            @Test
            void greets() {
                assertEquals("Hello, Ada", new dev.demo.lib.Greeter().greet("Ada"));
            }
        }
    """.trimIndent()

    private fun selectsModp(project: File, test: String) {
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "modp", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertFalse("not on this task's classpath" in selectingLine(output, "modp"), output)
        assertContains(output, "Running dev.demo.modp.$test")
    }

    @Test
    fun `a sibling's sources a build-helper source root compiles in keep their edits`(@TempDir dir: File) {
        val project = modpWith(dir, buildHelperAdding("\${project.basedir}/../lib/src/main/java"), greeterCompiledIn)
        selectsModp(project, "CompiledGreeterTest")
    }

    @Test
    fun `a sibling's sources the compiler's compileSourceRoots compiles in keep their edits`(@TempDir dir: File) {
        // In the compile execution only: at plugin level it would replace testCompile's roots too.
        val compiler = """
            <plugin>
              <artifactId>maven-compiler-plugin</artifactId>
              <executions><execution>
                <id>default-compile</id>
                <configuration><compileSourceRoots>
                  <compileSourceRoot>${'$'}{project.basedir}/src/main/java</compileSourceRoot>
                  <compileSourceRoot>${'$'}{project.basedir}/../lib/src/main/java</compileSourceRoot>
                </compileSourceRoots></configuration>
              </execution></executions>
            </plugin>
        """.trimIndent()
        val project = modpWith(dir, compiler, greeterCompiledIn)
        selectsModp(project, "CompiledGreeterTest")
    }

    @Test
    fun `a sibling's directory a POM resource root holds keeps its edits`(@TempDir dir: File) {
        val reader = "GreeterSourceTest" to """
            package dev.demo.modp;

            import static org.junit.jupiter.api.Assertions.assertNotNull;

            import org.junit.jupiter.api.Test;

            class GreeterSourceTest {
                @Test
                void shipsGreeterSource() {
                    assertNotNull(GreeterSourceTest.class.getResource("/dev/demo/lib/Greeter.java"));
                }
            }
        """.trimIndent()
        val resources = "<resources><resource><directory>\${project.basedir}/../lib/src/main/java</directory></resource></resources>"
        val project = modpWith(dir, "", reader, resources = resources)
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "modp", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertFalse("not on this task's classpath" in selectingLine(output, "modp"), output)
    }

    /**
     * The parent copies files from the reactor root through a resource root, as Apache's parent POMs
     * copy NOTICE and LICENSE; with [includes] (none: every file), [licence] as the LICENSE and
     * [kotlinTest] beside kotlin's own, committed and captured. The build output and maps under the
     * root are left out.
     */
    private fun rootResourceCopying(
        dir: File,
        includes: List<String>,
        kotlinTest: String? = null,
        licence: String = "licence\n",
    ): File = committed(dir).also { project ->
        val selected = includes.joinToString("") { "<include>$it</include>" }.let { if (it.isEmpty()) "" else "<includes>$it</includes>" }
        File(project, "pom.xml").edit {
            it.replace(
                "<build>\n    <pluginManagement>",
                "<build>\n    <resources><resource><directory>\${maven.multiModuleProjectDirectory}</directory>$selected" +
                    "<excludes><exclude>**/target/**</exclude><exclude>.yoriwake/**</exclude></excludes></resource></resources>\n    <pluginManagement>",
            )
        }
        check("multiModuleProjectDirectory" in File(project, "pom.xml").readText()) { "the parent's build moved" }
        write(project, "NOTICE", "notice\n")
        write(project, "LICENSE", licence)
        kotlinTest?.let { write(project, "kotlin/src/test/kotlin/dev/demo/kt/CopiedTest.kt", it) }
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "the parent copies root files")
        FunctionalMaven.run(maven, project, "verify").succeeded()
    }

    /** A kotlin test that loads lib's Greeter source from the classpath, where only the root's copy puts it. */
    private val copiedReader = """
        package dev.demo.kt

        import org.junit.jupiter.api.Assertions.assertNotNull
        import org.junit.jupiter.api.Test

        class CopiedTest {
            @Test
            fun shipsLibSource() {
                assertNotNull(CopiedTest::class.java.getResource("/lib/src/main/java/dev/demo/lib/Greeter.java"))
            }
        }
    """.trimIndent()

    @Test
    fun `a sibling's pom under a resource root whose includes select only root files is no change`(@TempDir dir: File) {
        val project = rootResourceCopying(dir, listOf("NOTICE", "LICENSE"))
        File(project, "lib/pom.xml").edit { it.replace("<artifactId>lib</artifactId>", "<artifactId>lib</artifactId>\n  <!-- touched -->") }

        val output = selectingAgainstHead(project, "kotlin")

        assertContains(output, "are no change: lib/pom.xml")
        assertFalse("Running dev.demo.kt.AreaTest" in output, output)
    }

    /**
     * The LICENSE the parent copies into kotlin's classes names lib's POM, as dubbo's names a
     * module's directory: no kotlin test read it, so lib's POM edit is no change for kotlin; once a
     * test reads it, the edit forces.
     */
    @Test
    fun `a sibling's pom a copied resource names is no change unless a test read that resource`(@TempDir dir: File) {
        val licence = "For the file lib/pom.xml, see its own licence.\n"
        val unread = rootResourceCopying(File(dir, "unread"), listOf("LICENSE"), licence = licence)
        val read = rootResourceCopying(File(dir, "read"), listOf("LICENSE"), licenceReader, licence)
        listOf(unread, read).forEach { project ->
            File(project, "lib/pom.xml").edit { it.replace("<artifactId>lib</artifactId>", "<artifactId>lib</artifactId>\n  <!-- touched -->") }
        }

        val skipped = selectingAgainstHead(unread, "kotlin")
        val forced = selectingAgainstHead(read, "kotlin")

        assertContains(skipped, "are no change: lib/pom.xml")
        assertFalse("Running dev.demo.kt.AreaTest" in skipped, skipped)
        assertContains(selectingLine(forced, "kotlin"), "1 paths coverage cannot see", message = forced)
        assertContains(forced, "Running dev.demo.kt.AreaTest")
    }

    /** A kotlin test that reads the LICENSE the parent copies into its classes. */
    private val licenceReader = """
        package dev.demo.kt

        import org.junit.jupiter.api.Assertions.assertNotNull
        import org.junit.jupiter.api.Test

        class LicenceTest {
            @Test
            fun shipsLicence() {
                assertNotNull(LicenceTest::class.java.getResourceAsStream("/LICENSE")?.use { it.readBytes() })
            }
        }
    """.trimIndent()

    /**
     * lib's Greeter source reaches kotlin's classpath through the parent's root resource, so its
     * edit is not left out as a module kotlin cannot see.
     */
    private fun assertCopiedKeepsEdits(project: File) {
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "kotlin", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertFalse("not on this task's classpath" in selectingLine(output, "kotlin"), output)
    }

    @Test
    fun `a sibling's sources a root resource without includes copies keep their edits`(@TempDir dir: File) {
        assertCopiedKeepsEdits(rootResourceCopying(dir, emptyList(), copiedReader))
    }

    @Test
    fun `a sibling's sources a root resource includes by their directory keep their edits`(@TempDir dir: File) {
        assertCopiedKeepsEdits(rootResourceCopying(dir, listOf("lib/**"), copiedReader))
    }

    @Test
    fun `a sibling's sources a root resource includes by a pattern across directories keep their edits`(@TempDir dir: File) {
        assertCopiedKeepsEdits(rootResourceCopying(dir, listOf("**/*.java"), copiedReader))
    }

    @Test
    fun `a sibling's sources a POM sourceDirectory compiles in keep their edits`(@TempDir dir: File) {
        // A module of its own, since the directory replaces the module's own sources.
        val project = committed(dir).also { project ->
            File(project, "pom.xml").edit { it.replace("<module>modp</module>", "<module>modp</module>\n    <module>mirror</module>") }
            File(project, "mirror/pom.xml").also { it.parentFile.mkdirs() }.writeText(
                File(project, "modp/pom.xml").readText().replace(
                    "<artifactId>modp</artifactId>",
                    "<artifactId>mirror</artifactId>\n  <build><sourceDirectory>\${project.basedir}/../lib/src/main/java</sourceDirectory></build>",
                ),
            )
            File(project, "mirror/src/test/java/dev/demo/mirror/MirrorTest.java").also { it.parentFile.mkdirs() }.writeText(
                greeterCompiledIn.second.replace("package dev.demo.modp;", "package dev.demo.mirror;").replace("CompiledGreeterTest", "MirrorTest"),
            )
            git(project, "add", ".")
            git(project, "commit", "-q", "-m", "mirror compiles lib's sources")
            FunctionalMaven.run(maven, project, "verify").succeeded()
        }
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "mirror", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertFalse("not on this task's classpath" in selectingLine(output, "mirror"), output)
        assertContains(output, "Running dev.demo.mirror.MirrorTest")
    }

    @Test
    fun `a sibling's sources a dependency compiles in keep their edits`(@TempDir dir: File) {
        // lib compiles a class kept under modp, which neither lib nor app depends on.
        val project = committed(dir).also { project ->
            File(project, "lib/pom.xml").edit {
                it.replace(
                    "<artifactId>lib</artifactId>",
                    "<artifactId>lib</artifactId>\n  <build><plugins>${buildHelperAdding("\${project.basedir}/../modp/src/shared/java")}</plugins></build>",
                )
            }
            File(project, "modp/src/shared/java/dev/demo/shared/Shout.java").also { it.parentFile.mkdirs() }.writeText(
                """
                package dev.demo.shared;

                public class Shout {
                    public static String loud(String text) {
                        return text.toUpperCase();
                    }
                }
                """.trimIndent(),
            )
            File(project, "app/src/test/java/dev/demo/app/ShoutTest.java").writeText(
                """
                package dev.demo.app;

                import static org.junit.jupiter.api.Assertions.assertEquals;

                import org.junit.jupiter.api.Test;

                class ShoutTest {
                    @Test
                    void shouts() {
                        assertEquals("HI", dev.demo.shared.Shout.loud("hi"));
                    }
                }
                """.trimIndent(),
            )
            git(project, "add", ".")
            git(project, "commit", "-q", "-m", "lib compiles a shared class")
            FunctionalMaven.run(maven, project, "verify").succeeded()
        }
        File(project, "modp/src/shared/java/dev/demo/shared/Shout.java").edit { it.replace("text.toUpperCase()", "text.toUpperCase(java.util.Locale.ROOT)") }
        git(project, "commit", "-q", "-am", "an edit")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib,app", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertFalse("not on this task's classpath" in selectingLine(output, "app"), output)
        assertContains(output, "Running dev.demo.app.ShoutTest")
    }

    /** Writes [text] at [path] under [project], with the directories it needs. */
    private fun write(project: File, path: String, text: String) =
        File(project, path).apply { parentFile.mkdirs() }.writeText(text)

    /** [module] alone, selecting against HEAD, so every edit in the working tree is the change. */
    private fun selectingAgainstHead(project: File, module: String, maven: String = this.maven): String =
        FunctionalMaven.run(maven, project, "verify", "-pl", module, "-Dyoriwake.select", "-Dyoriwake.base=HEAD")
            .succeeded().output
}
