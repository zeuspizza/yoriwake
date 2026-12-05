package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A selecting run on Maven (`-Dyoriwake.select`) runs what a change reaches, and refuses where Gradle refuses. */
class SelectionFunctionalTest {

    private val maven = FunctionalMaven.MATRIX[1]

    private fun File.edit(transform: (String) -> String) = writeText(transform(readText()))

    private fun git(project: File, vararg arguments: String): String {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
        return output.trim()
    }

    /** The demo, committed as a Maven project is, with its build output ignored. */
    private fun committed(dir: File): File = FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
        File(project, ".gitignore").writeText("target/\n")
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "demo")
    }

    /** The demo, committed and captured, so a selecting run has a dated map to select from. */
    private fun captured(dir: File): File = committed(dir).also { project ->
        FunctionalMaven.run(maven, project, "verify").succeeded()
    }

    private fun editCounter(project: File) {
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { it.replace("n * 2", "n + n") }
        git(project, "commit", "-q", "-am", "an edit")
    }

    @Test
    fun `a change to one class runs the tests that reach it`(@TempDir dir: File) {
        val project = captured(dir)
        // Greeter, which only the second test class loads: a class loaded earlier in the shared test
        // JVM would keep every test that ran after it.
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        git(project, "commit", "-q", "-am", "an edit")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        val selecting = output.substringAfter("[yoriwake] lib surefire:test (default-test) selecting against ", "")
        assertContains(selecting, "in dev.demo.lib.GreeterTest")
        assertFalse("in dev.demo.lib.CounterTest" in selecting, output)
    }

    @Test
    fun `a change inside a local class runs the tests that ran it, named by its binary name`(@TempDir dir: File) {
        val project = committed(dir)
        val greeter = File(project, "lib/src/main/java/dev/demo/lib/Greeter.java")
        greeter.writeText(
            """
            package dev.demo.lib;

            public class Greeter {
                public String greet(String name) {
                    class Salutation {
                        String of(String who) { return "Hello, " + who; }
                    }
                    return new Salutation().of(name);
                }
            }
            """.trimIndent() + "\n",
        )
        git(project, "commit", "-q", "-am", "a local class")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        greeter.edit { it.replace("\"Hello, \" + who", "\"Hello,\" + \" \" + who") }
        git(project, "commit", "-q", "-am", "an edit")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        val selecting = output.substringAfter("[yoriwake] lib surefire:test (default-test) selecting against ", "")
        assertContains(selecting, "in dev.demo.lib.GreeterTest")
        assertFalse("in dev.demo.lib.CounterTest" in selecting, output)
    }

    @Test
    fun `an observing run runs every test and reports what selection would have done`(@TempDir dir: File) {
        val project = captured(dir)
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        git(project, "commit", "-q", "-am", "an edit")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.observe", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertContains(output, "Tests run: 2, Failures: 0")
        assertContains(output, "[yoriwake] lib surefire:test (default-test) observed: selection would have narrowed; no test failed; 0 would-be misses; 1 tests would have been skipped")
        val map = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }
        assertTrue(File(map, "observation.json").isFile, "no observation.json in $map")
    }

    /**
     * The demo with commons-lang3 on `lib`'s test classpath at `${lang3.version}`, 3.17.0 unless set,
     * the property left out of the environment comparison; captured.
     */
    private fun capturedWithLang3(dir: File): File = committed(dir).also { project ->
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId>\n  <properties><lang3.version>3.17.0</lang3.version></properties>\n" +
                    "  <dependencies><dependency><groupId>org.apache.commons</groupId><artifactId>commons-lang3</artifactId>" +
                    "<version>${'$'}{lang3.version}</version><scope>test</scope></dependency></dependencies>",
            )
        }
        git(project, "commit", "-q", "-am", "commons-lang3")
        // Surefire hands the test JVM the property too; left out, so the classpath answers.
        configured(project, "<systemPropertyIgnore><property>lang3.version</property></systemPropertyIgnore>")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        git(project, "commit", "-q", "-am", "an edit")
    }

    @Test
    fun `a dependency a version property resolves to another version runs every test`(@TempDir dir: File) {
        val project = capturedWithLang3(dir)

        val output = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", "-Dlang3.version=3.16.0",
        ).succeeded().output

        assertContains(output, "dependencies on this task's classpath changed since the map was captured")
        assertContains(output, "commons-lang3")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `an unchanged classpath selects as before`(@TempDir dir: File) {
        val project = capturedWithLang3(dir)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        val selecting = output.substringAfter("[yoriwake] lib surefire:test (default-test) selecting against ", "")
        assertContains(selecting, "in dev.demo.lib.GreeterTest")
        assertFalse("in dev.demo.lib.CounterTest" in selecting, output)
        assertFalse("dependencies on this task's classpath changed" in output, output)
    }

    /** A one-class library at [version], [value] its answer, installed into the shared local repository. */
    private fun installLibrary(dir: File, groupId: String, version: String, value: Int) {
        val library = File(dir, "library").apply { deleteRecursively() }
        File(library, "src/main/java/dev/library/Answer.java").apply { parentFile.mkdirs() }
            .writeText("package dev.library;\npublic class Answer { public static int value() { return $value; } }\n")
        File(library, "pom.xml").writeText(
            """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>$groupId</groupId>
              <artifactId>answer</artifactId>
              <version>$version</version>
              <properties><maven.compiler.release>17</maven.compiler.release></properties>
              <build><pluginManagement><plugins>
                <plugin><artifactId>maven-resources-plugin</artifactId><version>3.3.1</version></plugin>
                <plugin><artifactId>maven-compiler-plugin</artifactId><version>3.13.0</version></plugin>
                <plugin><artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version></plugin>
                <plugin><artifactId>maven-jar-plugin</artifactId><version>3.4.2</version></plugin>
                <plugin><artifactId>maven-install-plugin</artifactId><version>3.1.3</version></plugin>
              </plugins></pluginManagement></build>
            </project>
            """.trimIndent(),
        )
        FunctionalMaven.run(maven, library, "install").succeeded()
    }

    @Test
    fun `a SNAPSHOT dependency replaced in the repository runs every test`(@TempDir dir: File) {
        // Coordinates of this test's own, so no other test resolves the library it replaces.
        val groupId = "dev.replaced${System.nanoTime()}"
        try {
            installLibrary(dir, groupId, "1.0-SNAPSHOT", 1)
            val project = committed(File(dir, "project"))
            File(project, "lib/pom.xml").edit {
                it.replace(
                    "<artifactId>lib</artifactId>",
                    "<artifactId>lib</artifactId>\n  <dependencies><dependency><groupId>$groupId</groupId><artifactId>answer</artifactId>" +
                        "<version>1.0-SNAPSHOT</version><scope>test</scope></dependency></dependencies>",
                )
            }
            git(project, "commit", "-q", "-am", "a SNAPSHOT dependency")
            FunctionalMaven.run(maven, project, "verify").succeeded()
            editGreeter(project)
            installLibrary(dir, groupId, "1.0-SNAPSHOT", 2)

            val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
                .succeeded().output

            assertContains(output, "dependencies on this task's classpath changed since the map was captured")
            assertContains(output, "answer-1.0-SNAPSHOT.jar")
            assertContains(output, "Tests run: 2, Failures: 0")
        } finally {
            File(FunctionalMaven.localRepo, groupId.replace('.', '/')).deleteRecursively()
        }
    }

    /**
     * The demo with release 1.0 of a library of [groupId]'s on `lib`'s test classpath, captured, then
     * a Greeter edit committed and a selecting run that narrows and leaves its record.
     */
    private fun selectedWithRelease(dir: File, groupId: String): File {
        installLibrary(dir, groupId, "1.0", 1)
        return committed(File(dir, "project")).also { project ->
            File(project, "lib/pom.xml").edit {
                it.replace(
                    "<artifactId>lib</artifactId>",
                    "<artifactId>lib</artifactId>\n  <dependencies><dependency><groupId>$groupId</groupId><artifactId>answer</artifactId>" +
                        "<version>1.0</version><scope>test</scope></dependency></dependencies>",
                )
            }
            git(project, "commit", "-q", "-am", "a released dependency")
            FunctionalMaven.run(maven, project, "verify").succeeded()
            editGreeter(project)
            val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
                .succeeded().output
            assertFalse("in dev.demo.lib.CounterTest" in output, output)
        }
    }

    @Test
    fun `a release installed again at its version makes a complement run every test`(@TempDir dir: File) {
        val groupId = "dev.reinstalled${System.nanoTime()}"
        try {
            val project = selectedWithRelease(dir, groupId)
            installLibrary(dir, groupId, "1.0", 2)

            val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement").succeeded().output

            assertContains(output, "differs from this run in the test runtime classpath")
            assertContains(output, "Tests run: 2, Failures: 0")
        } finally {
            File(FunctionalMaven.localRepo, groupId.replace('.', '/')).deleteRecursively()
        }
    }

    @Test
    fun `a release copied over in the local repository, its tracking file untouched, makes a complement run every test`(@TempDir dir: File) {
        val groupId = "dev.copied${System.nanoTime()}"
        val other = "dev.other${System.nanoTime()}"
        try {
            val project = selectedWithRelease(dir, groupId)
            val jar = File(FunctionalMaven.localRepo, "${groupId.replace('.', '/')}/answer/1.0/answer-1.0.jar")
            val tracking = File(jar.parentFile, "_remote.repositories")
            val tracked = tracking.takeIf(File::isFile)?.readText()
            installLibrary(dir, other, "1.0", 2)
            File(FunctionalMaven.localRepo, "${other.replace('.', '/')}/answer/1.0/answer-1.0.jar").copyTo(jar, overwrite = true)

            val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement").succeeded().output

            assertEquals(tracked, tracking.takeIf(File::isFile)?.readText())
            assertContains(output, "differs from this run in the test runtime classpath")
            assertContains(output, "Tests run: 2, Failures: 0")
        } finally {
            File(FunctionalMaven.localRepo, groupId.replace('.', '/')).deleteRecursively()
            File(FunctionalMaven.localRepo, other.replace('.', '/')).deleteRecursively()
        }
    }

    @Test
    fun `a selecting run on a tree that is not clean leaves no record, so a complement runs every test`(@TempDir dir: File) {
        val project = captured(dir)
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD").succeeded()
        git(project, "commit", "-q", "-am", "an edit")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement").succeeded().output

        assertContains(output, "no selection.tsv for lib surefire:test (default-test)")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `a change committed after the capture runs its tests though the base is newer`(@TempDir dir: File) {
        val project = captured(dir)
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD")
            .succeeded().output

        val selecting = output.substringAfter("[yoriwake] lib surefire:test (default-test) selecting against ", "")
        assertContains(selecting, "in dev.demo.lib.GreeterTest")
        assertFalse("in dev.demo.lib.CounterTest" in selecting, output)
    }

    @Test
    fun `a default base read before HEAD moved still selects in a later execution`(@TempDir dir: File) {
        // `app`, before it compiles, fast-forwards the checkout to the branch `later`: nothing while
        // that branch is where HEAD is, as at the capture.
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
            File(project, "app/pom.xml").edit {
                it.replace(
                    "</dependencies>",
                    "</dependencies>\n  <build><plugins><plugin>\n" +
                        "    <groupId>org.codehaus.mojo</groupId><artifactId>exec-maven-plugin</artifactId><version>3.5.0</version>\n" +
                        "    <executions><execution><id>move-head</id><phase>initialize</phase><goals><goal>exec</goal></goals>\n" +
                        "      <configuration><executable>git</executable><workingDirectory>\${project.basedir}</workingDirectory>\n" +
                        "        <arguments><argument>merge</argument><argument>--ff-only</argument><argument>later</argument></arguments>\n" +
                        "      </configuration></execution></executions>\n" +
                        "  </plugin></plugins></build>",
                )
            }
            File(project, ".gitignore").writeText("target/\n")
            git(project, "init", "-q")
            git(project, "add", ".")
            git(project, "commit", "-q", "-m", "demo")
            git(project, "branch", "-M", "main")
            git(project, "branch", "later")
        }
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib,app").succeeded()
        git(project, "checkout", "-q", "-b", "feature")
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        git(project, "commit", "-q", "-am", "an edit")
        val feature = git(project, "rev-parse", "HEAD")
        git(project, "checkout", "-q", "-B", "later")
        File(project, "app/src/main/java/dev/demo/app/App.java").edit { it.replace("greet(\"app\")", "greet(\"a\" + \"pp\")") }
        git(project, "commit", "-q", "-am", "an edit made while the build runs")
        git(project, "checkout", "-q", "feature")

        // No base named: `lib`'s execution reads the default one, the merge base with `main`, with
        // HEAD still at the Greeter edit; `app`'s reuses it after HEAD moved.
        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib,app", "-Dyoriwake.select").succeeded().output

        assertEquals(feature, git(project, "rev-parse", "HEAD~1"), output)
        val lib = selectingLine(output, "lib")
        val app = selectingLine(output, "app")
        assertContains(lib, "(merge base with main): 1 changed classes")
        // The same base, and the change set asked again: the edit HEAD moved to is in it.
        assertEquals(lib.substringBefore(": "), app.substringBefore(": "), output)
        assertContains(app, "(merge base with main): 2 changed classes")
        assertContains(output, "Running dev.demo.lib.GreeterTest")
        assertFalse("Running dev.demo.lib.CounterTest" in output, output)
        assertContains(output, "Running dev.demo.app.AppTest")
    }

    @Test
    fun `a selecting run that stops after a failure leaves no record, so a complement runs every test`(@TempDir dir: File) {
        // Left out of the environment comparison, so the selecting run narrows rather than running everything.
        val project = committed(dir).also {
            configured(it, "<systemPropertyIgnore><property>surefire.skipAfterFailureCount</property></systemPropertyIgnore>")
            FunctionalMaven.run(maven, it, "verify").succeeded()
        }
        editGreeter(project)
        val stopAfter = "-Dsurefire.skipAfterFailureCount=1"
        val selecting = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", stopAfter)
            .succeeded().output
        val selected = selecting.substringAfter("[yoriwake] lib surefire:test (default-test) selecting against ", "")
        assertContains(selected, "in dev.demo.lib.GreeterTest")
        assertFalse("in dev.demo.lib.CounterTest" in selected, selecting)

        // The same property, so the stamps agree and only the missing record can refuse.
        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement", stopAfter).succeeded().output

        assertContains(output, "no selection.tsv for lib surefire:test (default-test) in this build's map directory")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `a module whose every test is left out passes under failIfNoTests`(@TempDir dir: File) {
        // The same properties on every run: the test JVM's environment and the complement's stamp both compare them.
        val arguments = arrayOf("verify", "-pl", "lib,app", "-DfailIfNoTests=true")
        val project = committed(dir).also { FunctionalMaven.run(maven, it, *arguments).succeeded() }
        editGreeter(project)
        assertContains(
            FunctionalMaven.run(maven, project, *arguments, "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1").succeeded().output,
            "in dev.demo.app.AppTest",
        )

        // app's one test ran in the selecting run, so the complement leaves out every test app has.
        val output = FunctionalMaven.run(maven, project, *arguments, "-Dyoriwake.complement").succeeded().output

        assertContains(output, "in dev.demo.lib.CounterTest")
        assertFalse("in dev.demo.app.AppTest" in output, output)
    }

    /** The plugin's `<configuration>` in the root POM, given [xml]; committed. */
    private fun configured(project: File, xml: String) {
        File(project, "pom.xml").edit {
            it.replace("<extensions>true</extensions>\n      </plugin>", "<extensions>true</extensions>\n        <configuration>$xml</configuration>\n      </plugin>")
        }
        git(project, "commit", "-q", "-am", "configure yoriwake")
    }

    @Test
    fun `on a branch fullRunBranches lists a selecting run runs everything and records the map`(@TempDir dir: File) {
        val project = captured(dir)
        git(project, "branch", "-M", "main")
        configured(project, "<fullRunBranches><branch>main</branch></fullRunBranches>")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertContains(output, "on branch main, and fullRunBranches lists `main`, so selection is declined")
        // Maven's flag, as the run was asked with: `-P` selects a Maven profile.
        assertContains(output, "every test runs as on a run without -Dyoriwake.select.")
        assertFalse("-Pyoriwake" in output, output)
        assertContains(output, "Tests run: 2, Failures: 0")
        assertContains(output, "[yoriwake] lib surefire:test (default-test) map updated: ")
    }

    @Test
    fun `more changed paths than largeChangeThreshold run everything`(@TempDir dir: File) {
        val project = captured(dir)
        configured(project, "<largeChangeThreshold>1</largeChangeThreshold>")
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { it.replace("n * 2", "n + n") }
        git(project, "commit", "-q", "-am", "two edits")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertContains(output, "Analysing a change this size costs more than it saves")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `a largeChangeThreshold below one fails the build`(@TempDir dir: File) {
        val project = committed(dir)
        configured(project, "<largeChangeThreshold>0</largeChangeThreshold>")

        val result = FunctionalMaven.run(maven, project, "verify", "-pl", "lib")

        assertContains(result.output, "largeChangeThreshold is 0; it counts changed paths, so it must be 1 or more")
        assertTrue(result.exitCode != 0, result.output)
    }

    @Test
    fun `a selecting run against a reactor module from a repository runs every test`(@TempDir dir: File) {
        val project = captured(dir)
        FunctionalMaven.run(maven, project, "install", "-pl", ":demo-maven,:lib", "-DskipTests").succeeded()

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "app", "-Dyoriwake.select", "-Dyoriwake.base=HEAD")
            .succeeded().output

        assertContains(output, "[yoriwake] app surefire:test (default-test) declined, reactor-module-from-repository: lib")
        assertFalse("app surefire:test (default-test) selecting against" in output, output)
    }

    /** The selecting line of [module]'s Surefire execution, up to its end. */
    private fun selectingLine(output: String, module: String): String =
        output.substringAfter("[yoriwake] $module surefire:test (default-test) selecting against ", "").substringBefore("\n")

    @Test
    fun `a change in a module this execution cannot see selects nothing`(@TempDir dir: File) {
        val project = captured(dir)
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        // Neither depends on lib, and their classes hold `java`, `dev` and `demo`: single names of
        // the changed path, never a path to it.
        listOf("kotlin", "modp").forEach { module ->
            assertContains(selectingLine(output, module), "1 in modules that are not on this task's classpath", message = output)
        }
        assertFalse("Running dev.demo.kt.AreaTest" in output, output)
        assertFalse("Running dev.demo.modp.ModTest" in output, output)
        assertContains(output, "Running dev.demo.lib.GreeterTest")
        assertFalse("Running dev.demo.lib.CounterTest" in output, output)
    }

    @Test
    fun `a change in a module this execution does depend on still selects its tests`(@TempDir dir: File) {
        val project = captured(dir)
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib,app", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertFalse("not on this task's classpath" in selectingLine(output, "app"), output)
        assertContains(output, "Running dev.demo.app.AppTest")
    }

    @Test
    fun `a changed test class of a module this execution depends on is no change when no classpath entry carries it`(@TempDir dir: File) {
        val project = captured(dir)
        File(project, "lib/src/test/java/dev/demo/lib/CounterTest.java").edit { it.replace("assertEquals(4, new Counter().twice(2))", "assertEquals(6, new Counter().twice(3))") }
        git(project, "commit", "-q", "-am", "a test edit")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib,app", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertContains(selectingLine(output, "app"), "1 compiled to classes no entry of this task's classpath carries", message = output)
        assertFalse("Running dev.demo.app.AppTest" in output, output)
        assertContains(output, "Running dev.demo.lib.CounterTest")
    }

    @Test
    fun `a changed test class a test-jar puts on the classpath is still judged`(@TempDir dir: File) {
        val project = committed(dir)
        intoPom(
            project, "lib",
            "<build><plugins><plugin><artifactId>maven-jar-plugin</artifactId>" +
                "<executions><execution><goals><goal>test-jar</goal></goals></execution></executions></plugin></plugins></build>",
        )
        File(project, "app/pom.xml").edit {
            it.replace(
                "</dependencies>",
                "<dependency><groupId>dev.demo</groupId><artifactId>lib</artifactId><version>1.0</version>" +
                    "<type>test-jar</type><scope>test</scope></dependency>\n  </dependencies>",
            )
        }
        git(project, "commit", "-q", "-am", "app tests against lib's test-jar")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        File(project, "lib/src/test/java/dev/demo/lib/CounterTest.java").edit { it.replace("assertEquals(4, new Counter().twice(2))", "assertEquals(6, new Counter().twice(3))") }
        git(project, "commit", "-q", "-am", "a test edit")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib,app", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        // Judged by coverage and absence as before, whatever that decides.
        assertFalse("no entry of this task's classpath carries" in selectingLine(output, "app"), output)
    }

    /** Writes [text] at [path] under [project], with the directories it needs. */
    private fun write(project: File, path: String, text: String) =
        File(project, path).apply { parentFile.mkdirs() }.writeText(text)

    /** Puts [xml] into [module]'s POM, after its artifactId. */
    private fun intoPom(project: File, module: String, xml: String) = File(project, "$module/pom.xml").edit {
        it.replace("<artifactId>$module</artifactId>", "<artifactId>$module</artifactId>\n  $xml")
    }

    /** [module] alone, selecting against HEAD, so every edit in the working tree is the change. */
    private fun selectingAgainstHead(project: File, module: String): String =
        FunctionalMaven.run(maven, project, "verify", "-pl", module, "-Dyoriwake.select", "-Dyoriwake.base=HEAD")
            .succeeded().output

    @Test
    fun `a changed constant in one module selects the test of the class in another that copied it`(@TempDir dir: File) {
        val project = committed(dir)
        val limits = File(project, "lib/src/main/java/dev/demo/lib/Limits.java")
        limits.writeText(
            """
            package dev.demo.lib;
            public class Limits {
                public static final int MAX = 10;
                public int max() { return MAX; }
            }
            """.trimIndent()
        )
        // javac copies MAX into Gate, which then names Limits nowhere.
        File(project, "app/src/main/java/dev/demo/app/Gate.java").writeText(
            """
            package dev.demo.app;
            public class Gate {
                public String classify(int n) { return n == dev.demo.lib.Limits.MAX ? "max" : "other"; }
            }
            """.trimIndent()
        )
        fun appTest(name: String, body: String) = File(project, "app/src/test/java/dev/demo/app/$name.java").writeText(
            """
            package dev.demo.app;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            import org.junit.jupiter.api.Test;
            class $name { @Test void passes() { $body } }
            """.trimIndent()
        )
        appTest("GateTest", "assertTrue(new Gate().classify(3).length() > 0);")
        appTest("LimitsTest", "assertTrue(new dev.demo.lib.Limits().max() > 0);")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a constant and the class that copies it")
        // By name AppTest runs first, before the shared test JVM loads Gate or Limits.
        val byName = "-Dsurefire.runOrder=alphabetical"
        FunctionalMaven.run(maven, project, "verify", byName).succeeded()
        limits.edit { it.replace("MAX = 10", "MAX = 11") }
        git(project, "commit", "-q", "-am", "the constant moves")

        val output = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib,app", byName, "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1",
        ).succeeded().output

        assertFalse("declares a compile-time constant" in output, output)
        assertTrue(
            output.lines().any { "changed with no source change behind them" in it && "dev.demo.app.Gate" in it },
            "Gate was not recompiled with the new value, or the comparison did not name it:\n$output",
        )
        assertContains(output, "Running dev.demo.app.GateTest")
        assertContains(output, "Running dev.demo.app.LimitsTest")
        assertFalse("Running dev.demo.app.AppTest" in output, output)
    }

    @Test
    fun `a changed annotation selects the test that reads it and leaves an unrelated test out`(@TempDir dir: File) {
        val project = committed(dir)
        fun app(root: String, name: String, body: String) =
            File(project, "app/src/$root/java/dev/demo/app/$name.java").also { it.writeText(body.trimIndent()) }
        app(
            "main", "Mode",
            """
            package dev.demo.app;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            public @interface Mode { String value(); }
            """,
        )
        val gate = app(
            "main", "Gate",
            """
            package dev.demo.app;
            @Mode("a")
            public class Gate { public int one() { return 1; } }
            """,
        )
        fun appTest(name: String, body: String) = app(
            "test", name,
            """
            package dev.demo.app;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            import org.junit.jupiter.api.Test;
            class $name { @Test void passes() { $body } }
            """,
        )
        // Stands in for a framework's scan: it reads Gate's annotation and runs no line of it.
        appTest("BScanTest", "assertTrue(Gate.class.getAnnotation(Mode.class).value().length() > 0);")
        appTest("GateTest", "assertTrue(new Gate().one() > 0);")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "an annotated class and a test that reads the annotation")
        // By name AppTest runs first, before the shared test JVM loads Gate, and BScanTest is the
        // test that loads it.
        val byName = "-Dsurefire.runOrder=alphabetical"
        FunctionalMaven.run(maven, project, "verify", byName).succeeded()
        gate.edit { it.replace("@Mode(\"a\")", "@Mode(\"b\")") }
        git(project, "commit", "-q", "-am", "the annotation's value moves")

        val output = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib,app", byName, "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1",
        ).succeeded().output

        assertFalse("carries annotations" in output, output)
        assertContains(output, "Running dev.demo.app.BScanTest")
        assertContains(output, "Running dev.demo.app.GateTest")
        assertFalse("Running dev.demo.app.AppTest" in output, output)
    }

    /**
     * kotlin does not reach lib: a comment and a dependency version in lib's POM, then a resource of
     * lib, are no change for it. A file of lib outside `src` that no default leaves out keeps forcing.
     */
    @Test
    fun `a module's pom or resource edit selects nothing for executions off its classpath`(@TempDir dir: File) {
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
        val pom = selectingAgainstHead(project, "kotlin")

        assertContains(selectingLine(pom, "kotlin"), "0 paths coverage cannot see, 1 in modules that are not on this task's classpath", message = pom)
        assertContains(pom, "are no change: lib/pom.xml")
        assertFalse("Running dev.demo.kt.AreaTest" in pom, pom)

        val explained = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:explain", "-pl", "kotlin", "-Dyoriwake.base=HEAD")
            .succeeded().output
        val map = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-kotlin-") }
        assertContains(File(map, "explain.json").readText(), "\"offClasspath\": 1,", message = explained)

        write(project, "lib/src/main/resources/x.json", "{}\n")
        val resource = selectingAgainstHead(project, "kotlin")

        assertContains(resource, "are no change: lib/pom.xml, lib/src/main/resources/x.json")
        assertFalse("Running dev.demo.kt.AreaTest" in resource, resource)

        write(project, "lib/notes.txt", "lib\n")
        val readme = selectingAgainstHead(project, "kotlin")

        assertContains(selectingLine(readme, "kotlin"), "1 paths coverage cannot see", message = readme)
        assertContains(readme, "Running dev.demo.kt.AreaTest")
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
    fun `a sibling's file the build reads as a resource filter still forces`(@TempDir dir: File) {
        val project = committed(dir)
        intoPom(
            project, "modp",
            "<build><filters><filter>../lib/src/main/filters/values.properties</filter></filters>" +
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
    private fun assertLibDirKeepsEdits(project: File, vararg select: String) {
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

    @Test
    fun `a scheduled full run falls due after fullRunEveryBuilds builds`(@TempDir dir: File) {
        val project = committed(dir)
        configured(project, "<fullRunEveryBuilds>2</fullRunEveryBuilds>")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        git(project, "commit", "-q", "-am", "an edit")
        val select = arrayOf("verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")

        val first = FunctionalMaven.run(maven, project, *select).succeeded().output
        val second = FunctionalMaven.run(maven, project, *select).succeeded().output

        assertContains(first, "[yoriwake] lib surefire:test (default-test) selecting against ")
        assertContains(second, "2 builds since the last full run")
        assertContains(second, "Tests run: 2, Failures: 0")
    }

    /** A capture, a Greeter edit committed, and a selecting run that narrows and leaves its record. */
    private fun selectedOnce(dir: File): File = captured(dir).also { project ->
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        git(project, "commit", "-q", "-am", "an edit")
        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output
        assertContains(output, "in dev.demo.lib.GreeterTest")
    }

    @Test
    fun `a complement run runs what the selecting run left out`(@TempDir dir: File) {
        val project = selectedOnce(dir)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement").succeeded().output

        assertContains(output, "leaving out the 1 tests the selecting run at ")
        assertContains(output, "in dev.demo.lib.CounterTest")
        assertFalse("in dev.demo.lib.GreeterTest" in output.substringAfter("leaving out the "), output)
    }

    @Test
    fun `a complement run with another user property runs everything and names the configuration`(@TempDir dir: File) {
        val project = selectedOnce(dir)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement", "-Ddemo.flag=on")
            .succeeded().output

        assertContains(output, "differs from this run in")
        assertContains(output, "configuration")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `a complement run with another value in the systemPropertiesFile runs everything`(@TempDir dir: File) {
        // Beside the checkout, so no change to the tree says it changed.
        val project = committed(dir)
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId><build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                    "<configuration><systemPropertiesFile>../../local.properties</systemPropertiesFile></configuration>" +
                    "</plugin></plugins></build>",
            )
        }
        git(project, "commit", "-q", "-am", "a properties file")
        File(dir, "local.properties").writeText("mode=fast\n")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        editGreeter(project)
        val selected = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output
        assertContains(selected, "in dev.demo.lib.GreeterTest")
        File(dir, "local.properties").writeText("mode=slow\n")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement").succeeded().output

        assertContains(output, "differs from this run in")
        assertContains(output, "configuration")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    /**
     * As [selectedOnce], with lib's Surefire setting the system property `mode` and every run so far
     * passing `-Dmode=fast`: the test JVM gets the command line's value, not the POM's.
     */
    private fun selectedOnceUnderModeFast(dir: File): File = committed(dir).also { project ->
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId><build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                    "<configuration><systemPropertyVariables><mode>pom</mode></systemPropertyVariables></configuration>" +
                    "</plugin></plugins></build>",
            )
        }
        git(project, "commit", "-q", "-am", "a system property")
        FunctionalMaven.run(maven, project, "verify", "-Dmode=fast").succeeded()
        editGreeter(project)
        val selected = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", "-Dmode=fast")
            .succeeded().output
        assertContains(selected, "in dev.demo.lib.GreeterTest")
    }

    @Test
    fun `a complement run with another user property a systemPropertyVariables entry names runs everything`(@TempDir dir: File) {
        val project = selectedOnceUnderModeFast(dir)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement", "-Dmode=slow")
            .succeeded().output

        assertContains(output, "differs from this run in")
        assertContains(output, "configuration")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `a complement run with the same user property a systemPropertyVariables entry names narrows`(@TempDir dir: File) {
        val project = selectedOnceUnderModeFast(dir)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement", "-Dmode=fast")
            .succeeded().output

        assertContains(output, "leaving out the 1 tests the selecting run at ")
    }

    @Test
    fun `with a trusted-map list a complement reading this build's own record runs everything`(@TempDir dir: File) {
        val project = selectedOnce(dir)
        File(project, "trusted.txt").writeText("")

        val output = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement", "-Dyoriwake.trustedMaps=trusted.txt",
        ).succeeded().output

        assertContains(output, "is not one the trusted-map list vouches for")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `tests named with -Dtest all run in a selecting run`(@TempDir dir: File) {
        val project = captured(dir)
        editGreeter(project)

        val output = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1",
            "-Dtest=CounterTest,GreeterTest",
        ).succeeded().output

        assertContains(output, "tests were named with -Dtest=CounterTest,GreeterTest")
        assertContains(output, "in dev.demo.lib.CounterTest")
        assertContains(output, "in dev.demo.lib.GreeterTest")
    }

    @Test
    fun `two run kinds asked together fail the build before any test runs`(@TempDir dir: File) {
        val project = captured(dir)

        val result = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.observe")

        assertContains(result.output, "-Dyoriwake.select and -Dyoriwake.observe were set together")
        assertFalse("Tests run:" in result.output, result.output)
        assertTrue(result.exitCode != 0, result.output)
    }

    @Test
    fun `a complement run with no selecting run before it runs everything`(@TempDir dir: File) {
        val project = captured(dir)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement").succeeded().output

        assertContains(output, "no selection.tsv for lib surefire:test (default-test) in this build's map directory")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `an empty change set runs every test`(@TempDir dir: File) {
        val project = captured(dir)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD")
            .succeeded().output

        assertContains(output, "[yoriwake] running everything: the change set is empty")
        assertContains(output, "pass -Dyoriwake.base=<ref> to select against a specific base")
        assertFalse("-Pyoriwake" in output, output)
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `with no map a selecting run runs everything and records it`(@TempDir dir: File) {
        val project = committed(dir)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD")
            .succeeded().output

        assertContains(output, "Tests run: 2, Failures: 0")
        assertContains(output, "[yoriwake] lib surefire:test (default-test) map updated: ")
    }

    @Test
    fun `a full run asked for on the command line runs everything and records the map`(@TempDir dir: File) {
        val project = captured(dir)
        editCounter(project)

        val output = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.fullRun", "-Dyoriwake.base=HEAD~1",
        ).succeeded().output

        assertContains(output, "a full run was requested with -Dyoriwake.fullRun, so selection is declined")
        assertContains(output, "Tests run: 2, Failures: 0")
        assertContains(output, "[yoriwake] lib surefire:test (default-test) map updated: ")
    }

    @Test
    fun `a map captured at a commit git cannot relate refuses and captures`(@TempDir dir: File) {
        val project = captured(dir)
        File(project, ".yoriwake/yoriwake").listFiles().orEmpty()
            .filter { it.name.startsWith("dev.demo-lib-") }
            .forEach { File(it, "capture-commit").writeText("0123456789abcdef0123456789abcdef01234567\n") }

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD")
            .succeeded().output

        assertContains(output, "captured at a commit git cannot relate to")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    /** `lib`'s decision record, each test's verdict and reason by the row's test id; observing rows unprefixed. */
    private fun libDecisions(project: File): Map<String, List<String>> {
        val map = File(project, ".yoriwake/yoriwake").listFiles().orEmpty()
            .single { it.name.startsWith("dev.demo-lib-maven-surefire-plugin-default-test-") }
        return File(map, "decisions.tsv").readLines()
            .map { it.removePrefix("#?") }
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { it.split("\t") }
            .associate { it[0] to listOf(it[1], it[2]) }
    }

    private fun counterDecision(project: File): List<String>? =
        libDecisions(project).entries.singleOrNull { "CounterTest" in it.key }?.value

    private fun editGreeter(project: File) {
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        git(project, "commit", "-q", "-am", "an edit")
    }

    private fun writeWorkspaceId(project: File, id: String = "a-workspace-id") =
        File(project, ".mvn/.develocity/develocity-workspace-id").also { it.parentFile.mkdirs() }.writeText(id)

    private fun selecting(project: File): String =
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

    @Test
    fun `Develocity's untracked workspace id does not force a selecting run`(@TempDir dir: File) {
        val project = captured(dir)
        writeWorkspaceId(project)
        editGreeter(project)

        val output = selecting(project)

        val selectingLine = output.substringAfter("[yoriwake] lib surefire:test (default-test) selecting against ", "")
            .substringBefore("\n")
        assertContains(selectingLine, "0 paths coverage cannot see")
        assertContains(output, "in dev.demo.lib.GreeterTest")
        assertFalse("in dev.demo.lib.CounterTest" in output.substringAfter("selecting against "), output)
    }

    @Test
    fun `a tracked workspace id that changed still forces`(@TempDir dir: File) {
        val project = committed(dir)
        writeWorkspaceId(project)
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a tracked workspace id")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        writeWorkspaceId(project, "another-workspace-id")
        git(project, "commit", "-q", "-am", "a new workspace id")

        val output = selecting(project)

        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `a forced run names pathIgnore on Maven`(@TempDir dir: File) {
        val project = captured(dir)
        File(project, "notes.txt").writeText("notes")
        editGreeter(project)

        val output = selecting(project)

        assertContains(output, "notes.txt is untracked or ignored")
        assertContains(output, "list it in pathIgnore: \"notes.txt\"")
        assertFalse(".gitignore" in output.lines().filter { "[yoriwake]" in it && "notes.txt" in it }.joinToString("\n"), output)
    }

    @Test
    fun `a file a test writes during the capture is offered pathIgnore, not gitignore`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "lib/src/test/java/dev/demo/lib/GreeterTest.java").edit {
            it.replace("void greets() {", "void greets() throws Exception {").replace(
                "new Greeter().greet(\"Ada\"));",
                "new Greeter().greet(\"Ada\"));\n        java.nio.file.Files.writeString(java.nio.file.Path.of(\"written.txt\"), String.valueOf(System.nanoTime()));",
            )
        }
        git(project, "commit", "-q", "-am", "a test that writes a file")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        editCounter(project)

        val output = selecting(project)

        val forced = output.lines().filter { "[yoriwake]" in it && "written.txt" in it }
        assertTrue(forced.any { "changed during" in it && "build directory" in it }, output)
        assertTrue(forced.any { "list it in pathIgnore" in it }, output)
        assertFalse(forced.any { ".gitignore" in it }, output)
    }

    @Test
    fun `with an untracked workspace id a complement run runs what the selecting run left out`(@TempDir dir: File) {
        val project = captured(dir)
        writeWorkspaceId(project)
        editGreeter(project)
        assertContains(selecting(project), "in dev.demo.lib.GreeterTest")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement").succeeded().output

        assertContains(output, "leaving out the 1 tests the selecting run at ")
        assertContains(output, "in dev.demo.lib.CounterTest")
    }

    @Test
    fun `a test alwaysRun names runs though the change cannot reach it`(@TempDir dir: File) {
        val project = captured(dir)
        editGreeter(project)

        val output = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1",
            "-Dyoriwake.alwaysRun=dev.demo.lib.CounterTest",
        ).succeeded().output

        val selecting = output.substringAfter("[yoriwake] lib surefire:test (default-test) selecting against ", "")
        assertContains(selecting, "in dev.demo.lib.CounterTest")
        assertEquals(listOf("included", "ALWAYS_RUN"), counterDecision(project), output)
    }

    @Test
    fun `a module's own alwaysRun pins its test in a full reactor run`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId><build><plugins><plugin><groupId>io.github.zeuspizza</groupId>" +
                    "<artifactId>yoriwake-maven-plugin</artifactId><configuration><alwaysRun>" +
                    "<pattern>dev.demo.lib.CounterTest</pattern></alwaysRun></configuration></plugin></plugins></build>",
            )
        }
        git(project, "commit", "-q", "-am", "pin a test in lib")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1").succeeded().output

        assertEquals(listOf("included", "ALWAYS_RUN"), counterDecision(project), output)
    }

    @Test
    fun `an observing run records a pinned test as always-run`(@TempDir dir: File) {
        val project = captured(dir)
        editGreeter(project)

        val output = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.observe", "-Dyoriwake.base=HEAD~1",
            "-Dyoriwake.alwaysRun=dev.demo.lib.CounterTest",
        ).succeeded().output

        assertEquals(listOf("included", "ALWAYS_RUN"), counterDecision(project), output)
    }

    @Test
    fun `a pattern alwaysRun cannot read fails the build naming it and where it came from`(@TempDir dir: File) {
        val project = committed(dir)

        val result = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.alwaysRun=**")

        assertTrue(result.exitCode != 0, result.output)
        assertContains(result.output, "-Dyoriwake.alwaysRun")
        assertContains(result.output, "'**' as an always-run pattern")
        assertContains(result.output, "-Dyoriwake.enabled=false")
        assertFalse("Tests run:" in result.output, result.output)
    }

    /** The demo with `Orphan` in `lib`, a class no test executes, loads or names; committed. */
    private fun withOrphan(dir: File, vararg files: Pair<String, String>): File = committed(dir).also { project ->
        (files.toList() + ("lib/src/main/java/dev/demo/lib/Orphan.java" to orphan(1))).forEach { (path, text) ->
            File(project, path).apply { parentFile.mkdirs() }.writeText(text)
        }
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "orphan")
    }

    private fun orphan(answer: Int) = "package dev.demo.lib;\npublic class Orphan { public int once() { return $answer; } }\n"

    private fun editOrphan(project: File) {
        File(project, "lib/src/main/java/dev/demo/lib/Orphan.java").writeText(orphan(2))
        git(project, "commit", "-q", "-am", "an edit to Orphan")
    }

    private fun libMap(project: File): File =
        File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-maven-surefire-plugin-") }

    private fun union(project: File): String? = File(libMap(project), "loaded.txt").takeIf(File::isFile)?.readText()

    private fun selectLib(project: File, vararg extra: String) =
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", *extra).succeeded().output

    @Test
    fun `a class nothing executes, loads or names stops forcing a full run`(@TempDir dir: File) {
        val project = withOrphan(dir)
        // The rule refuses without a loaded-class union: coverage proves only that nothing executed
        // the class, and a test can load one and read its fields without executing a line of it.
        // A capture records one with no property set.
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        editOrphan(project)

        val output = selectLib(project)

        assertFalse("Running dev.demo.lib." in output, output)
    }

    @Test
    fun `a capture with the union switched off records no union`(@TempDir dir: File) {
        val project = withOrphan(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.internal.loaded=false").succeeded()

        assertFalse(File(libMap(project), "loaded.txt").exists())
        assertFalse(File(libMap(project), "loaded").exists())
        editOrphan(project)
        val output = selectLib(project, "-Dyoriwake.internal.loaded=false")

        assertContains(output, "Running dev.demo.lib.GreeterTest")
        assertContains(output, "Running dev.demo.lib.CounterTest")
    }

    @Test
    fun `turning the union off drops the one the map had and says so`(@TempDir dir: File) {
        val project = withOrphan(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        assertNotNull(union(project))

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.internal.loaded=false").succeeded().output

        assertNull(union(project))
        assertContains(
            output,
            "keeps no loaded-class union: it ran with -Dyoriwake.internal.loaded=false. Changes to code no test executes " +
                "will force a full run until a capture of the whole execution keeps one.",
        )
    }

    @Test
    fun `a value of the union switch that is no boolean fails the build naming it`(@TempDir dir: File) {
        val project = committed(dir)

        val result = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.internal.loaded=maybe")

        assertTrue(result.exitCode != 0, result.output)
        assertContains(result.output, "-Dyoriwake.internal.loaded=maybe is not a boolean")
        assertFalse("Tests run:" in result.output, result.output)
    }

    @Test
    fun `a class added after the capture forces until the next capture holds it`(@TempDir dir: File) {
        // Absent from the union by construction, as from every touch: a test that lists the
        // classes' directory depends on it without having read a file that existed then.
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        assertNotNull(union(project))
        File(project, "lib/src/main/java/dev/demo/lib/Orphan.java").writeText(orphan(1))
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "orphan")

        val added = selectLib(project)

        assertContains(added, "Running dev.demo.lib.GreeterTest")
        assertContains(added, "Running dev.demo.lib.CounterTest")
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        editOrphan(project)
        assertFalse("Running dev.demo.lib." in selectLib(project), "an edit to a class the capture held")
    }

    @Test
    fun `a map without a union gets one from the next selecting run that runs everything`(@TempDir dir: File) {
        val project = withOrphan(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.internal.loaded=false").succeeded()
        editOrphan(project)

        val output = selectLib(project)

        assertContains(output, "Running dev.demo.lib.CounterTest")
        assertContains(assertNotNull(union(project)), "dev.demo.lib.Counter\n")
    }

    @Test
    fun `a selecting run keeps the union of the capture before it`(@TempDir dir: File) {
        val project = withOrphan(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.internal.loaded").succeeded()
        val before = union(project)
        assertTrue(before != null && "dev.demo.lib.Counter" in before, "no union after a whole capture: $before")
        editCounter(project)

        selectLib(project, "-Dyoriwake.internal.loaded")

        assertEquals(before, union(project))
    }

    @Test
    fun `a class a test loads but never executes runs the test that loads it`(@TempDir dir: File) {
        // Named by its package and simple name at run time, so no test class's constants name it.
        val project = withOrphan(
            dir,
            "lib/src/test/java/dev/demo/lib/LoaderTest.java" to """
                package dev.demo.lib;
                class LoaderTest {
                    @org.junit.jupiter.api.Test void loads() throws Exception {
                        String simple = "Orphan";
                        Class.forName(getClass().getPackageName() + "." + simple);
                    }
                }
            """.trimIndent() + "\n",
        )
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.internal.loaded").succeeded()
        // Never proven untested by its absence: the union holds it.
        assertContains(union(project).orEmpty(), "dev.demo.lib.Orphan\n")
        editOrphan(project)

        val output = selectLib(project)

        // Its load dates it, so the tests from that load on in its JVM run.
        assertContains(output, "Running dev.demo.lib.LoaderTest")
    }
}
