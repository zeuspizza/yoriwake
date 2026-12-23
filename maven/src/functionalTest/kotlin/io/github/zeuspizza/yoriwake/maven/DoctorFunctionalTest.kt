package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `mvn yoriwake:doctor`: what yoriwake will make of each execution, before and after a recording run. */
class DoctorFunctionalTest {

    private val maven = FunctionalMaven.MATRIX[1]

    private val parallel = "<properties><configurationParameters>junit.jupiter.execution.parallel.enabled=true\n" +
        "junit.jupiter.execution.parallel.mode.default=concurrent</configurationParameters></properties>"

    private fun git(project: File, vararg arguments: String): String {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
        return output.trim()
    }

    private fun File.edit(transform: (String) -> String) = writeText(transform(readText()))

    /** The demo, `lib`'s Surefire configured as [surefire], with [extra] files, committed. */
    private fun committed(dir: File, surefire: String = "", vararg extra: Pair<String, String>): File =
        FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
            if (surefire.isNotEmpty()) {
                File(project, "lib/pom.xml").edit {
                    it.replace(
                        "<artifactId>lib</artifactId>",
                        "<artifactId>lib</artifactId>\n  <build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                            "<configuration>$surefire</configuration></plugin></plugins></build>",
                    )
                }
            }
            extra.forEach { (path, text) -> File(project, path).apply { parentFile.mkdirs() }.writeText(text) }
            File(project, ".gitignore").writeText("target/\n")
            git(project, "init", "-q")
            git(project, "add", ".")
            git(project, "commit", "-q", "-m", "demo")
        }

    private fun libMap(project: File): File =
        File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-maven-surefire-plugin-default-test-") }

    @Test
    fun `a parallel suite is named before any test runs, its opt-in only among the opt-ins`(@TempDir dir: File) {
        val project = committed(dir, parallel)

        val output = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib").succeeded().output

        assertFalse("Tests run:" in output, output)
        val lib = output.substringAfter("[yoriwake] lib surefire:test (default-test)")
        assertContains(lib, "in-JVM parallel execution is enabled via")
        val optIns = lib.indexOf("Opt-ins that run fewer tests")
        assertTrue(optIns > 0, lib)
        assertTrue(lib.indexOf("-Dyoriwake.recordSequentially") > optIns, "recordSequentially appears before the opt-ins block")
        assertFalse("narrowPlainRunners" in lib, lib)
        assertContains(File(libMap(project), "doctor.json").readText(), """"token": "in-jvm-parallelism"""")
    }

    @Test
    fun `after a recording run the doctor adds the map's findings and leaves the map as it was`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        val map = libMap(project)
        fun mapFiles() = map.walkTopDown().filter(File::isFile).filter { it.name != "doctor.json" }
            .associate { it.relativeTo(map).path to it.readBytes().toList() }
        val before = mapFiles()

        val output = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib").succeeded().output

        assertEquals(before, mapFiles(), "the doctor changed the map")
        assertFalse("Tests run:" in output, output)
        assertContains(output, "a change to one class reaches a median")
        assertContains(File(map, "doctor.json").readText(), """"token": "one-class-width"""")
    }

    @Test
    fun `an execution the run declines is named as declined, never as supported`(@TempDir dir: File) {
        val project = committed(dir, "<forkCount>0</forkCount>")

        FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib").succeeded()

        val json = File(libMap(project), "doctor.json").readText()
        assertContains(json, """"token": "scope-not-applied"""")
        assertContains(json, "forkCount=0 runs the tests inside Maven's own JVM")
        assertFalse(""""token": "supported"""" in json, json)
    }

    @Test
    fun `an untracked file is named as forcing, an edited source as a tracked edit, and uncompiled parallelism as not checked`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "fixture-data.txt").writeText("read by no one\n")
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").appendText("\n// edited\n")

        val output = FunctionalMaven.run(maven, project, "yoriwake:doctor", "-pl", "lib").succeeded().output

        assertContains(output, "fixture-data.txt")
        val json = File(libMap(project), "doctor.json").readText()
        assertContains(json, """"token": "forcing-path"""")
        assertContains(json, "1 tracked path differs from the base")
        assertContains(output, "the test resources are not compiled yet")
        assertFalse("no in-JVM parallelism enabled" in output, output)
    }

    @Test
    fun `the build section prints once, and a workflow that runs Maven without caching the map is named`(@TempDir dir: File) {
        val project = committed(
            dir, "",
            ".github/workflows/ci.yml" to "on: push\njobs:\n  test:\n    steps:\n      - run: ./mvnw verify\n",
        )

        val output = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor").succeeded().output

        assertEquals(1, Regex("""\[yoriwake] Build$""", RegexOption.MULTILINE).findAll(output).count(), output)
        assertContains(output, "Maven ")
        assertContains(output, ".github/workflows/ci.yml runs the build and no step caches .yoriwake")
        assertFalse("zeuspizza/yoriwake-action" in output, output)
        assertContains(output, "[yoriwake] lib surefire:test (default-test)")
        assertContains(output, "[yoriwake] app surefire:test (default-test)")
    }

    @Test
    fun `without a replay the doctor names the Maven command that runs one, and the quick checks still run`(@TempDir dir: File) {
        val project = committed(dir)

        val output = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib").succeeded().output

        assertFalse("Tests run:" in output, output)
        assertContains(output, "mvn package -DskipTests yoriwake:doctor -Dyoriwake.replay")
        assertFalse("Gradle-only" in output, output)
        assertContains(output, "[yoriwake] lib surefire:test (default-test)")
    }

    private val nodeIdTest = "lib/src/test/java/dev/demo/lib/NodeTest.java" to """
        package dev.demo.lib;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class NodeTest {
            static final String nodeId = "n-1";
            @Test void named() { assertEquals("n-1", nodeId); }
        }
    """.trimIndent()

    @Test
    fun `the settings that close a gap the reactor shows are offered as Maven lines, and only until set`(@TempDir dir: File) {
        val project = committed(
            dir, "", nodeIdTest, "web-ui/package.json" to "{}\n", "web-ui/index.js" to "x\n",
            // Names another module's directory, as a test joining a path to it from single names does.
            "lib/src/test/java/dev/demo/lib/ModpPathTest.java" to
                "package dev.demo.lib;\nclass ModpPathTest { static final String DIR = \"modp\"; }\n",
            ".github/workflows/ci.yml" to "on: [push, pull_request]\njobs:\n  test:\n    steps:\n      - uses: actions/cache@v4\n" +
                "        with:\n          path: .yoriwake\n      - run: mvn verify\n",
        )

        val output = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib").succeeded().output

        val lib = output.substringAfter("[yoriwake] lib surefire:test (default-test)")
        assertContains(lib, "Settings that close a known gap")
        assertContains(lib, "web-ui/ is a Node project the defaults leave out")
        assertContains(lib, "<pathIgnoreNodeStrict>true</pathIgnoreNodeStrict>")
        assertContains(lib, "<otherModulesStrict>true</otherModulesStrict>")
        assertContains(lib, "Or set <strict>true</strict> in the yoriwake plugin's <configuration> in the parent POM")
        assertContains(File(project, ".yoriwake/doctor.json").readText(), "\"line\": \"<strict>true</strict>\"")
        assertContains(output, "trustedMaps closes a gap")
        assertContains(File(libMap(project), "doctor.json").readText(), "\"gap\": \"node-script-reads\"")
        assertContains(File(project, ".yoriwake/doctor.json").readText(), "\"gap\": \"restored-map-unvetted\"")

        File(project, "pom.xml").edit {
            it.replace(
                "<extensions>true</extensions>",
                "<extensions>true</extensions>\n        <configuration><pathIgnoreNodeStrict>true</pathIgnoreNodeStrict></configuration>",
            )
        }
        val set = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib").succeeded().output
        assertFalse("pathIgnoreNodeStrict closes a gap" in set, set)
    }

    @Test
    fun `ideStateStrict is offered once a map shows a test reading a committed IDE file`(@TempDir dir: File) {
        val readsStyle = "lib/src/test/java/dev/demo/lib/StyleTest.java" to """
            package dev.demo.lib;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import org.junit.jupiter.api.Test;
            class StyleTest { @Test void reads() throws Exception { Files.readString(Path.of("../.idea/codeStyles/Project.xml")); } }
        """.trimIndent()
        val project = committed(dir, "", readsStyle, ".idea/codeStyles/Project.xml" to "<style/>\n")
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()

        val output = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib").succeeded().output

        assertContains(output, "ideStateStrict closes a gap")
        assertContains(output, "<ideStateStrict>true</ideStateStrict>")
    }

    @Test
    fun `the settings that widen the environment compared are each offered on what the module shows`(@TempDir dir: File) {
        val reads = "lib/src/test/java/dev/demo/lib/ModeTest.java" to """
            package dev.demo.lib;
            import org.junit.jupiter.api.Test;
            class ModeTest { @Test void reads() { System.getenv("DB_MODE"); } }
        """.trimIndent()
        val project = committed(dir, "", reads)
        File(project, "lib/pom.xml").let { pom ->
            pom.writeText(pom.readText().replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId><build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                    "<configuration><argLine>@{argLine} -Xss3m</argLine></configuration></plugin></plugins></build>",
            ))
        }
        val untold = mapOf("TZ" to "", "JAVA_TOOL_OPTIONS" to "")
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", environment = untold).succeeded()

        val output = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib", environment = untold).succeeded().output

        listOf("jvmArgumentsStrict", "zoneAndLocaleStrict", "environmentReadsStrict").forEach { assertContains(output, "$it closes a gap") }
        assertContains(output, "-Xss3m")
        assertFalse("doFirstEnvironmentStrict" in output, output)
    }

    @Test
    fun `lineEndingsStrict is offered for the resources git checks out with other line endings`(@TempDir dir: File) {
        val expected = "lib/src/test/resources/expected.txt"
        val project = committed(dir, "", expected to "one\ntwo\n", "modp/src/main/resources/elsewhere.txt" to "one\n")
        git(project, "config", "core.autocrlf", "true")
        listOf(expected, "modp/src/main/resources/elsewhere.txt").forEach { File(project, it).delete() }
        git(project, "checkout", "--", ".")

        val output = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib").succeeded().output

        assertContains(output, "lineEndingsStrict closes a gap")
        assertContains(output, expected)
        assertFalse("elsewhere.txt" in output, output)
        assertContains(output, "<lineEndingsStrict>true</lineEndingsStrict>")
    }

    @Test
    fun `the root doctor json lists every module's gap once, with the executions that showed it`(@TempDir dir: File) {
        val project = committed(dir, "", nodeIdTest, "samples/other/pom.xml" to "<project/>\n", "web-ui/package.json" to "{}\n")

        val output = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor").succeeded().output

        assertEquals(1, Regex("doctor --interactive").findAll(output).count(), output)
        val root = File(project, ".yoriwake/doctor.json").readText()
        assertContains(root, "\"gap\": \"node-script-reads\"")
        assertContains(root, "\"gap\": \"nested-build-run\"")
        assertContains(root, "app surefire:test (default-test), ")
        // The Node project, the nested build, another module whose name a class holds, and the machine's zone and locale.
        assertEquals(4, Regex("\"token\": \"closes-gap\"").findAll(root).count(), root)
        assertContains(root, "\"gap\": \"other-module-reads\"")
    }

    @Test
    fun `commits that change only a module off an execution's classpath are counted for it, not for the module's own`(@TempDir dir: File) {
        val project = committed(dir)
        repeat(2) { n ->
            File(project, "app/src/main/java/dev/demo/app/Extra$n.java").apply { parentFile.mkdirs() }
                .writeText("package dev.demo.app;\nclass Extra$n {}\n")
            git(project, "add", ".")
            git(project, "commit", "-q", "-m", "app $n")
        }

        val output = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib,app").succeeded().output

        val lib = output.substringAfter("[yoriwake] lib surefire:test (default-test)").substringBefore("[yoriwake] app ")
        assertContains(lib, "up to 2 of 3 commits (last 3 commits; fewer than 50 in history) change only modules lib surefire:test (default-test) does not run with")
        val app = output.substringAfter("[yoriwake] app surefire:test (default-test)")
        assertFalse("does not run with" in app, app)
    }

    @Test
    fun `with gap history an offered setting says how often its case came up, and the root file carries it`(@TempDir dir: File) {
        val project = committed(dir, "", nodeIdTest, "web-ui/package.json" to "{}\n", "web-ui/index.js" to "x\n")
        File(project, "web-ui/index.js").appendText("y\n")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "web-ui")

        val output = FunctionalMaven.run(
            maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib", "-Dyoriwake.doctor.gapHistory",
        ).succeeded().output

        val lib = output.substringAfter("[yoriwake] lib surefire:test (default-test)")
        assertContains(lib, "history: came up in 2 of 2 commits (last 2 commits; fewer than 50 in history)")
        assertContains(lib, "history: advice: enable")
        assertContains(File(project, ".yoriwake/doctor.json").readText(), "\"advice\": \"enable\"")
        val plain = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib").succeeded().output
        assertFalse("came up in" in plain, plain)
    }
}
