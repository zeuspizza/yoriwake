package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Failsafe's `integration-test` captures and selects as Surefire's `test` does, into its own map. */
class FailsafeFunctionalTest {

    private val maven = FunctionalMaven.MATRIX[1]

    private fun File.edit(transform: (String) -> String) = writeText(transform(readText()))

    private fun git(project: File, vararg arguments: String): String {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
        return output.trim()
    }

    /**
     * The demo with Failsafe and JaCoCo's integration agent in `app`, and two integration tests: one
     * reaching `Greeter` through `App`, one reaching `Counter`. Committed, with build output ignored.
     */
    private fun withIntegrationTests(dir: File): File = FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
        File(project, ".gitignore").writeText("target/\n")
        File(project, "pom.xml").edit {
            it.replace(
                "<plugin><artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version></plugin>",
                "<plugin><artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version></plugin>\n" +
                    "        <plugin><artifactId>maven-failsafe-plugin</artifactId><version>3.5.6</version></plugin>",
            ).replace(
                "<goals><goal>prepare-agent</goal></goals>\n          </execution>",
                "<goals><goal>prepare-agent</goal></goals>\n          </execution>\n" +
                    "          <execution>\n            <id>prepare-agent-integration</id>\n" +
                    "            <goals><goal>prepare-agent-integration</goal></goals>\n          </execution>",
            )
        }
        // AppIT first in its JVM: run after CounterIT loaded Counter, a change to Counter rightly selects
        // it, and Failsafe's default order is the file system's, which differs between machines.
        File(project, "app/pom.xml").edit {
            it.replace(
                "</dependencies>",
                "</dependencies>\n  <build>\n    <plugins>\n      <plugin>\n" +
                    "        <artifactId>maven-failsafe-plugin</artifactId>\n" +
                    "        <configuration><runOrder>alphabetical</runOrder></configuration>\n" +
                    "        <executions><execution><goals><goal>integration-test</goal><goal>verify</goal></goals></execution></executions>\n" +
                    "      </plugin>\n    </plugins>\n  </build>",
            )
        }
        val tests = File(project, "app/src/test/java/dev/demo/app")
        File(tests, "AppIT.java").writeText(
            """
            package dev.demo.app;

            import static org.junit.jupiter.api.Assertions.assertEquals;

            import org.junit.jupiter.api.Test;

            class AppIT {
                @Test
                void welcomes() {
                    assertEquals("Hello, app", new App().welcome());
                }
            }
            """.trimIndent() + "\n"
        )
        File(tests, "CounterIT.java").writeText(
            """
            package dev.demo.app;

            import static org.junit.jupiter.api.Assertions.assertEquals;

            import dev.demo.lib.Counter;
            import org.junit.jupiter.api.Test;

            class CounterIT {
                @Test
                void doubles() {
                    assertEquals(6, new Counter().twice(3));
                }
            }
            """.trimIndent() + "\n"
        )
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "demo with integration tests")
    }

    private val name = "app failsafe:integration-test (default)"

    @Test
    fun `integration tests are captured into their own map`(@TempDir dir: File) {
        val project = withIntegrationTests(dir)

        val output = FunctionalMaven.run(maven, project, "verify").succeeded().output

        assertContains(output, "[yoriwake] $name map updated: ")
        assertContains(output, "[yoriwake] app surefire:test (default-test) map updated: ")
        val appMaps = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().filter { it.name.startsWith("dev.demo-app-") }
        assertEquals(2, appMaps.size, appMaps.joinToString())
    }

    @Test
    fun `a change narrows the integration tests on their own`(@TempDir dir: File) {
        val project = withIntegrationTests(dir)
        FunctionalMaven.run(maven, project, "verify").succeeded()
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { it.replace("n * 2", "n + n") }
        git(project, "commit", "-q", "-am", "an edit")

        val output = FunctionalMaven.run(maven, project, "verify", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        val integration = output.substringAfter("[yoriwake] $name selecting against ", "")
        assertContains(integration, "in dev.demo.app.CounterIT")
        assertFalse("in dev.demo.app.AppIT" in integration, output)
    }

    @Test
    fun `after package, explain answers for integration tests whose agent only prepare-agent-integration sets`(@TempDir dir: File) {
        val project = withIntegrationTests(dir)
        File(project, "pom.xml").edit { it.replace("<goals><goal>prepare-agent</goal></goals>", "<phase>none</phase><goals><goal>prepare-agent</goal></goals>") }
        git(project, "commit", "-q", "-am", "integration tests alone are recorded")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { it.replace("n * 2", "n + n") }

        val output = FunctionalMaven.run(maven, project, "package", "-DskipTests", "yoriwake:explain", "yoriwake:doctor").succeeded().output

        assertContains(output, "[yoriwake] $name would run 1 of 2 known tests")
        assertFalse(output.lines().any { name in it && "no-jacoco-plugin" in it }, output)
    }

    @Test
    fun `a capture of only the last failed integration tests leaves their map as it was`(@TempDir dir: File) {
        val project = withIntegrationTests(dir)
        File(project, "pom.xml").edit { it.replace("maven-failsafe-plugin</artifactId><version>3.5.6<", "maven-failsafe-plugin</artifactId><version>3.7.0<") }
        val counterIt = File(project, "app/src/test/java/dev/demo/app/CounterIT.java")
        counterIt.edit { it.replace("assertEquals(6,", "assertEquals(7,") }
        git(project, "commit", "-q", "-am", "a failing integration test")
        assertContains(FunctionalMaven.run(maven, project, "verify").output, "[yoriwake] $name map updated: ")
        val stamp = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-app-maven-failsafe-plugin-") }
            .let { File(it, "capture-commit") }
        val dated = stamp.readText()
        counterIt.edit { it.replace("assertEquals(7,", "assertEquals(6,") }
        git(project, "commit", "-q", "-am", "the integration test fixed")

        val output = FunctionalMaven.run(maven, project, "verify", "-Dfailsafe.runLastFailed").succeeded().output

        assertContains(output, "[yoriwake] $name: runLastFailed is set, so the run may hold only the tests that failed last time, so this run's")
        assertEquals(dated, stamp.readText())
        // Failsafe's property says nothing about Surefire's execution.
        assertContains(output, "[yoriwake] app surefire:test (default-test) map updated")
    }

    @Test
    fun `a selecting run that leaves out every integration test passes a verify that fails on none`(@TempDir dir: File) {
        val project = withIntegrationTests(dir)
        // Before 3.6 `verify` passes where no integration test ran, whatever the setting.
        File(project, "pom.xml").edit { it.replace("maven-failsafe-plugin</artifactId><version>3.5.6<", "maven-failsafe-plugin</artifactId><version>3.6.1<") }
        // Checked by an execution of its own, so the setting is not the integration-test goal's too.
        File(project, "app/pom.xml").edit {
            it.replace(
                "<goal>integration-test</goal><goal>verify</goal></goals></execution>",
                "<goal>integration-test</goal></goals></execution>\n          <execution><id>check</id><goals><goal>verify</goal></goals>" +
                    "<configuration><failIfNoTests>true</failIfNoTests></configuration></execution>",
            )
        }
        git(project, "commit", "-q", "-am", "verify asks for a test")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        // In a module app does not use.
        File(project, "modp/src/main/java/dev/demo/modp/Mod.java").edit { "// edited\n$it" }
        git(project, "commit", "-q", "-am", "an edit")

        // Cleaned, as on a fresh checkout: `verify` reads the summary an earlier run left there.
        val selecting = FunctionalMaven.run(maven, project, "clean", "verify", *select).succeeded().output

        assertContains(selecting, "failsafe:3.6.1:verify (check) @ app")
        assertFalse("Running dev.demo.app.AppIT" in selecting || "Running dev.demo.app.CounterIT" in selecting, selecting)

        // Where nothing was left out, no test is the build's own doing, and its check stays.
        for (test in listOf("AppIT", "CounterIT")) check(File(project, "app/src/test/java/dev/demo/app/$test.java").delete())
        for (run in listOf(emptyArray(), arrayOf(*select, "-Dfeature=on"))) {
            val checked = FunctionalMaven.run(maven, project, "clean", "verify", *run)

            assertNotEquals(0, checked.exitCode, checked.output)
            assertContains(checked.output, "maven-failsafe-plugin:3.6.1:verify (check) on project app: No tests were executed!")
        }
    }

    @Test
    fun `integration tests Failsafe runs under skipTests are recorded`(@TempDir dir: File) {
        val project = withIntegrationTests(dir)

        // Up to 3.5.6 the property is Failsafe's too, so nothing runs.
        val before = FunctionalMaven.run(maven, project, "verify", "-DskipTests").succeeded().output

        assertFalse("Running dev.demo.app.AppIT" in before, before)
        assertFalse("map updated" in before, before)

        File(project, "pom.xml").edit { it.replace("maven-failsafe-plugin</artifactId><version>3.5.6<", "maven-failsafe-plugin</artifactId><version>3.6.1<") }
        val output = FunctionalMaven.run(maven, project, "verify", "-DskipTests").succeeded().output

        assertContains(output, "Running dev.demo.app.AppIT")
        assertContains(output, "[yoriwake] $name map updated: ")
        assertFalse("surefire:test (default-test) map updated" in output, output)

        // The element is still read: an expression nobody set leaves the tests on, `true` turns them off.
        val stamp = File(maps(project).single { "failsafe" in it.name }, "map-digest")
        val recorded = stamp.lastModified()
        val pom = File(project, "app/pom.xml")
        pom.edit { it.replace("<runOrder>alphabetical</runOrder>", "<runOrder>alphabetical</runOrder><skipTests>\${no.such.property}</skipTests>") }
        assertContains(FunctionalMaven.run(maven, project, "verify", "-DskipTests").succeeded().output, "[yoriwake] $name map updated: ")
        assertNotEquals(recorded, stamp.lastModified())
        pom.edit { it.replace("\${no.such.property}", "true") }
        val skipped = FunctionalMaven.run(maven, project, "verify").succeeded().output
        assertFalse("Running dev.demo.app.AppIT" in skipped || "[yoriwake] $name map updated" in skipped, skipped)
    }

    /**
     * modp, which does not depend on lib, has an integration test that takes lib's source directory from
     * a JUnit Platform configuration parameter in Failsafe's `<properties>` and loads no class of lib:
     * only that path reaches an edit to lib.
     */
    @Test
    fun `a sibling's path in Failsafe's configurationParameters keeps its edits`(@TempDir dir: File) {
        val project = withIntegrationTests(dir)
        File(project, "modp/pom.xml").edit {
            it.replace(
                "<artifactId>modp</artifactId>",
                "<artifactId>modp</artifactId>\n  <build><plugins><plugin>\n" +
                    "    <artifactId>maven-failsafe-plugin</artifactId>\n" +
                    "    <configuration><properties><configurationParameters>lib.dir=../lib/src/main/java</configurationParameters></properties></configuration>\n" +
                    "    <executions><execution><goals><goal>integration-test</goal><goal>verify</goal></goals></execution></executions>\n" +
                    "  </plugin></plugins></build>",
            )
        }
        File(project, "modp/src/test/java/dev/demo/modp/LibDirIT.java").writeText(
            """
            package dev.demo.modp;

            import static org.junit.jupiter.api.Assertions.assertTrue;

            import java.io.File;
            import org.junit.jupiter.api.Test;
            import org.junit.jupiter.api.extension.BeforeAllCallback;
            import org.junit.jupiter.api.extension.RegisterExtension;

            class LibDirIT {
                static String dir;

                @RegisterExtension
                static BeforeAllCallback parameter = context -> dir = context.getConfigurationParameter("lib.dir").orElseThrow();

                @Test
                void readsLib() {
                    assertTrue(new File(dir).isDirectory());
                }
            }
            """.trimIndent() + "\n"
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "modp reads lib's directory in an integration test")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { it.replace("n * 2", "n + n") }
        git(project, "commit", "-q", "-am", "an edit")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "modp", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        val integration = output.substringAfter("[yoriwake] modp failsafe:integration-test (default) selecting against ", "")
        assertFalse("not on this task's classpath" in integration.substringBefore("\n"), output)
        assertContains(integration, "Running dev.demo.modp.LibDirIT")
    }

    @Test
    fun `another value in Failsafe's systemPropertiesFile runs every integration test`(@TempDir dir: File) {
        val project = withIntegrationTests(dir)
        // Beside the checkout, so no change to the tree says it changed: only its own properties can.
        val file = File(dir, "local.properties").apply { writeText("mode=fast\n") }
        val named = "-Dfailsafe.systemPropertiesFile=${file.absolutePath}"
        FunctionalMaven.run(maven, project, "verify", named).succeeded()
        file.writeText("mode=slow\n")
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { it.replace("n * 2", "n + n") }
        git(project, "commit", "-q", "-am", "an edit")

        val output = FunctionalMaven.run(maven, project, "verify", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", named)
            .succeeded().output

        // Failsafe alone reads the file: Surefire's executions still narrow.
        val refusal = output.lines().single { "differs from the one the map was recorded in" in it }
        assertContains(refusal, name)
        assertContains(refusal, "sys:mode")
        val map = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-app-") && "failsafe" in it.name }
        assertContains(File(map, "decisions.tsv").readLines(), "#!refusal-kind\tenvironment-changed")
        val integration = output.substringAfter(refusal)
        assertContains(integration, "Running dev.demo.app.AppIT")
        assertContains(integration, "Running dev.demo.app.CounterIT")
    }

    @Test
    fun `a failing integration test still decodes the map`(@TempDir dir: File) {
        val project = withIntegrationTests(dir)
        File(project, "app/src/test/java/dev/demo/app/CounterIT.java").edit { it.replace("assertEquals(6,", "assertEquals(7,") }
        git(project, "commit", "-q", "-am", "a failing integration test")

        // Failsafe records the failure in integration-test and fails the build in verify.
        val output = FunctionalMaven.run(maven, project, "integration-test").succeeded().output

        assertContains(output, "Tests run: 2, Failures: 1")
        assertContains(output, "[yoriwake] $name map updated: ")
    }

    private fun maps(project: File) =
        File(project, ".yoriwake/yoriwake").listFiles().orEmpty().filter { it.name.startsWith("dev.demo-app-") }

    /** The demo with a class nothing loads, captured with unions, then a commit that edits it. */
    private fun withOrphanEdited(dir: File): File = withIntegrationTests(dir).also { project ->
        // Stands for a server-side class only an application outside Maven's JVMs runs.
        val orphan = File(project, "lib/src/main/java/dev/demo/lib/Orphan.java")
        orphan.writeText("package dev.demo.lib;\n\npublic class Orphan {\n    public int once() { return 1; }\n}\n")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a class nothing loads")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        orphan.edit { it.replace("return 1", "return 2") }
        git(project, "commit", "-q", "-am", "an edit")
    }

    private val select = arrayOf("-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")

    @Test
    fun `a Failsafe execution records no union`(@TempDir dir: File) {
        val project = withIntegrationTests(dir)

        val output = FunctionalMaven.run(maven, project, "verify").succeeded().output

        val integration = maps(project).single { "failsafe" in it.name }
        val unit = maps(project).single { "surefire" in it.name }
        assertFalse(File(integration, "loaded.txt").exists(), "a union in $integration")
        assertTrue(File(unit, "loaded.txt").isFile, "no union in $unit")
        // Kept from a union by design, the execution says nothing a user could act on.
        assertFalse("keeps no loaded-class union" in output, output)
    }

    @Test
    fun `a class nothing loads still runs the integration tests`(@TempDir dir: File) {
        val project = withOrphanEdited(dir)

        val output = FunctionalMaven.run(maven, project, "verify", *select).succeeded().output

        assertContains(output.substringAfter("[yoriwake] $name ", ""), "Running dev.demo.app.AppIT")
    }

    @Test
    fun `a union in a Failsafe map is not trusted`(@TempDir dir: File) {
        val project = withOrphanEdited(dir)
        // A union an earlier build recorded for the integration tests, without the edited class.
        val integration = maps(project).single { "failsafe" in it.name }
        val unit = maps(project).single { "surefire" in it.name }
        listOf("loaded.txt", "loaded-scope", "loaded-provenance").forEach { File(unit, it).copyTo(File(integration, it)) }

        val output = FunctionalMaven.run(maven, project, "verify", *select).succeeded().output

        assertContains(output.substringAfter("[yoriwake] $name ", ""), "Running dev.demo.app.AppIT")
    }

    /**
     * The demo's integration tests plus a server Maven starts before them (an async `exec` in
     * `pre-integration-test`) from `app`'s classpath, and [ApiServerIT] asking it for `App`'s welcome:
     * the server's JVM runs Greeter where no agent sees it. AppIT executes Greeter in its own JVM,
     * so a change to it narrows rather than running every integration test; ApiServerIT runs before
     * it by name, so the first load of Greeter in that JVM does not select it either.
     */
    private fun withServer(dir: File, tag: String?): File = withIntegrationTests(dir).also { project ->
        File(project, "app/pom.xml").edit {
            it.replace(
                "    <plugins>\n",
                "    <plugins>\n" +
                    "      <plugin>\n" +
                    "        <groupId>org.codehaus.mojo</groupId><artifactId>exec-maven-plugin</artifactId><version>3.5.0</version>\n" +
                    "        <executions><execution><id>start-server</id><phase>pre-integration-test</phase><goals><goal>exec</goal></goals>\n" +
                    "          <configuration>\n" +
                    "            <executable>java</executable><async>true</async><asyncDestroyOnShutdown>true</asyncDestroyOnShutdown>\n" +
                    "            <arguments><argument>-classpath</argument><classpath/><argument>dev.demo.app.Server</argument>\n" +
                    "              <argument>\${project.build.directory}/server.port</argument></arguments>\n" +
                    "          </configuration>\n" +
                    "        </execution></executions>\n" +
                    "      </plugin>\n",
            )
        }
        File(project, "app/src/main/java/dev/demo/app/Server.java").writeText(
            """
            package dev.demo.app;

            import java.io.OutputStreamWriter;
            import java.io.Writer;
            import java.net.InetAddress;
            import java.net.ServerSocket;
            import java.net.Socket;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.nio.file.Paths;
            import java.nio.file.StandardCopyOption;

            public class Server {
                public static void main(String[] a) throws Exception {
                    try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
                        Path written = Paths.get(a[0] + ".tmp");
                        Files.writeString(written, Integer.toString(server.getLocalPort()));
                        Files.move(written, Paths.get(a[0]), StandardCopyOption.ATOMIC_MOVE);
                        // Ends on its own if Maven does not stop it.
                        server.setSoTimeout(120_000);
                        while (true) {
                            try (Socket s = server.accept(); Writer w = new OutputStreamWriter(s.getOutputStream())) {
                                w.write(new App().welcome());
                            }
                        }
                    }
                }
            }
            """.trimIndent() + "\n"
        )
        File(project, "app/src/test/java/dev/demo/app/ApiServerIT.java").writeText(
            """
            package dev.demo.app;

            import static org.junit.jupiter.api.Assertions.assertEquals;

            import java.net.InetAddress;
            import java.net.Socket;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.nio.file.Paths;
            import org.junit.jupiter.api.Tag;
            import org.junit.jupiter.api.Test;

            ${tag?.let { "@Tag(\"$it\")" }.orEmpty()}
            class ApiServerIT {
                @Test
                void welcomes() throws Exception {
                    Path port = Paths.get("target/server.port");
                    for (int i = 0; i < 300 && !Files.exists(port); i++) Thread.sleep(100);
                    try (Socket s = new Socket(InetAddress.getLoopbackAddress(), Integer.parseInt(Files.readString(port)))) {
                        assertEquals("Hello, app", new String(s.getInputStream().readAllBytes()));
                    }
                }
            }
            """.trimIndent() + "\n"
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a server the build starts")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        // The next run's server writes a new one; a stale file would point the test at a closed port.
        File(project, "app/target/server.port").delete()
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \" + name", "\"Hello, \".concat(name)") }
        git(project, "commit", "-q", "-am", "an edit")
    }

    @Test
    fun `an integration test that drives a server Maven started is skipped when only the server runs the change`(
        @TempDir dir: File,
    ) {
        val project = withServer(dir, tag = null)

        val output = FunctionalMaven.run(maven, project, "verify", *select).succeeded().output

        val integration = output.substringAfter("[yoriwake] $name ", "")
        assertContains(integration, "Running dev.demo.app.AppIT")
        assertFalse("Running dev.demo.app.ApiServerIT" in integration, output)
    }

    @Test
    fun `a depends-on tag over the server's sources selects the integration test that drives it`(@TempDir dir: File) {
        val project = withServer(dir, tag = "yoriwake-depends-on:/lib/src/main/**")

        val output = FunctionalMaven.run(maven, project, "verify", *select).succeeded().output

        assertContains(output.substringAfter("[yoriwake] $name ", ""), "Running dev.demo.app.ApiServerIT")
        val map = maps(project).single { "failsafe" in it.name }
        val rows = File(map, "decisions.tsv").readLines().filter { "ApiServerIT" in it && !it.startsWith("#") }
        assertEquals(setOf("included\tDECLARES_CHANGED_PATH"), rows.map { it.substringAfter("\t") }.toSet(), rows.toString())
        assertEquals(rows.distinctBy { it.substringBefore("\t") }, rows, "a test has several rows")
    }
}
