package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * A changed POM is judged by what it does to the Surefire execution: one that runs its tests as the
 * map recorded leaves the classpath and the class bytes to decide what runs; one whose Surefire
 * configuration or the properties it reads differ runs every test, and so does one to a plugin
 * that runs before the tests or to Surefire's own plugin dependencies; `.mvn` keeps forcing. Another
 * module's POM keeps forcing too, unless `narrowDependencies` judges it by its text: the record
 * holds the tested module's own plugin executions only.
 */
class BuildEditByEffectFunctionalTest {

    private val maven = FunctionalMaven.MATRIX[1]

    // Its first build that packages gives a project without `.mvn` a root, which the next build sees.
    private val maven4 = FunctionalMaven.PRE_RELEASE

    private fun git(project: File, vararg arguments: String) {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
    }

    private fun write(project: File, path: String, text: String) = File(project, path).apply { parentFile.mkdirs() }.writeText(text)

    private fun edit(project: File, path: String, from: String, to: String) = File(project, path).let { file ->
        val text = file.readText()
        check(from in text) { "$from not in $path" }
        file.writeText(text.replace(from, to))
    }

    /** The demo with [files], committed, and lib captured. */
    private fun captured(dir: File, vararg files: Pair<String, String>, maven: String = this.maven): File =
        FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
            // Maven 4's project local repository left untracked, as a project ignoring only module targets has it.
            File(project, ".gitignore").writeText("target/\n!/.mvn/target/\n")
            files.forEach { (path, text) -> write(project, path, text) }
            git(project, "init", "-q")
            git(project, "add", ".")
            git(project, "commit", "-q", "-m", "demo")
            FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        }

    private fun selecting(project: File, vararg goals: String = arrayOf("verify"), maven: String = this.maven): String =
        FunctionalMaven.run(maven, project, *goals, "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD").succeeded().output

    private fun notes(project: File): Map<String, String> =
        File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }
            .listFiles { file -> file.name.startsWith("decisions.tsv") }.orEmpty()
            .flatMap { it.readLines() }.filter { it.startsWith("#!") }
            .associate { line -> line.removePrefix("#!").split("\t", limit = 2).let { it[0] to it.getOrElse(1) { "" } } }

    private fun ran(output: String): Set<String> =
        Regex("Running (dev\\.demo\\.lib\\.\\w+)").findAll(output).map { it.groupValues[1] }.toSet()

    private val all = setOf("dev.demo.lib.GreeterTest", "dev.demo.lib.CounterTest")

    @Test
    fun `a POM edit that leaves the Surefire execution as recorded runs nothing extra`(@TempDir dir: File) {
        // A clean the capture did not run leaves the record as it was.
        val cases = listOf(maven, maven4).flatMap { version -> listOf(arrayOf("verify"), arrayOf("clean", "verify")).map { version to it } }
        cases.forEachIndexed { index, (version, goals) ->
            val project = captured(File(dir, "case$index"), maven = version)
            edit(project, "lib/pom.xml", "<artifactId>lib</artifactId>", "<artifactId>lib</artifactId>\n  <description>The library</description>")
            edit(project, "pom.xml", "<packaging>pom</packaging>", "<packaging>pom</packaging>\n  <url>https://example.com</url>")

            val output = selecting(project, goals = goals, maven = version)

            assertEquals(emptySet(), ran(output), "$version: $output")
            assertContains(output, "leave what the test task runs its tests with as the map recorded it", message = "$version: $output")
        }
    }

    @Test
    fun `a POM property that is a switch for treating failures runs nothing extra`(@TempDir dir: File) {
        val project = captured(dir)
        // A second execution, whose record holds the first one's configuration too. Its own differs, or
        // Surefire leaves it out as already run.
        edit(
            project, "lib/pom.xml", "</parent>",
            "</parent>\n  <build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId><executions><execution>" +
                "<id>again</id><phase>test</phase><goals><goal>test</goal></goals><configuration><runOrder>reversealphabetical</runOrder></configuration></execution></executions></plugin></plugins></build>",
        )
        git(project, "commit", "-q", "-am", "the tests twice")
        val twice = FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded().output
        assertEquals(4, Regex("Running dev\\.demo\\.lib\\.").findAll(twice).count(), twice)
        edit(
            project, "lib/pom.xml", "<artifactId>lib</artifactId>",
            "<artifactId>lib</artifactId>\n  <properties><maven.test.failure.ignore>true</maven.test.failure.ignore><surefire.rerunFailingTestsCount>1</surefire.rerunFailingTestsCount></properties>",
        )

        val output = selecting(project)

        assertEquals(emptySet(), ran(output), output)
        assertContains(output, "leave what the test task runs its tests with as the map recorded it", message = output)
    }

    @Test
    fun `a POM edit to Surefire's configuration or a property it reads runs every test`(@TempDir dir: File) {
        val edits = listOf(
            "<artifactId>lib</artifactId>" to
                "<artifactId>lib</artifactId>\n  <build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                "<configuration><excludedGroups>slow</excludedGroups></configuration></plugin></plugins></build>",
            "<artifactId>lib</artifactId>" to "<artifactId>lib</artifactId>\n  <properties><surefire.timeout>600</surefire.timeout></properties>",
            "<artifactId>lib</artifactId>" to "<artifactId>lib</artifactId>\n  <properties><forkCount>2</forkCount></properties>",
        )
        edits.forEachIndexed { index, (from, to) ->
            val project = captured(File(dir, "case$index"))
            edit(project, "lib/pom.xml", from, to)

            val output = selecting(project)

            assertEquals(all, ran(output), "$to: $output")
            assertEquals("build-edit-inputs-changed", notes(project)["refusal-kind"], "$to: $output")
        }
    }

    @Test
    fun `a POM edit to a plugin run before the tests or to Surefire's plugin dependencies runs every test`(@TempDir dir: File) {
        val lib = "<artifactId>lib</artifactId>"
        // lib has no resources: the classpath stays as recorded, only the plugin's configuration moves.
        val resources = "$lib\n  <build><plugins><plugin><artifactId>maven-resources-plugin</artifactId>" +
            "<configuration><escapeString>\\</escapeString></configuration></plugin></plugins></build>"
        // The version the tests already run with, so the run itself is as before.
        val pluginDependency = "$lib\n  <build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId><dependencies><dependency>" +
            "<groupId>org.opentest4j</groupId><artifactId>opentest4j</artifactId><version>1.3.0</version>" +
            "</dependency></dependencies></plugin></plugins></build>"
        // Read by the resources mojo only through its own parameter's expression.
        val skip = "$lib\n  <properties><maven.resources.skip>true</maven.resources.skip></properties>"
        listOf(maven to resources, maven to pluginDependency, maven to skip, maven4 to resources).forEachIndexed { index, (version, to) ->
            val project = captured(File(dir, "case$index"), maven = version)
            edit(project, "lib/pom.xml", lib, to)

            val output = selecting(project, maven = version)

            assertEquals(all, ran(output), "$version $to: $output")
            assertEquals("build-edit-inputs-changed", notes(project)["refusal-kind"], "$version $to: $output")
        }
    }

    @Test
    fun `a POM property Surefire's configuration reads through an expression runs every test when it changes`(@TempDir dir: File) {
        val project = captured(dir)
        edit(
            project, "lib/pom.xml", "<artifactId>lib</artifactId>",
            "<artifactId>lib</artifactId>\n  <properties><demo.flag>one</demo.flag></properties>\n" +
                "  <build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId><configuration>" +
                "<environmentVariables><DEMO_FLAG>${'$'}{demo.flag}</DEMO_FLAG></environmentVariables>" +
                "</configuration></plugin></plugins></build>",
        )
        git(project, "commit", "-q", "-am", "flag")
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        edit(project, "lib/pom.xml", "<demo.flag>one</demo.flag>", "<demo.flag>two</demo.flag>")

        val output = selecting(project)

        assertEquals(all, ran(output), output)
        assertEquals("build-edit-inputs-changed", notes(project)["refusal-kind"], output)
    }

    @Test
    fun `another module's POM edit the other rules keep runs every test, alone or beside the tested module's`(@TempDir dir: File) {
        // A plugin app newly runs: the other rules keep a POM whose plugins change.
        val plugin = "<artifactId>app</artifactId>\n  <build><plugins><plugin><artifactId>maven-help-plugin</artifactId>" +
            "<executions><execution><phase>validate</phase><goals><goal>active-profiles</goal></goals></execution></executions>" +
            "</plugin></plugins></build>"
        listOf(false, true).forEachIndexed { index, beside ->
            val project = captured(File(dir, "case$index"))
            edit(project, "app/pom.xml", "<artifactId>app</artifactId>", plugin)
            if (beside) edit(project, "lib/pom.xml", "<artifactId>lib</artifactId>", "<artifactId>lib</artifactId>\n  <description>The library</description>")

            val output = selecting(project)

            assertEquals(all, ran(output), "beside $beside: $output")
            assertEquals("unmappable-paths", notes(project)["full-run-kind"], "beside $beside: $output")
            assertContains(output, "app/pom.xml", message = "beside $beside: $output")
        }
    }

    @Test
    fun `an edit under mvn keeps forcing`(@TempDir dir: File) {
        val project = captured(dir, ".mvn/jvm.config" to "-Xmx512m\n")
        write(project, ".mvn/jvm.config", "-Xmx600m\n")

        val output = selecting(project)

        assertEquals(all, ran(output), output)
        assertEquals("unmappable-paths", notes(project)["full-run-kind"], output)
    }

    @Test
    fun `a secret in a plugin's configuration is a component of its own, whichever way it is named`(@TempDir dir: File) {
        val lib = "<artifactId>lib</artifactId>"
        // Maven hands a mojo only the parameters it has, so in a list of texts the resources mojo takes;
        // each shape names the secret its own way.
        val shapes = "<nonFilteredFileExtensions><password>hunter2</password><extension name=\"db.password\">hunter2</extension>" +
            "<extension>run --token=hunter2 -q</extension><url>\${lib.password}</url></nonFilteredFileExtensions>"
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)
        edit(
            project, "lib/pom.xml", lib, "$lib\n  <properties><lib.password>hunter2</lib.password></properties>\n" +
                "  <build><plugins><plugin><artifactId>maven-resources-plugin</artifactId><configuration>$shapes</configuration></plugin></plugins></build>",
        )
        File(project, ".gitignore").writeText("target/\n")
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "demo")
        val key = mapOf("YORIWAKE_FINGERPRINT_KEY" to "0123456789abcdef0123456789abcdef")
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", environment = key).succeeded()

        val blocks = File(project, ".yoriwake/yoriwake").walk().single { it.name == "test-inputs-blocks.tsv" }.readLines()
            .filter { "secret:mojo:" in it && "testResources@default-testResources/" in it }
        listOf("password", "db.password", "token", "lib.password").forEach { name ->
            assertEquals(1, blocks.count { "/$name\thmac:" in it }, "$name: $blocks")
        }

        edit(project, "lib/pom.xml", "--token=hunter2", "--token=hunter3")
        val output = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD", environment = key,
        ).succeeded().output
        assertEquals(all, ran(output), output)
        assertEquals("build-edit-inputs-changed", notes(project)["refusal-kind"], output)
    }
}
