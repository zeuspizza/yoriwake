package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `mvn io.github.zeuspizza:yoriwake-maven-plugin:<version>:trial` on a reactor whose POMs declare
 * neither yoriwake nor JaCoCo: HEAD built in a worktree with both added, each execution judged by
 * the evidence that build left, and the checkout as it was.
 */
class MavenTrialFunctionalTest {

    private val maven = FunctionalMaven.MATRIX[1]
    private val trial = "io.github.zeuspizza:yoriwake-maven-plugin:${FunctionalMaven.pluginVersion}:trial"
    private val lib = "dev.demo:lib:maven-surefire-plugin:default-test"
    private val app = "dev.demo:app:maven-surefire-plugin:default-test"

    private fun git(project: File, vararg arguments: String): String {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
        return output.trim()
    }

    private fun File.edit(transform: (String) -> String) = writeText(transform(readText()))

    private val adoption = Regex("(?s)    <plugins>\n      <!-- The one entry.*?\n    </plugins>\n")

    /** The demo's `lib` and `app` with yoriwake and JaCoCo removed, committed, `target/` ignored; [build] is the root POM's plugins. */
    private fun reactor(dir: File, build: String = "", commit: Boolean = true, change: (File) -> Unit = {}): File =
        FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
            File(project, "kotlin").deleteRecursively()
            File(project, "modp").deleteRecursively()
            File(project, "pom.xml").edit { pom ->
                pom.replace("    <module>kotlin</module>\n    <module>modp</module>\n", "").replace(adoption) { build }
            }
            File(project, ".gitignore").writeText("target/\n")
            change(project)
            if (commit) {
                git(project, "init", "-q")
                git(project, "add", "-A")
                git(project, "commit", "-q", "-m", "a reactor without yoriwake")
            }
        }

    private fun status(project: File) = git(project, "status", "--porcelain", "--untracked-files=all")

    private fun out(project: File) = File(project, "target/yoriwake-trial")

    @ParameterizedTest
    @ValueSource(strings = ["3.9.0", "3.9.16"])
    fun `the trial records every execution of HEAD and leaves the checkout as it was`(version: String, @TempDir dir: File) {
        val project = reactor(dir)
        // An uncommitted edit is left out of the trial and left alone.
        File(project, "README.md").writeText("edited\n")
        git(project, "add", "README.md")
        File(project, "README.md").writeText("edited again\n")
        val before = status(project)

        val result = FunctionalMaven.run(version, project, trial).succeeded()

        val output = result.output
        assertContains(output, "leaves out 1 uncommitted path(s)")
        assertTrue(output.indexOf("leaves out 1") < output.indexOf("replay: mvn verify"), output)
        assertContains(output, "[yoriwake] $lib: recorded")
        assertContains(output, "[yoriwake] $app: recorded")
        assertContains(output, "2 recorded, 0 declined, 0 not recorded, 0 no tests")
        assertContains(output, "TRIAL: PASS")
        assertEquals(1, output.lines().count { "First recording done" in it }, output)
        assertTrue(output.indexOf("First recording done") < output.indexOf("TRIAL: PASS"), output)
        val json = File(out(project), "trial.json").readText()
        assertContains(json, "\"host\": \"maven\"")
        assertContains(json, "\"pass\": true")
        assertTrue(File(out(project), "trial.md").isFile)
        assertEquals(before, status(project), "the trial changed the checkout")
        assertEquals("edited again\n", File(project, "README.md").readText())
        assertEquals(1, git(project, "worktree", "list").lines().count { it.isNotBlank() }, "the trial left its worktree")
        assertFalse(File(project, ".yoriwake").exists(), "the trial wrote maps into the checkout")
        assertFalse(File(project, ".mvn").exists(), "the trial wrote an extensions file into the checkout")
    }

    @Test
    fun `a failing test is counted and does not fail the trial`(@TempDir dir: File) {
        val project = reactor(dir) {
            File(it, "lib/src/main/java/dev/demo/lib/Counter.java").edit { c -> c.replace("return n * 2;", "return n * 3;") }
        }

        val result = FunctionalMaven.run(maven, project, trial)

        assertEquals(0, result.exitCode, result.output)
        assertContains(result.output, Regex("""\Q$lib\E: recorded \(\d+ tests, [1-9]\d* failed\)"""))
        assertContains(result.output, "TRIAL: PASS")
        assertContains(File(out(project), "trial.json").readText(), Regex(""""testsFailed": [1-9]"""))
    }

    @Test
    fun `a module whose tests do not compile is not recorded, and the trial fails naming Maven's error`(@TempDir dir: File) {
        val project = reactor(dir) {
            File(it, "app/src/test/java/dev/demo/app/AppTest.java").edit { t -> t.replaceFirst("{", "{ not java;") }
        }

        val result = FunctionalMaven.run(maven, project, trial)

        assertEquals(1, result.exitCode, result.output)
        assertContains(result.output, "[yoriwake] $lib: recorded")
        assertContains(result.output, "[yoriwake] $app: not-recorded not-run")
        assertContains(result.output, "trial: the build failed: ")
        assertContains(result.output, "TRIAL: FAIL (1 task(s) not recorded: $app not-run)")
    }

    @Test
    fun `a licence check that refuses the trial's own files is named with the switch that skips it`(@TempDir dir: File) {
        // Lists only what the trial adds, so its outcome is those files' alone.
        val project = reactor(
            dir,
            """
            |    <plugins>
            |      <plugin>
            |        <groupId>org.apache.rat</groupId>
            |        <artifactId>apache-rat-plugin</artifactId>
            |        <version>0.15</version>
            |        <inherited>false</inherited>
            |        <configuration><includes><include>.mvn/**</include><include>.yoriwake/**</include></includes></configuration>
            |        <executions><execution><phase>validate</phase><goals><goal>check</goal></goals></execution></executions>
            |      </plugin>
            |    </plugins>
            |""".trimMargin(),
        )

        val result = FunctionalMaven.run(maven, project, trial)

        assertEquals(1, result.exitCode, result.output)
        val line = result.output.lines().single { "trial: the build failed: " in it }
        assertContains(line, "org.apache.rat:apache-rat-plugin:0.15:check")
        assertContains(line, "refuses those the trial adds to its worktree")
        assertContains(line, "run it again with -Drat.skip=true")
        assertFalse("git ignores" in line, line)

        val skipping = FunctionalMaven.run(maven, project, trial, "-Drat.skip=true").succeeded()

        assertContains(skipping.output, "TRIAL: PASS")
    }

    @Test
    fun `JaCoCo skipped for the only execution is never recorded, and fails the trial`(@TempDir dir: File) {
        val jacoco = """
            |    <plugins>
            |      <plugin>
            |        <groupId>org.jacoco</groupId>
            |        <artifactId>jacoco-maven-plugin</artifactId>
            |        <version>0.8.12</version>
            |        <configuration><skip>true</skip></configuration>
            |        <executions><execution><goals><goal>prepare-agent</goal></goals></execution></executions>
            |      </plugin>
            |    </plugins>
            |""".trimMargin()
        val project = reactor(dir, jacoco) {
            File(it, "pom.xml").edit { pom -> pom.replace("    <module>app</module>\n", "") }
        }

        val result = FunctionalMaven.run(maven, project, trial)

        assertEquals(1, result.exitCode, result.output)
        assertFalse("$lib: recorded" in result.output, result.output)
        assertContains(result.output, Regex("""\Q$lib\E: (not-recorded no-coverage|declined \S+)"""))
        assertContains(result.output, "TRIAL: FAIL")
    }

    @Test
    fun `an execution Develocity's selection shapes is declined, and as the only one fails the trial naming it`(@TempDir dir: File) {
        val project = reactor(dir) {
            File(it, "pom.xml").edit { pom ->
                pom.replace("    <module>app</module>\n", "").replace(
                    "<plugin><artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version></plugin>",
                    "<plugin><artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version>" +
                        "<configuration><properties><predictiveSelection><enabled>true</enabled></predictiveSelection></properties></configuration></plugin>",
                )
            }
            File(it, ".mvn").mkdirs()
            File(it, ".mvn/extensions.xml").writeText(
                "<extensions><extension><groupId>com.gradle</groupId><artifactId>develocity-maven-extension</artifactId>" +
                    "<version>2.6.1</version></extension></extensions>\n",
            )
            File(it, ".mvn/develocity.xml").writeText(
                "<develocity><server><url>https://develocity.invalid</url></server>" +
                    "<buildScan><publishing><onlyIf>false</onlyIf></publishing></buildScan></develocity>\n",
            )
        }

        val result = FunctionalMaven.run(maven, project, trial, "-Ddevelocity.testing.fallbackToRegularExecutionOnMissingPrerequisites=true")

        assertEquals(1, result.exitCode, result.output)
        assertContains(result.output, "[yoriwake] $lib: declined develocity-test-selection")
        assertContains(result.output, "TRIAL: FAIL (no task recorded; declined: $lib develocity-test-selection)")
    }

    @Test
    fun `a Failsafe execution reporting to a directory the project names is recorded, never no-tests`(@TempDir dir: File) {
        val project = reactor(dir) {
            File(it, "app/pom.xml").edit { pom ->
                pom.replace(
                    "</dependencies>",
                    "</dependencies>\n  <build>\n    <plugins>\n      <plugin>\n" +
                        "        <artifactId>maven-failsafe-plugin</artifactId>\n        <version>3.5.6</version>\n" +
                        "        <configuration><reportsDirectory>\${project.build.directory}/it-reports</reportsDirectory></configuration>\n" +
                        "        <executions><execution><goals><goal>integration-test</goal><goal>verify</goal></goals></execution></executions>\n" +
                        "      </plugin>\n    </plugins>\n  </build>",
                )
            }
            File(it, "app/src/test/java/dev/demo/app/AppIT.java").writeText(
                "package dev.demo.app;\n\nimport static org.junit.jupiter.api.Assertions.assertEquals;\n\nimport org.junit.jupiter.api.Test;\n\n" +
                    "class AppIT {\n    @Test\n    void welcomes() {\n        assertEquals(\"Hello, app\", new App().welcome());\n    }\n}\n",
            )
        }

        val result = FunctionalMaven.run(maven, project, trial).succeeded()

        assertContains(result.output, "[yoriwake] dev.demo:app:maven-failsafe-plugin:default: recorded (1 tests)")
        assertContains(result.output, "3 recorded, 0 declined, 0 not recorded, 0 no tests")
        assertContains(result.output, "TRIAL: PASS")
    }

    @Test
    fun `a POM declaring another release of the plugin runs the trial's, and says so`(@TempDir dir: File) {
        val declared = adoption.find(File(FunctionalMaven.demo, "pom.xml").readText())!!.value.replace("\${yoriwake.version}", "0.9.0")
        val project = reactor(dir, declared)

        val result = FunctionalMaven.run(maven, project, trial).succeeded()

        assertContains(result.output, "the POM declares yoriwake 0.9.0; the trial's ${FunctionalMaven.pluginVersion} ran in its place")
        assertContains(result.output, "TRIAL: PASS")
    }

    @Test
    fun `a reactor below the repository's top level is built from its own place`(@TempDir dir: File) {
        val repository = File(dir, "repository").apply { mkdirs() }
        val project = reactor(dir, commit = false)
        val nested = File(repository, "build").also { check(project.renameTo(it)) }
        File(repository, ".gitignore").writeText("target/\n")
        git(repository, "init", "-q")
        git(repository, "add", "-A")
        git(repository, "commit", "-q", "-m", "a nested reactor")

        val result = FunctionalMaven.run(maven, nested, trial).succeeded()

        assertContains(result.output, "2 recorded, 0 declined, 0 not recorded, 0 no tests")
        assertEquals("", status(repository))
    }

    @Test
    fun `a test writing into the checkout by absolute path fails the trial naming the file`(@TempDir dir: File) {
        val project = reactor(dir) {
            File(it, "README.md").writeText("readme\n")
        }
        val readme = File(project, "README.md").absolutePath.replace("\\", "\\\\")
        File(project, "lib/src/test/java/dev/demo/lib/CounterTest.java").edit { t ->
            t.replaceFirst(
                Regex("""(\n\s*@Test)"""),
                "\n    @org.junit.jupiter.api.AfterAll static void touch() throws Exception {" +
                    " java.nio.file.Files.writeString(java.nio.file.Path.of(\"$readme\"), \"changed\\n\"); }\n$1",
            )
        }
        git(project, "commit", "-q", "-am", "a test that writes the readme")

        val result = FunctionalMaven.run(maven, project, trial)

        assertEquals(1, result.exitCode, result.output)
        assertContains(result.output, "TRIAL: FAIL (the checkout changed during the trial (a test writing by absolute path, or an edit made meanwhile): README.md)")
    }

    @Test
    fun `outside a git work tree, with an output that is not its own, or with tests left out, the trial is refused before any build`(@TempDir dir: File) {
        val plain = reactor(File(dir, "plain"), commit = false)
        val notGit = FunctionalMaven.run(maven, plain, trial)
        assertEquals(1, notGit.exitCode, notGit.output)
        assertContains(notGit.output, "trial refused: the trial needs a git work tree")
        assertFalse(File(out(plain), "trial-build.properties").exists(), notGit.output)

        val unignored = reactor(File(dir, "unignored")) { File(it, ".gitignore").writeText("") }
        val result = FunctionalMaven.run(maven, unignored, trial)
        assertEquals(1, result.exitCode, result.output)
        assertContains(result.output, "-Dyoriwake.trial.output")
        assertFalse(File(out(unignored), "trial-build.properties").exists(), result.output)

        // The trial deletes under its output, so an output holding the repository, or another's files, is refused.
        val project = reactor(File(dir, "kept"))
        val holding = FunctionalMaven.run(maven, project, trial, "-Dyoriwake.trial.output=${dir.path}")
        assertEquals(1, holding.exitCode, holding.output)
        assertContains(holding.output, "holds the repository")
        assertTrue(File(project, ".git").isDirectory, holding.output)
        val foreign = File(dir, "foreign").apply { mkdirs(); File(this, "cache").mkdirs() }
        val occupied = FunctionalMaven.run(maven, project, trial, "-Dyoriwake.trial.output=${foreign.path}")
        assertContains(occupied.output, "already holds files no trial wrote")
        assertTrue(File(foreign, "cache").isDirectory, occupied.output)
        val narrowed = FunctionalMaven.run(maven, project, trial, "-Dtest=CounterTest")
        assertEquals(1, narrowed.exitCode, narrowed.output)
        assertContains(narrowed.output, "-Dtest would leave tests out")
    }

    @Test
    fun `a pre-release Maven not allowed is refused before any build`(@TempDir dir: File) {
        val project = reactor(dir)

        val result = FunctionalMaven.runPlain(FunctionalMaven.PRE_RELEASE, project, trial)

        assertEquals(1, result.exitCode, result.output)
        assertContains(result.output, "maven-version: Maven ${FunctionalMaven.PRE_RELEASE} is not a release")
        assertFalse(File(out(project), "trial-build.properties").exists(), result.output)
    }

    @Test
    fun `asked to keep it, the trial keeps its worktree and says where`(@TempDir dir: File) {
        val project = reactor(dir)

        val result = FunctionalMaven.run(maven, project, trial, "-Dyoriwake.trial.keep").succeeded()

        val kept = File(out(project), "worktree")
        assertContains(result.output, "the worktree is kept at")
        assertTrue(kept.isDirectory, result.output)
        assertContains(result.output, "TRIAL: PASS")
    }
}
