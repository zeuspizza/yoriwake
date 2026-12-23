package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * GraalVM's native plugin builds the native test image from the ids Surefire's test JVMs list, and
 * reads nothing else: a test a run leaves out must be listed too, or it is never tested natively and
 * the build passes. The image itself is not built here, so no GraalVM is needed.
 */
class NativeTestIdsFunctionalTest : SelectionFunctionalFixture() {

    private val nativePlugin = """
        <plugin>
          <groupId>org.graalvm.buildtools</groupId>
          <artifactId>native-maven-plugin</artifactId>
          <version>1.1.21</version>
          <extensions>true</extensions>
          <configuration><skipNativeTests>true</skipNativeTests></configuration>
          <executions><execution><id>native-test</id><goals><goal>test</goal></goals><phase>test</phase></execution></executions>
        </plugin>
    """.trimIndent()

    private val lib = setOf("dev.demo.lib.CounterTest", "dev.demo.lib.GreeterTest")

    private fun mvn(project: File, vararg arguments: String): String =
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib,app", *arguments).succeeded().output

    /** The demo with [plugin] in its root POM, recorded, then without any build output, as a fresh checkout is. */
    private fun recorded(dir: File, plugin: String = nativePlugin): File {
        val project = committed(dir)
        File(project, "pom.xml").edit { it.replace("<!-- The one entry that turns yoriwake on. -->", plugin) }
        git(project, "commit", "-q", "-am", "native plugin")
        mvn(project)
        noOutput(project)
        return project
    }

    private fun noOutput(project: File) = listOf("lib", "app").forEach { File(project, "$it/target").deleteRecursively() }

    private fun editApp(project: File) {
        File(project, "app/src/main/java/dev/demo/app/App.java").edit { it.replace("\"app\"", "\"a\" + \"pp\"") }
        git(project, "commit", "-q", "-am", "an edit")
    }

    /** The test classes [module]'s last run ran, by their reports. */
    private fun ran(project: File, module: String): Set<String> =
        File(project, "$module/target/surefire-reports").listFiles { file -> file.extension == "xml" }.orEmpty()
            .map { it.name.removePrefix("TEST-").removeSuffix(".xml") }.toSet()

    /** The test classes [module]'s ids name, from the directory the native plugin gave [runner]'s test JVMs. */
    private fun ids(project: File, module: String, runner: String = "surefire"): Set<String> =
        idsIn(File(project, "$module/target/maven-$runner-plugin-test-ids"))

    private fun idsIn(directory: File): Set<String> =
        directory.listFiles { file -> file.name.startsWith("junit-platform-unique-ids") }.orEmpty()
            .flatMap(File::readLines).map { it.substringAfter("[class:").substringBefore("]") }.toSet()

    @Test
    fun `the image's ids name a test class a selecting run left out`(@TempDir dir: File) {
        val project = recorded(dir)
        editGreeter(project)

        val output = mvn(project, "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")

        assertEquals(setOf("dev.demo.lib.GreeterTest"), ran(project, "lib"), output)
        assertEquals(lib, ids(project, "lib"), output)
    }

    @Test
    fun `the image's ids name every test class when a selecting run left them all out`(@TempDir dir: File) {
        val project = recorded(dir)
        editApp(project)

        val output = mvn(project, "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")

        assertEquals(emptySet(), ran(project, "lib"), output)
        assertEquals(lib, ids(project, "lib"), output)
    }

    @Test
    fun `the image's ids name a test class a complement run left out`(@TempDir dir: File) {
        val project = recorded(dir)
        editGreeter(project)
        mvn(project, "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
        noOutput(project)

        val output = mvn(project, "-Dyoriwake.complement")

        assertEquals(setOf("dev.demo.lib.CounterTest"), ran(project, "lib"), output)
        assertEquals(lib, ids(project, "lib"), output)
    }

    @Test
    fun `the image's ids name a test class Failsafe left out`(@TempDir dir: File) {
        val failsafe = """
            <plugin><artifactId>maven-surefire-plugin</artifactId><configuration><skip>true</skip></configuration></plugin>
            <plugin>
              <artifactId>maven-failsafe-plugin</artifactId>
              <version>3.5.6</version>
              <configuration><includes><include>**/*Test.java</include></includes><runOrder>alphabetical</runOrder></configuration>
              <executions><execution><goals><goal>integration-test</goal><goal>verify</goal></goals></execution></executions>
            </plugin>
        """.trimIndent()
        val project = recorded(dir, nativePlugin + "\n" + failsafe)
        editApp(project)

        val output = mvn(project, "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")

        assertEquals(lib, ids(project, "lib", "failsafe"), output)
    }

    @Test
    fun `a list of the tests left out that cannot be written is said`(@TempDir dir: File) {
        // A prefix naming a directory nothing makes: neither JUnit's list nor the one beside it can be written.
        val unwritable = """
            <plugin>
              <artifactId>maven-surefire-plugin</artifactId>
              <configuration><systemPropertyVariables>
                <junit.platform.listeners.uid.tracking.output.file.prefix>absent/ids</junit.platform.listeners.uid.tracking.output.file.prefix>
              </systemPropertyVariables></configuration>
            </plugin>
        """.trimIndent()
        val project = recorded(dir, nativePlugin + "\n" + unwritable)
        editGreeter(project)

        val output = mvn(project, "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")

        assertContains(output, "lib surefire:test (default-test): could not list the tests this run left out in ")
    }

    @Test
    fun `a build that lists its test ids for itself gets only those that ran`(@TempDir dir: File) {
        val project = recorded(
            dir,
            """
            <plugin>
              <artifactId>maven-surefire-plugin</artifactId>
              <configuration><systemPropertyVariables>
                <junit.platform.listeners.uid.tracking.enabled>true</junit.platform.listeners.uid.tracking.enabled>
                <junit.platform.listeners.uid.tracking.output.dir>${'$'}{project.build.directory}/ids</junit.platform.listeners.uid.tracking.output.dir>
              </systemPropertyVariables></configuration>
            </plugin>
            """.trimIndent(),
        )
        editGreeter(project)

        val output = mvn(project, "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")

        assertEquals(setOf("dev.demo.lib.GreeterTest"), idsIn(File(project, "lib/target/ids")), output)
    }
}
