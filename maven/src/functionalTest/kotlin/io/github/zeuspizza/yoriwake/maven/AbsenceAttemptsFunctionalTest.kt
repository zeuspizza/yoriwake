package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Surefire shapes that could make the loaded-class union a capture records by default list fewer
 * classes than its tests reach: a selecting run must still run every test that loads a changed
 * class, and a capture that cannot vouch for every test JVM keeps no union.
 */
class AbsenceAttemptsFunctionalTest {

    private val maven = FunctionalMaven.MATRIX[1]

    private fun File.edit(transform: (String) -> String) = writeText(transform(readText()))

    private fun git(project: File, vararg arguments: String): String {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
        return output.trim()
    }

    /** The demo with a class no test executes, lib's Surefire given [surefire], and [files]; committed. */
    private fun committed(dir: File, surefire: String = "", vararg files: Pair<String, String>): File =
        FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
            File(project, ".gitignore").writeText("target/\n")
            if (surefire.isNotEmpty()) {
                File(project, "lib/pom.xml").edit {
                    it.replace(
                        "<artifactId>lib</artifactId>",
                        "<artifactId>lib</artifactId>\n  <build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                            "<configuration>$surefire</configuration></plugin></plugins></build>",
                    )
                }
            }
            (files.toList() + ("lib/src/main/java/dev/demo/lib/Orphan.java" to orphan(1))).forEach { (path, text) ->
                File(project, path).apply { parentFile.mkdirs() }.writeText(text)
            }
            git(project, "init", "-q")
            git(project, "add", ".")
            git(project, "commit", "-q", "-m", "demo")
        }

    private fun orphan(answer: Int) = "package dev.demo.lib;\npublic class Orphan { public int once() { return $answer; } }\n"

    private fun editOrphan(project: File) {
        File(project, "lib/src/main/java/dev/demo/lib/Orphan.java").writeText(orphan(2))
        git(project, "commit", "-q", "-am", "an edit to Orphan")
    }

    private fun libMap(project: File): File =
        File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-maven-surefire-plugin-") }

    private fun union(project: File): String? = File(libMap(project), "loaded.txt").takeIf(File::isFile)?.readText()

    private fun capture(project: File, vararg extra: String) =
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", *extra)

    private fun selectLib(project: File) =
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1").succeeded().output

    /** Loads Orphan by a name no constant holds, and executes none of it. */
    private val loader = "lib/src/test/java/dev/demo/lib/LoaderTest.java" to """
        package dev.demo.lib;
        class LoaderTest {
            @org.junit.jupiter.api.Test void loads() throws Exception {
                String simple = "Orphan";
                Class.forName(getClass().getPackageName() + "." + simple);
            }
        }
    """.trimIndent() + "\n"

    @Test
    fun `a class no test JVM loads runs no test, and every test under loadedClassesStrict`(@TempDir dir: File) {
        val project = committed(dir)
        capture(project).succeeded()
        assertNotNull(union(project))
        editOrphan(project)

        val narrowed = selectLib(project)
        assertFalse("Running dev.demo.lib.GreeterTest" in narrowed, narrowed)

        git(project, "reset", "-q", "--hard", "HEAD~1")
        val captured = capture(project, "-Dyoriwake.loadedClassesStrict").succeeded().output
        assertContains(captured, "keeps no loaded-class union: it ran with loadedClassesStrict")
        assertEquals(null, union(project))
        editOrphan(project)

        val everything = selectLib(project)
        assertContains(everything, "Running dev.demo.lib.GreeterTest")
        assertContains(everything, "Running dev.demo.lib.CounterTest")
    }

    /** A loader under a reviewed library's own class name, and a test that loads a copy of a JDK library through it. */
    private val reviewedNative = arrayOf(
        "lib/src/test/java/org/xerial/snappy/SnappyLoader.java" to """
            package org.xerial.snappy;
            public final class SnappyLoader {
                public static boolean load(java.io.File file) {
                    try { System.load(file.getAbsolutePath()); return true; }
                    catch (UnsatisfiedLinkError absent) { return false; }
                }
            }
        """.trimIndent() + "\n",
        "lib/src/test/java/dev/demo/lib/ANativeTest.java" to """
            package dev.demo.lib;
            class ANativeTest {
                @org.junit.jupiter.api.Test void loads() throws Exception {
                    java.io.File home = new java.io.File(System.getProperty("java.home"));
                    String mapped = System.mapLibraryName("prefs");
                    java.io.File source = new java.io.File(home, "lib/" + mapped);
                    if (!source.isFile()) source = new java.io.File(home, "bin/" + mapped);
                    java.io.File file = new java.io.File(java.nio.file.Files.createTempDirectory("native").toFile(),
                        "snappy-1.1.10.8-2f9b1c3a-5d4e-4f60-9a7b-0c1d2e3f4a5b-libsnappyjava.so");
                    java.nio.file.Files.copy(source.toPath(), file.toPath());
                    org.junit.jupiter.api.Assertions.assertTrue(org.xerial.snappy.SnappyLoader.load(file));
                }
            }
        """.trimIndent() + "\n",
    )

    private fun editGreeter(project: File) {
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello, \" + \"\"") }
        git(project, "commit", "-q", "-am", "an edit to Greeter")
    }

    @Test
    fun `a reviewed native library narrows, and under nativeReviewedStrict selects every later test in its JVM`(@TempDir dir: File) {
        val project = committed(dir, "<runOrder>alphabetical</runOrder>", *reviewedNative)
        capture(project).succeeded()
        editGreeter(project)

        val narrowed = selectLib(project)
        assertContains(narrowed, "Running dev.demo.lib.GreeterTest")
        assertFalse("Running dev.demo.lib.CounterTest" in narrowed, narrowed)

        git(project, "reset", "-q", "--hard", "HEAD~1")
        capture(project, "-Dyoriwake.nativeReviewedStrict").succeeded()
        editGreeter(project)

        val strict = selectLib(project)
        assertContains(strict, "Running dev.demo.lib.GreeterTest")
        assertContains(strict, "Running dev.demo.lib.CounterTest")
    }

    /** First by name, and only asks how large Greeter's class file is, by a name no string holds. */
    private val sizeOnly = "lib/src/test/java/dev/demo/lib/AaSizeTest.java" to """
        package dev.demo.lib;
        import java.nio.file.Files;
        import java.nio.file.Path;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertTrue;
        class AaSizeTest {
            @Test void isSmall() throws Exception {
                assertTrue(Files.size(Path.of("target", "classes", "dev", "demo", "lib", "Gree".concat("ter.class"))) < 9999);
            }
        }
    """.trimIndent()

    @Test
    fun `a test that only asks a class file's size runs when the class changes under attributeReadsStrict alone`(@TempDir dir: File) {
        val project = committed(dir, "<runOrder>alphabetical</runOrder>", sizeOnly)
        fun strictly() = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", "-Dyoriwake.attributeReadsStrict",
        ).succeeded().output
        capture(project).succeeded()
        editGreeter(project)

        val narrowed = selectLib(project)
        assertContains(narrowed, "Running dev.demo.lib.GreeterTest")
        assertFalse("Running dev.demo.lib.AaSizeTest" in narrowed, narrowed)
        assertContains(strictly(), "the map was recorded without attributeReadsStrict")

        git(project, "reset", "-q", "--hard", "HEAD~1")
        capture(project, "-Dyoriwake.attributeReadsStrict").succeeded()
        editGreeter(project)

        val strict = strictly()
        assertContains(strict, "Running dev.demo.lib.AaSizeTest")
        assertFalse("the map was recorded without" in strict, strict)
    }

    /** First by name, and only lets itself into the JDK's own class lookup. */
    private val internals = "lib/src/test/java/dev/demo/lib/AaInternalsTest.java" to """
        package dev.demo.lib;
        import java.lang.reflect.Method;
        import org.junit.jupiter.api.Test;
        class AaInternalsTest {
            @Test void reaches() {
                for (Method method : Class.class.getDeclaredMethods()) if (method.getName().equals("forName0")) method.setAccessible(true);
            }
        }
    """.trimIndent()

    @Test
    fun `a test let into the JDK's class lookup runs when a class changes under jdkInternalsStrict alone`(@TempDir dir: File) {
        val project = committed(
            dir, "<runOrder>alphabetical</runOrder><argLine>@{argLine} --add-opens java.base/java.lang=ALL-UNNAMED</argLine>", internals,
        )
        capture(project).succeeded()
        editGreeter(project)
        assertFalse("Running dev.demo.lib.AaInternalsTest" in selectLib(project))
        assertContains(FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib").succeeded().output, "<jdkInternalsStrict>true</jdkInternalsStrict>")

        git(project, "reset", "-q", "--hard", "HEAD~1")
        capture(project, "-Dyoriwake.jdkInternalsStrict").succeeded()
        editGreeter(project)

        val strict = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", "-Dyoriwake.jdkInternalsStrict",
        ).succeeded().output
        assertContains(strict, "Running dev.demo.lib.AaInternalsTest")
        assertFalse("the map was recorded without" in strict, strict)
    }

    /** First by name, and touches nothing GreeterTest does: two classes before it, out of its window. */
    private val unrelatedFirst = "lib/src/test/java/dev/demo/lib/AaUnrelatedTest.java" to """
        package dev.demo.lib;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class AaUnrelatedTest { @Test void runs() { assertEquals(2, 1 + 1); } }
    """.trimIndent()

    @Test
    fun `an edited test class runs the tests from its window, and under editedTestClassStrict every test of its JVM`(@TempDir dir: File) {
        val project = committed(dir, "<runOrder>alphabetical</runOrder>", unrelatedFirst)
        capture(project).succeeded()
        File(project, "lib/src/test/java/dev/demo/lib/GreeterTest.java").edit { it.replace("\"Hello, Ada\"", "\"Hello, \" + \"Ada\"") }
        git(project, "commit", "-q", "-am", "an edit to GreeterTest")

        val narrowed = selectLib(project)
        val strict = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", "-Dyoriwake.editedTestClassStrict",
        ).succeeded().output

        assertContains(narrowed, "Running dev.demo.lib.GreeterTest")
        assertFalse("Running dev.demo.lib.AaUnrelatedTest" in narrowed, narrowed)
        assertContains(strict, "Running dev.demo.lib.GreeterTest")
        assertContains(strict, "Running dev.demo.lib.AaUnrelatedTest")
    }

    /** A jar whose Java agent does nothing, compiled here. */
    private fun agentJar(dir: File): File {
        val source = File(dir, "agent/probe/Premain.java").apply { parentFile.mkdirs() }
        source.writeText("package probe;\npublic class Premain { public static void premain(String options) {} }\n")
        check(javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null, source.path) == 0) { "the agent did not compile" }
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[Attributes.Name("Premain-Class")] = "probe.Premain"
        }
        return File(dir, "probe-agent.jar").also { jar ->
            JarOutputStream(jar.outputStream(), manifest).use { out ->
                out.putNextEntry(JarEntry("probe/Premain.class"))
                File(source.parentFile, "Premain.class").inputStream().use { it.copyTo(out) }
            }
        }
    }

    @Test
    fun `under javaAgentStrict a fork that starts with a Java agent runs every test, and still records`(@TempDir dir: File) {
        val agent = agentJar(dir)
        val project = committed(dir, "<runOrder>alphabetical</runOrder>", unrelatedFirst)
        File(project, "lib/pom.xml").edit {
            it.replace(
                "</project>",
                "  <profiles><profile><id>probe</id><build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                    "<configuration><argLine>@{argLine} -javaagent:${agent.path}</argLine></configuration>" +
                    "</plugin></plugins></build></profile></profiles>\n</project>",
            )
        }
        git(project, "commit", "-q", "-am", "a profile that attaches an agent")
        val strict = "-Dyoriwake.javaAgentStrict"
        fun select(vararg extra: String) = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", *extra,
        ).succeeded().output
        val unrelated = "Running dev.demo.lib.AaUnrelatedTest"
        capture(project, "-Pprobe").succeeded()
        editGreeter(project)

        val trusted = select("-Pprobe")
        assertContains(trusted, "Running dev.demo.lib.GreeterTest")
        assertFalse(unrelated in trusted, trusted)
        val explained = FunctionalMaven.run(
            maven, project, "test-compile", "yoriwake:explain", "yoriwake:doctor", "-pl", "lib", "-Pprobe", "-Dyoriwake.base=HEAD~1", strict,
        ).succeeded().output
        assertContains(explained, "would run everything: the test JVM starts with the Java agent probe-agent.jar")
        assertFalse("javaAgentStrict closes a gap" in explained, explained)
        val offered = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib", "-Pprobe").succeeded().output
        assertContains(offered, "javaAgentStrict closes a gap")

        val declined = select("-Pprobe", strict)
        assertContains(declined, unrelated)
        assertContains(declined, "the test JVM starts with the Java agent probe-agent.jar")
        editGreeter(project)

        // That run recorded with the agent attached, so its map is not selected from without it.
        val recordedWithIt = select(strict)
        assertContains(recordedWithIt, unrelated)
        assertContains(recordedWithIt, "javaAgentStrict found probe-agent.jar when the map was recorded and none now")
        editGreeter(project)

        val clean = select(strict)
        assertContains(clean, "Running dev.demo.lib.GreeterTest")
        assertFalse(unrelated in clean, clean)

        // The record that run left lists GreeterTest, which a complement would leave out.
        assertTrue(File(libMap(project), "selection.tsv").isFile, clean)
        val complement = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement", "-Pprobe", strict).succeeded().output
        assertContains(complement, "Running dev.demo.lib.GreeterTest")
        assertContains(complement, unrelated)
        assertContains(File(libMap(project), "decisions.tsv").readText(), "refusal-kind\tjava-agent")
        val optimistic = select("-Pprobe", strict, "-Dyoriwake.mode=optimistic")
        assertContains(optimistic, unrelated)
        assertContains(optimistic, "mode=optimistic is ignored")
    }

    @Test
    fun `under javaAgentStrict a fork that reads an argument file no one can read before it starts runs every test`(@TempDir dir: File) {
        // Beside each fork, so known by its place only once the fork is numbered.
        val project = committed(
            dir, "<runOrder>alphabetical</runOrder><workingDirectory>it-run\${surefire.forkNumber}</workingDirectory><argLine>@{argLine} @jvm.args</argLine>",
            unrelatedFirst, "lib/it-run1/jvm.args" to "-Xmx256m\n",
        )
        val strict = "-Dyoriwake.javaAgentStrict"
        fun select(vararg extra: String) = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", *extra,
        ).succeeded().output
        capture(project, strict).succeeded()
        editGreeter(project)

        val without = select()
        assertFalse("Running dev.demo.lib.AaUnrelatedTest" in without, without)
        val declined = select(strict)
        assertContains(declined, "Running dev.demo.lib.AaUnrelatedTest")
        assertContains(declined, "the test JVM starts with an argument file that could not be read: jvm.args;")
        val doctor = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib").succeeded().output
        assertFalse("javaAgentStrict closes a gap" in doctor, doctor)
    }

    @Test
    fun `under nestedLauncherStrict a fork whose listeners are switched off runs every test`(@TempDir dir: File) {
        val project = committed(dir, "<runOrder>alphabetical</runOrder>", unrelatedFirst)
        // In the fork's environment, which no map compares: a system property would run everything by itself.
        File(project, "lib/pom.xml").edit {
            it.replace(
                "</project>",
                "  <profiles><profile><id>off</id><build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                    "<configuration><environmentVariables><JAVA_TOOL_OPTIONS>-Djunit.platform.execution.listeners.deactivate=*" +
                    "</JAVA_TOOL_OPTIONS></environmentVariables></configuration></plugin></plugins></build></profile></profiles>\n</project>",
            )
        }
        git(project, "commit", "-q", "-am", "a profile that switches listeners off")
        val strict = "-Dyoriwake.nestedLauncherStrict"
        val unrelated = "Running dev.demo.lib.AaUnrelatedTest"
        capture(project, strict).succeeded()
        editGreeter(project)

        val explained = FunctionalMaven.run(
            maven, project, "test-compile", "yoriwake:explain", "yoriwake:doctor", "-pl", "lib", "-Poff", "-Dyoriwake.base=HEAD~1", strict,
        ).succeeded().output
        assertContains(explained, "would run everything: yoriwake's JUnit Platform listener is switched off")
        val offered = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib", "-Poff").succeeded().output
        assertContains(offered, "nestedLauncherStrict closes a gap")

        val on = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", strict).succeeded().output
        assertContains(on, "Running dev.demo.lib.GreeterTest")
        assertFalse(unrelated in on, on)
        val off = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", "-Poff", strict,
        ).succeeded().output
        assertContains(off, unrelated)
        assertContains(off, "running everything: yoriwake's JUnit Platform listener is switched off")
    }

    @Test
    fun `a class only one of two forks loads is in the union and runs the test that loads it`(@TempDir dir: File) {
        val project = committed(dir, "<forkCount>2</forkCount><reuseForks>false</reuseForks>", loader)
        capture(project).succeeded()
        assertContains(assertNotNull(union(project)), "dev.demo.lib.Orphan\n")
        editOrphan(project)

        val output = selectLib(project)

        assertContains(output, "Running dev.demo.lib.LoaderTest")
    }

    @Test
    fun `a test that exits its JVM keeps the union of the capture before it`(@TempDir dir: File) {
        val project = committed(dir)
        capture(project).succeeded()
        val before = assertNotNull(union(project))
        File(project, "lib/src/test/java/dev/demo/lib/ZExitTest.java").writeText(
            "package dev.demo.lib;\nclass ZExitTest {\n    @org.junit.jupiter.api.Test void exits() { System.exit(0); }\n}\n"
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a test that exits")

        val output = capture(project).output

        // The JVM that exited never listed what it loaded; the earlier union still holds.
        assertContains(output, "did not finish, so this run's coverage was not kept and the map is as it was")
        assertEquals(before, union(project))
    }

    /** Moves the demo's tests to JUnit 4 with no Platform beside it, so Surefire picks its `surefire-junit4` provider. */
    private fun onJUnit4Alone(project: File) {
        File(project, "pom.xml").edit {
            it.replace(
                Regex("""<groupId>org\.junit\.jupiter</groupId>\s*<artifactId>junit-jupiter</artifactId>"""),
                "<groupId>junit</groupId><artifactId>junit</artifactId><version>4.13.2</version>",
            )
        }
        File(project, "lib/src/test/java/dev/demo/lib").listFiles().orEmpty().forEach { test ->
            test.edit {
                it.replace("org.junit.jupiter.api.Assertions.assertEquals", "org.junit.Assert.assertEquals")
                    .replace("org.junit.jupiter.api.Test", "org.junit.Test")
                    .replace("\nclass ", "\npublic class ")
                    .replace("    void ", "    public void ")
            }
        }
        git(project, "commit", "-q", "-am", "JUnit 4 alone")
    }

    @Test
    fun `an execution on JUnit 4 alone records a map, and under narrowPlainRunners a class nothing executes leaves out every class`(@TempDir dir: File) {
        val project = committed(dir)
        onJUnit4Alone(project)
        val captured = capture(project).succeeded().output

        assertFalse("records no coverage" in captured, captured)
        assertTrue(File(libMap(project), "map-digest").exists(), "a map is written")
        assertTrue(union(project).orEmpty().contains("dev.demo.lib.Greeter"), "the union lists what the tests loaded")
        editOrphan(project)

        // Without the setting the map is read but no plain JUnit 4 class is left out.
        val everything = selectLib(project)
        assertContains(everything, "Running dev.demo.lib.GreeterTest")
        assertFalse("selection leaves out whole classes" in everything)

        val narrowed = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", "-Dyoriwake.narrowPlainRunners",
        ).succeeded().output
        assertContains(narrowed, "runs plain JUnit 4, so selection leaves out whole classes")
        assertContains(narrowed, "Tests run: 0, Failures: 0, Errors: 0, Skipped: 0")
        assertFalse(Regex("""Tests run: [1-9]""").containsMatchIn(narrowed), narrowed)

        // Explain and the query answer what each of those two runs did.
        fun ask(goal: String, vararg flags: String): String =
            FunctionalMaven.run(maven, project, "test-compile", "yoriwake:$goal", "-pl", "lib", "-Dyoriwake.base=HEAD~1", *flags)
                .succeeded().output
        assertContains(ask("explain"), "does not run on the JUnit Platform, so a selecting run runs every test")
        assertContains(ask("explain", "-Dyoriwake.narrowPlainRunners"), "would run 0 of")
        ask("query")
        val query = File(libMap(project), "query.json")
        assertContains(query.readText(), "\"run\": \"everything\"")
        ask("query", "-Dyoriwake.narrowPlainRunners")
        assertFalse("\"run\": \"everything\"" in query.readText(), query.readText())
    }

    @Test
    fun `a dependsOn entry scoped to a plain JUnit 4 class runs it, and no other class, when its glob matches`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "pom.xml").edit {
            it.replace(
                "<extensions>true</extensions>",
                // pathIgnore keeps the path from running every test; dependsOn still selects by it.
                "<extensions>true</extensions><configuration><narrowPlainRunners>true</narrowPlainRunners>" +
                    "<pathIgnore><path>lib/fixtures/**</path></pathIgnore>" +
                    "<dependsOn><entry>default-test=fixtures/**{dev.demo.lib.GreeterTest}</entry></dependsOn></configuration>",
            )
        }
        onJUnit4Alone(project)
        val data = File(project, "lib/fixtures/data.json").also { it.parentFile.mkdirs() }
        data.writeText("{}\n")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a fixture file")
        capture(project).succeeded()
        data.writeText("{ \"a\": 1 }\n")
        git(project, "commit", "-q", "-am", "an edit of the fixture file")

        val output = selectLib(project)

        assertContains(output, "runs plain JUnit 4, so selection leaves out whole classes")
        // Surefire names a class left out too, with no test run.
        assertContains(output, Regex("""Tests run: 1, .* in dev\.demo\.lib\.GreeterTest"""))
        assertContains(output, Regex("""Tests run: 0, .* in dev\.demo\.lib\.CounterTest"""))
        val rows = File(libMap(project), "decisions.tsv").readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split("\t") }
        assertEquals("DECLARES_CHANGED_PATH", rows.single { "GreeterTest" in it[0] }[2], rows.toString())
        assertEquals("SKIPPED", rows.single { "CounterTest" in it[0] }[2], rows.toString())
        assertFalse("matched NO test" in output, output)
    }

    @Test
    fun `a new test class runs the test that lists the test classes, and no test of another fork`(@TempDir dir: File) {
        val naming = "lib/src/test/java/dev/demo/lib/NamingTest.java" to """
            package dev.demo.lib;
            import java.nio.file.*;
            class NamingTest {
                @org.junit.jupiter.api.Test void everyTestClassIsNamedTest() throws Exception {
                    try (var files = Files.walk(Path.of("target/test-classes"))) {
                        org.junit.jupiter.api.Assertions.assertTrue(files.noneMatch(file -> file.endsWith("PeekCheck.class")));
                    }
                }
            }
        """.trimIndent() + "\n"
        val project = committed(dir, "<reuseForks>false</reuseForks><includes><include>**/*Test.java</include><include>**/*Check.java</include></includes>", naming)
        capture(project).succeeded()
        File(project, "lib/src/test/java/dev/demo/lib/PeekCheck.java").writeText(
            "package dev.demo.lib;\nclass PeekCheck {\n    private static final int ONE = 1;\n" +
                "    @org.junit.jupiter.api.Test void one() { org.junit.jupiter.api.Assertions.assertEquals(1, ONE); }\n}\n",
        )
        git(project, "add", ".")
        editOrphan(project)

        val selecting = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")

        assertContains(selecting.output, "Running dev.demo.lib.NamingTest")
        assertContains(selecting.output, "a test JVM listed")
        assertFalse("Running dev.demo.lib.CounterTest" in selecting.output, selecting.output)
    }

    /** Records the demo with [target] and [files], each test class in a fork of its own, applies [change] and runs with selection. */
    private fun afterChange(dir: File, target: Pair<String, String>, vararg files: Pair<String, String>, change: (File) -> Unit): String {
        val project = committed(dir, "<reuseForks>false</reuseForks><includes><include>**/*Test.java</include><include>**/*Check.java</include></includes>", target, *files)
        capture(project).succeeded()
        change(project)
        git(project, "add", ".")
        editOrphan(project)
        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1").output
        assertFalse("Running dev.demo.lib.CounterTest" in output, output)
        return output
    }

    private fun test(name: String, body: String) = "lib/src/test/java/dev/demo/lib/$name.java" to
        "package dev.demo.lib;\nimport java.nio.file.*;\nclass $name {\n    @org.junit.jupiter.api.Test void runs() throws Exception {\n$body\n    }\n}\n"

    private fun walks(directory: String, condition: String) = test(
        "WalkTest",
        "        try (var files = Files.walk(Path.of(\"$directory\"))) {\n" +
            "            org.junit.jupiter.api.Assertions.assertTrue(files.$condition);\n        }",
    )

    @Test
    fun `a main class moved to the test sources runs the test that lists the main classes`(@TempDir dir: File) {
        val body = "package dev.demo.lib;\npublic class Fixture { public int one() { return 1; } }\n"
        val moved = "lib/src/main/java/dev/demo/lib/Fixture.java" to body

        val output = afterChange(
            dir, walks("target/classes", "anyMatch(file -> file.endsWith(\"Fixture.class\"))"), moved, test("UsesFixtureTest", "        new Fixture().one();"),
        ) {
            File(it, moved.first).delete()
            File(it, "lib/src/test/java/dev/demo/lib/Fixture.java").writeText(body)
        }

        assertContains(output, "Running dev.demo.lib.WalkTest")
    }

    @Test
    fun `a held test class split into a file of its own runs the test that lists the test sources`(@TempDir dir: File) {
        val second = "class PeekCheck { @org.junit.jupiter.api.Test void runs() {} }\n"
        val pair = test("PairTest", "")

        val output = afterChange(dir, walks("src/test/java", "noneMatch(file -> file.endsWith(\"PeekCheck.java\"))"), pair.first to pair.second + second) {
            File(it, pair.first).writeText(pair.second)
            File(it, "lib/src/test/java/dev/demo/lib/PeekCheck.java").writeText("package dev.demo.lib;\n$second")
        }

        assertContains(output, "Running dev.demo.lib.WalkTest")
    }

    @Test
    fun `a deleted test class runs the test that found its class file as a resource`(@TempDir dir: File) {
        val gone = test("GoneTest", "")

        val output = afterChange(
            dir, test("FindsTest", "        org.junit.jupiter.api.Assertions.assertNotNull(getClass().getResource(\"Gone\" + \"Test.class\".trim()));"), gone,
        ) { File(it, gone.first).delete() }

        assertContains(output, "Running dev.demo.lib.FindsTest")
    }
}
