package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.FieldSource
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

/** One POM entry attaches yoriwake to a Maven build, and on its own it changes nothing. */
class MavenAttachFunctionalTest {

    @ParameterizedTest(name = "Maven {0}")
    @FieldSource("io.github.zeuspizza.yoriwake.maven.FunctionalMaven#MATRIX")
    fun `the plugin attaches on every supported Maven`(version: String, @TempDir dir: File) {
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)

        val output = FunctionalMaven.run(version, project, "verify").succeeded().output

        assertContains(output, "[yoriwake] attached to Maven $version")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `a Maven older than the floor gets a named line and an untouched build`(@TempDir dir: File) {
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)

        val output = FunctionalMaven.run(FunctionalMaven.BELOW_FLOOR, project, "verify").succeeded().output

        assertContains(output, "[yoriwake] maven-version: Maven ${FunctionalMaven.BELOW_FLOOR} is older than 3.9.0")
        assertFalse("[yoriwake] attached" in output, output)
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `a Maven that is not released gets a named line and an untouched build`(@TempDir dir: File) {
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)

        val output = FunctionalMaven.runPlain(FunctionalMaven.PRE_RELEASE, project, "verify").succeeded().output

        assertContains(output, "[yoriwake] maven-version: Maven ${FunctionalMaven.PRE_RELEASE} is not a release")
        assertFalse("[yoriwake] attached" in output, output)
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `enabled false in the plugin's configuration says and changes nothing`(@TempDir dir: File) {
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)
        val pom = File(project, "pom.xml")
        pom.writeText(
            pom.readText().replace(
                "<extensions>true</extensions>",
                "<extensions>true</extensions>\n        <configuration><enabled>false</enabled></configuration>",
            )
        )

        val output = FunctionalMaven.run(FunctionalMaven.MATRIX.first(), project, "verify").succeeded().output

        assertFalse("[yoriwake]" in output, output)
    }

    /**
     * A root POM that aggregates its own parent and alone declares the plugin, as Apache PDFBox's
     * does: Maven builds the parent first, and neither it nor `app` inherits the entry. [managed] is
     * what `app` manages the plugin with, if it does.
     */
    private fun aggregatorAfterItsParent(dir: File, managed: String? = null): File {
        fun pom(path: String, content: String) = File(dir, path).apply { parentFile.mkdirs() }.writeText(
            """<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>$content</project>""",
        )
        fun parent(path: String) =
            "<parent><groupId>demo</groupId><artifactId>demo-parent</artifactId><version>1</version><relativePath>$path</relativePath></parent>"
        fun plugin(version: String) =
            "<plugins><plugin><groupId>io.github.zeuspizza</groupId><artifactId>yoriwake-maven-plugin</artifactId>$version</plugin></plugins>"
        File(dir, ".mvn").mkdirs()
        pom("parent/pom.xml", "<groupId>demo</groupId><artifactId>demo-parent</artifactId><version>1</version><packaging>pom</packaging>")
        pom(
            "pom.xml",
            parent("parent/pom.xml") + "<artifactId>reactor</artifactId><packaging>pom</packaging>" +
                "<modules><module>parent</module><module>app</module></modules>" +
                "<build><defaultGoal>test-compile yoriwake:doctor</defaultGoal>" +
                "${plugin("<version>\${yoriwake.version}</version><extensions>true</extensions>")}</build>",
        )
        val management = managed?.let { "<build><pluginManagement>${plugin(it)}</pluginManagement></build>" }
        pom("app/pom.xml", parent("../parent/pom.xml") + "<artifactId>app</artifactId>" + management.orEmpty())
        return dir
    }

    @ParameterizedTest(name = "Maven {0}")
    @FieldSource("io.github.zeuspizza.yoriwake.maven.FunctionalMaven#MATRIX")
    fun `a goal resolves to the attached version in a project that does not inherit the plugin's entry`(version: String, @TempDir dir: File) {
        val project = aggregatorAfterItsParent(dir)
        // Off, too: the doctor is what says so.
        val output = FunctionalMaven.run(
            version, project, "test-compile", "yoriwake:doctor", "io.github.zeuspizza:yoriwake-maven-plugin:doctor", "-Dyoriwake.enabled=false",
        ).succeeded().output

        for (module in listOf("demo-parent", "reactor", "app")) assertEquals(2, doctors(output, module), "$module:\n$output")
    }

    /** How often [output] shows the doctor of this build's version run in [module]. */
    private fun doctors(output: String, module: String) =
        Regex("""--- yoriwake\S*:${Regex.escape(FunctionalMaven.pluginVersion)}:doctor \(default-cli\) @ $module """).findAll(output).count()

    @Test
    fun `a goal the POM asks for by default resolves, also where the plugin is managed without a version`(@TempDir dir: File) {
        val project = aggregatorAfterItsParent(dir, managed = "<configuration><narrowDependencies>true</narrowDependencies></configuration>")

        val output = FunctionalMaven.run(FunctionalMaven.MATRIX.last(), project).succeeded().output

        for (module in listOf("demo-parent", "reactor", "app")) assertEquals(1, doctors(output, module), "$module:\n$output")
    }

    @Test
    fun `a project that manages the plugin's version itself keeps it`(@TempDir dir: File) {
        val project = aggregatorAfterItsParent(dir, managed = "<version>0.0.0-of-its-own</version>")

        val result = FunctionalMaven.run(FunctionalMaven.MATRIX.first(), project, "test-compile", "yoriwake:doctor")

        assertNotEquals(0, result.exitCode, result.output)
        assertContains(result.output, Regex("""yoriwake-maven-plugin:(jar:)?0\.0\.0-of-its-own"""))
    }

    @Test
    fun `a build that asks for no goal of the plugin keeps its effective POMs`(@TempDir dir: File) {
        val project = aggregatorAfterItsParent(dir)
        val out = File(dir, "effective.xml")

        FunctionalMaven.run(FunctionalMaven.MATRIX.last(), project, "help:effective-pom", "-Doutput=${out.path}").succeeded()

        assertEquals(1, Regex("<artifactId>yoriwake-maven-plugin</artifactId>").findAll(out.readText()).count(), out.readText())
    }

    @Test
    fun `Surefire's effective configuration is the same with and without the plugin`(@TempDir dir: File) {
        val withPlugin = FunctionalMaven.copy(FunctionalMaven.demo, File(dir, "with"))
        val without = FunctionalMaven.copy(FunctionalMaven.demo, File(dir, "without"))
        val pom = File(without, "pom.xml")
        pom.writeText(pom.readText().replace(Regex("""\s*<!-- The one entry.*?</plugin>""", RegexOption.DOT_MATCHES_ALL), ""))

        fun surefire(project: File): String {
            val out = File(project, "effective.xml")
            FunctionalMaven.run(
                FunctionalMaven.MATRIX.last(), project, "-pl", "lib", "help:effective-pom", "-Doutput=${out.path}",
            ).succeeded()
            return Regex("""<plugin>(?:(?!</plugin>).)*?<artifactId>maven-surefire-plugin</artifactId>.*?</plugin>""", RegexOption.DOT_MATCHES_ALL)
                .findAll(out.readText()).joinToString("\n") { it.value }
        }

        val expected = surefire(without)
        assertFalse(expected.isEmpty(), "the effective POM names no Surefire plugin")
        assertEquals(expected, surefire(withPlugin))
    }
}
