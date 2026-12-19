package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertContains
import kotlin.test.assertFalse

/**
 * Each execution Maven cannot select for is named with its token, runs every test, and is left as
 * the host configured it.
 */
class DeclineFunctionalTest {

    private val maven = FunctionalMaven.MATRIX[1]

    private fun File.edit(transform: (String) -> String) = writeText(transform(readText()))

    private fun declined(project: File, vararg arguments: String): String =
        FunctionalMaven.run(maven, project, "verify", *arguments).succeeded().output

    @Test
    fun `forkCount 0 runs Surefire inside Maven's own JVM and is declined`(@TempDir dir: File) {
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId>\n  <build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                    "<configuration><forkCount>0</forkCount></configuration></plugin></plugins></build>",
            )
        }

        val output = declined(project)

        assertContains(output, "[yoriwake] lib surefire:test (default-test) declined, surefire-in-process: forkCount=0")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `forkCount 0 as a project property is declined as well`(@TempDir dir: File) {
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)
        File(project, "lib/pom.xml").edit {
            it.replace("<artifactId>lib</artifactId>", "<artifactId>lib</artifactId>\n  <properties><forkCount>0</forkCount></properties>")
        }

        val output = declined(project, "-pl", "lib")

        assertContains(output, "[yoriwake] lib surefire:test (default-test) declined, surefire-in-process: forkCount=0")
    }

    @Test
    fun `an execution that shares its agent with a declined one keeps the agent as configured`(@TempDir dir: File) {
        // Failsafe takes prepare-agent's argLine too: scoping it for Surefire would change what the
        // declined Failsafe records.
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId>\n  <build><plugins><plugin><artifactId>maven-failsafe-plugin</artifactId>" +
                    "<version>2.22.2</version><executions><execution><goals><goal>integration-test</goal></goals>" +
                    "</execution></executions></plugin></plugins></build>",
            )
        }

        val output = declined(project, "-pl", "lib")

        assertContains(output, "[yoriwake] lib failsafe:integration-test (default) declined, surefire-version")
        assertContains(
            output,
            "[yoriwake] lib surefire:test (default-test) declined, surefire-version: its JaCoCo agent also reaches lib failsafe:integration-test (default)",
        )
    }

    @Test
    fun `a Surefire older than 3_0_0 is declined`(@TempDir dir: File) {
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)
        File(project, "pom.xml").edit {
            it.replace("<artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version>", "<artifactId>maven-surefire-plugin</artifactId><version>2.22.2</version>")
        }

        // Only `lib`: Surefire 2 cannot run the module-path module on this JDK.
        val output = declined(project, "-pl", "lib")

        assertContains(output, "[yoriwake] lib surefire:test (default-test) declined, surefire-version: maven-surefire-plugin 2.22.2 is older than 3.0.0")
    }

    @Test
    fun `a JUnit 4 provider named in the POM beside the JUnit Platform is declined`(@TempDir dir: File) {
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId>\n  <build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId><dependencies>" +
                    "<dependency><groupId>org.apache.maven.surefire</groupId><artifactId>surefire-junit4</artifactId>" +
                    "<version>3.5.6</version></dependency></dependencies></plugin></plugins></build>\n" +
                    "  <dependencies><dependency><groupId>junit</groupId><artifactId>junit</artifactId>" +
                    "<version>4.13.2</version><scope>test</scope></dependency></dependencies>",
            )
        }

        val output = declined(project)

        assertContains(output, "[yoriwake] lib surefire:test (default-test) declined, surefire-legacy-provider")
    }

    @Test
    fun `a build without JaCoCo's agent is declined`(@TempDir dir: File) {
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)
        File(project, "pom.xml").edit { it.replace(Regex("""\s*<plugin>\s*<groupId>org.jacoco</groupId>.*?</plugin>""", RegexOption.DOT_MATCHES_ALL), "") }

        val output = declined(project)

        assertContains(output, "[yoriwake] lib surefire:test (default-test) declined, no-jacoco-plugin")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `a module with Android packaging is declined`(@TempDir dir: File) {
        // The android-maven-plugin defines the `aar` lifecycle but needs an Android SDK to run; a
        // build extension mapping `aar` to the plain compile and test goals stands in for it.
        val repository = File(dir, "repository/dev/sample/aar-lifecycle/1.0").apply { mkdirs() }
        File(repository, "aar-lifecycle-1.0.pom").writeText(
            "<project><modelVersion>4.0.0</modelVersion><groupId>dev.sample</groupId>" +
                "<artifactId>aar-lifecycle</artifactId><version>1.0</version></project>",
        )
        JarOutputStream(File(repository, "aar-lifecycle-1.0.jar").outputStream()).use { jar ->
            jar.putNextEntry(JarEntry("META-INF/plexus/components.xml"))
            jar.write(AAR_LIFECYCLE.toByteArray())
        }
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId>\n  <packaging>aar</packaging>\n" +
                    "  <pluginRepositories><pluginRepository><id>aar-lifecycle</id>" +
                    "<url>${File(dir, "repository").toURI()}</url></pluginRepository></pluginRepositories>\n" +
                    "  <build><extensions><extension><groupId>dev.sample</groupId><artifactId>aar-lifecycle</artifactId>" +
                    "<version>1.0</version></extension></extensions></build>",
            )
        }

        val output = try {
            declined(project, "-pl", "lib")
        } finally {
            File(FunctionalMaven.localRepo, "dev/sample/aar-lifecycle").deleteRecursively()
        }

        assertContains(output, "[yoriwake] lib surefire:test (default-test) declined, maven-android-packaging: packaging aar")
        assertContains(output, "Tests run: 2, Failures: 0")
        assertFalse("map updated" in output, output)
    }

    @Test
    fun `jacoco skip is declined`(@TempDir dir: File) {
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)

        val output = declined(project, "-Djacoco.skip=true")

        assertContains(output, "[yoriwake] lib surefire:test (default-test) declined, jacoco-disabled")
    }

    private companion object {
        /** The `aar` packaging's lifecycle, reduced to compiling and running the tests. */
        val AAR_LIFECYCLE = """
            <component-set><components><component>
              <role>org.apache.maven.lifecycle.mapping.LifecycleMapping</role>
              <role-hint>aar</role-hint>
              <implementation>org.apache.maven.lifecycle.mapping.DefaultLifecycleMapping</implementation>
              <configuration><lifecycles><lifecycle><id>default</id><phases>
                <process-resources>org.apache.maven.plugins:maven-resources-plugin:3.3.1:resources</process-resources>
                <compile>org.apache.maven.plugins:maven-compiler-plugin:3.13.0:compile</compile>
                <process-test-resources>org.apache.maven.plugins:maven-resources-plugin:3.3.1:testResources</process-test-resources>
                <test-compile>org.apache.maven.plugins:maven-compiler-plugin:3.13.0:testCompile</test-compile>
                <test>org.apache.maven.plugins:maven-surefire-plugin:3.5.6:test</test>
              </phases></lifecycle></lifecycles></configuration>
            </component></components></component-set>
        """.trimIndent()
    }
}
