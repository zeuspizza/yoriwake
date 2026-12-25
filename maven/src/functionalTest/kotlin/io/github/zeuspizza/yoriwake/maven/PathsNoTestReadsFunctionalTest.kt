package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

/**
 * `<pathIgnore>` and its defaults on Maven: a change to only paths no test reads runs nothing
 * extra, a path a test read at capture still runs that test, and what compiles or builds stays.
 * With them the deprecated `<notReadByTests>`, and `<dependsOn>`: paths an execution's tests
 * depend on where coverage cannot see.
 */
class PathsNoTestReadsFunctionalTest {

    private val maven = FunctionalMaven.MATRIX[1]

    private fun git(project: File, vararg arguments: String): String {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
        return output.trim()
    }

    private fun write(project: File, path: String, text: String) =
        File(project, path).apply { parentFile.mkdirs() }.writeText(text)

    /**
     * The demo with documentation and CI configuration beside it, the plugin given [configuration],
     * [files] added, committed, and lib captured.
     */
    private fun captured(dir: File, configuration: String = "", vararg files: Pair<String, String>): File =
        FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
            File(project, ".gitignore").writeText("target/\n")
            write(project, "CHANGES.md", "# Changes\n")
            write(project, "docs/guide.md", "# Guide\n")
            write(project, ".github/workflows/ci.yml", "on: push\n")
            files.forEach { (path, text) -> write(project, path, text) }
            if (configuration.isNotEmpty()) {
                File(project, "pom.xml").apply {
                    writeText(
                        readText().replace(
                            "<extensions>true</extensions>\n      </plugin>",
                            "<extensions>true</extensions>\n        <configuration>$configuration</configuration>\n      </plugin>",
                        )
                    )
                }
            }
            git(project, "init", "-q")
            git(project, "add", ".")
            git(project, "commit", "-q", "-m", "demo")
            FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        }

    private fun selecting(project: File, vararg extra: String): String =
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD", *extra).succeeded().output

    private fun mapDir(project: File) =
        File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }

    /** The run notes across every test JVM's decision record. */
    private fun notes(project: File): Map<String, String> =
        mapDir(project).listFiles { file -> file.name.startsWith("decisions.tsv") }.orEmpty()
            .flatMap { it.readLines() }.filter { it.startsWith("#!") }
            .associate { line -> line.removePrefix("#!").split("\t", limit = 2).let { it[0] to it.getOrElse(1) { "" } } }

    private fun ran(output: String): Set<String> =
        Regex("Running (dev\\.demo\\.lib\\.\\w+)").findAll(output).map { it.groupValues[1] }.toSet()

    private val docsTest = "lib/src/test/java/dev/demo/lib/DocsTest.java" to """
        package dev.demo.lib;
        import java.nio.file.Files;
        import java.nio.file.Path;
        import org.junit.jupiter.api.Test;
        class DocsTest {
            @Test void reads() throws Exception {
                try (var files = Files.list(Path.of("../docs"))) {
                    for (var f : (Iterable<Path>) files::iterator) if (f.toString().endsWith(".txt")) Files.readString(f);
                }
            }
        }
    """.trimIndent()

    @Test
    fun `with nothing set a change to documentation and CI configuration only runs nothing extra`(@TempDir dir: File) {
        val project = captured(dir)
        write(project, "README.md", "# Demo, again\n")
        write(project, "CHANGES.md", "# Changes, again\n")
        write(project, "docs/guide.md", "# Guide, again\n")
        write(project, ".github/workflows/ci.yml", "on: pull_request\n")

        val output = selecting(project)

        assertEquals(emptySet(), ran(output), output)
        assertEquals("narrowed", notes(project)["outcome"], output)
        assertEquals("4", notes(project)["paths-ignored"], output)
        assertContains(
            output,
            "pathIgnore left out 4 changed paths (1 by 'default:.github/', 1 by 'default:**/*.md', " +
                "1 by 'default:**/README*', 1 by 'default:docs/'): .github/workflows/ci.yml, CHANGES.md, README.md, docs/guide.md",
        )

        val explained = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:explain", "-pl", "lib", "-Dyoriwake.base=HEAD")
            .succeeded().output
        val explanation = File(mapDir(project), "explain.json").readText()
        assertContains(explanation, """{ "path": "docs/guide.md", "entry": "docs/", "evidence": "not-read", "default": true }""", message = explained)
        assertContains(explanation, """"fullRun": false""", message = explained)
    }

    @Test
    fun `a change inside a build no reactor module holds, and to the release notes, runs nothing extra`(@TempDir dir: File) {
        val standalone = "<project><modelVersion>4.0.0</modelVersion><groupId>x</groupId><artifactId>examples</artifactId><version>1</version></project>\n"
        val project = captured(
            dir, "", "examples/pom.xml" to standalone, "examples/infrastructure/shared.yaml" to "stack: one\n",
            "RELEASE_NOTES.txt" to "1.0\n",
        )
        write(project, "examples/pom.xml", standalone.replace("<version>1</version>", "<version>2</version>"))
        write(project, "examples/infrastructure/shared.yaml", "stack: two\n")
        write(project, "RELEASE_NOTES.txt", "1.1\n")

        val output = selecting(project)

        assertEquals(emptySet(), ran(output), output)
        assertContains(output, "pathIgnore left out 3 changed paths (1 by 'default:**/RELEASE_NOTES*', 2 by 'default:nested-build')")
        assertContains(output, "examples holds a build of its own")
    }

    @Test
    fun `a test class naming node keeps a Node project's change only with pathIgnoreNodeStrict`(@TempDir dir: File) {
        val runsNode = "lib/src/test/java/dev/demo/lib/UiScriptTest.java" to """
            package dev.demo.lib;
            import org.junit.jupiter.api.Test;
            class UiScriptTest { @Test void builds() { new ProcessBuilder("node", "check.js"); } }
        """.trimIndent()
        listOf(false, true).forEach { strict ->
            val project = captured(
                File(dir, "strict-$strict"), "<pathIgnoreNodeStrict>$strict</pathIgnoreNodeStrict>",
                "ui/package.json" to "{}\n", "ui/lint.js" to "1\n", runsNode,
            )
            write(project, "ui/lint.js", "2\n")

            val output = selecting(project)

            if (strict) {
                assertContains(output, "pathIgnore entry 'default:node-project' matches ui/lint.js, which stays in the change set (named-in-classes)")
                assertEquals("unmappable-paths", notes(project)["full-run-kind"], output)
            } else {
                assertEquals(emptySet(), ran(output), output)
                assertContains(output, "pathIgnore left out 1 changed paths (1 by 'default:node-project'): ui/lint.js")
            }
        }
    }

    @Test
    fun `a Node project whose directory's name holds a blank stays where the tests are handed it`(@TempDir dir: File) {
        val project = captured(dir, "", "web ui/package.json" to "{}\n", "web ui/lint.js" to "1\n")
        write(project, "web ui/lint.js", "2\n")

        assertContains(selecting(project), "pathIgnore left out 1 changed paths (1 by 'default:node-project'): web ui/lint.js")
        write(project, "web ui/lint.js", "1\n")
        // As Maven names the checkout: macOS reaches its temporary directory through a link.
        val handed = "-Dui=[${File(project, "web ui/dist").canonicalPath}]"
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", handed).succeeded()
        write(project, "web ui/lint.js", "2\n")
        assertContains(
            selecting(project, handed),
            "pathIgnore entry 'default:node-project' matches web ui/lint.js, which stays in the change set (handed-to-tests)",
        )
    }

    @Test
    fun `with testWrittenPathsUnread a log another module's tests append to runs only the changed class's tests`(@TempDir dir: File) {
        // The log's name comes from a resource: a literal in a test class would keep the file.
        val writer = """
            package dev.demo.app;
            import java.io.File;
            import java.io.FileOutputStream;
            import java.io.InputStream;
            import java.util.Properties;
            import org.junit.jupiter.api.Test;
            class WritesLogTest {
                @Test void logs() throws Exception {
                    Properties names = new Properties();
                    try (InputStream in = getClass().getResourceAsStream("/log.properties")) { names.load(in); }
                    File file = new File(names.getProperty("file"));
                    file.getParentFile().mkdirs();
                    try (FileOutputStream out = new FileOutputStream(file, true)) { out.write('x'); }
                }
            }
        """.trimIndent()
        val project = captured(
            dir, "<testWrittenPathsUnread>true</testWrittenPathsUnread>",
            "app/logs/.gitignore" to "*\n",
            "app/src/test/resources/log.properties" to "file=logs/app.log\n",
            "app/src/test/java/dev/demo/app/WritesLogTest.java" to writer,
            "lib/src/main/java/dev/demo/lib/Zed.java" to "package dev.demo.lib;\npublic class Zed { public int one() { return 1; } }\n",
            "lib/src/test/java/dev/demo/lib/ZedTest.java" to
                "package dev.demo.lib;\nclass ZedTest { @org.junit.jupiter.api.Test void one() { org.junit.jupiter.api.Assertions.assertEquals(1, new Zed().one()); } }\n",
        )
        // Alphabetical, so ZedTest runs last and nothing before it sees Zed change.
        val reactor = arrayOf("verify", "-pl", "lib,app", "-Dsurefire.runOrder=alphabetical")
        // Twice, so lib, tested before app writes the log, has seen it too.
        repeat(2) { FunctionalMaven.run(maven, project, *reactor).succeeded() }
        write(project, "lib/src/main/java/dev/demo/lib/Zed.java", "package dev.demo.lib;\npublic class Zed { public int one() { return 2 - 1; } }\n")
        val doctor = FunctionalMaven.run(
            maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib,app", "-Dyoriwake.base=HEAD", "-Dyoriwake.testWrittenPathsUnread=false",
        ).succeeded().output
        assertContains(doctor, "testWrittenPathsUnread narrows: ")
        assertContains(doctor, "app/logs/app.log")
        fun select(vararg extra: String): Pair<Set<String>, String> {
            val output = FunctionalMaven.run(maven, project, *reactor, "-Dyoriwake.select", "-Dyoriwake.base=HEAD", *extra).succeeded().output
            return Regex("Running dev\\.demo\\.(\\w+\\.\\w+)").findAll(output).map { it.groupValues[1] }.toSet() to output
        }

        val (ran, output) = select()
        assertEquals(setOf("lib.ZedTest"), ran, output)
        assertContains(output, "pathIgnore left out 1 changed paths (1 by 'default:untracked-unread'): app/logs/app.log")

        File(project, "app/logs/app.log").delete()
        val (withoutTheLog, fresh) = select()
        assertEquals(setOf("lib.ZedTest"), withoutTheLog, fresh)

        val (all, off) = select("-Dyoriwake.testWrittenPathsUnread=false")
        assertEquals(setOf("lib.CounterTest", "lib.GreeterTest", "lib.ZedTest", "app.AppTest", "app.WritesLogTest"), all, off)
    }

    @Test
    fun `with looseSourcesUnread a changed script in no source root runs nothing, unless a POM names its directory`(@TempDir dir: File) {
        val launcher = ".jbang/Launcher.java"
        val project = captured(File(dir, "loose"), "<looseSourcesUnread>true</looseSourcesUnread>", launcher to "class Launcher {}\n")
        write(project, launcher, "class Launcher { int two; }\n")

        val doctor = FunctionalMaven.run(
            maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib", "-Dyoriwake.base=HEAD", "-Dyoriwake.looseSourcesUnread=false",
        ).succeeded().output
        assertContains(doctor, "looseSourcesUnread narrows: ")
        assertContains(doctor, launcher)
        val output = selecting(project)
        assertEquals(emptySet(), ran(output), output)
        assertContains(output, "pathIgnore left out 1 changed paths (1 by 'default:loose-source'): $launcher")

        val off = selecting(project, "-Dyoriwake.looseSourcesUnread=false")
        assertEquals(setOf("dev.demo.lib.CounterTest", "dev.demo.lib.GreeterTest"), ran(off), off)

        val named = captured(
            File(dir, "named"), "<looseSourcesUnread>true</looseSourcesUnread><!-- formats .jbang -->", launcher to "class Launcher {}\n",
        )
        write(named, launcher, "class Launcher { int two; }\n")
        val kept = selecting(named)
        assertEquals(setOf("dev.demo.lib.CounterTest", "dev.demo.lib.GreeterTest"), ran(kept), kept)
        assertContains(kept, "pathIgnore entry 'default:loose-source' matches $launcher, which stays in the change set (named-in-build)")
    }

    @Test
    fun `strict keeps a Node project's change, and a setting the module gives leaves it out`(@TempDir dir: File) {
        val runsNode = "lib/src/test/java/dev/demo/lib/UiScriptTest.java" to """
            package dev.demo.lib;
            import org.junit.jupiter.api.Test;
            class UiScriptTest { @Test void builds() { new ProcessBuilder("node", "check.js"); } }
        """.trimIndent()
        val explicit = "<pathIgnoreDefaults>true</pathIgnoreDefaults><pathIgnoreNodeStrict>false</pathIgnoreNodeStrict>"
        listOf("strict" to "", "explicit" to explicit).forEach { (case, configuration) ->
            val project = captured(File(dir, case), configuration, "ui/package.json" to "{}\n", "ui/lint.js" to "1\n", runsNode)
            write(project, "ui/lint.js", "2\n")

            val output = selecting(project, *FunctionalMaven.STRICT_AFTER_PLAIN_RECORDING)

            if (case == "strict") {
                assertContains(ran(output), "dev.demo.lib.UiScriptTest", "$case: $output")
            } else {
                assertEquals(emptySet(), ran(output), "$case: $output")
                assertContains(output, "1 by 'default:node-project'", message = case)
            }
        }
    }

    @Test
    fun `a committed IDE file a test reads is no change, and one like any other under ideStateStrict`(@TempDir dir: File) {
        val readsStyle = "lib/src/test/java/dev/demo/lib/StyleTest.java" to """
            package dev.demo.lib;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import org.junit.jupiter.api.Test;
            class StyleTest { @Test void reads() throws Exception { Files.readString(Path.of("../.idea/codeStyles/Project.xml")); } }
        """.trimIndent()
        val style = ".idea/codeStyles/Project.xml"
        val project = captured(dir, "", style to "<style/>\n", readsStyle)
        write(project, style, "<style indent=\"2\"/>\n")

        val default = selecting(project)
        assertEquals(emptySet(), ran(default), default)
        assertContains(default, "1 an IDE's state")

        val strict = selecting(project, "-Dyoriwake.ideStateStrict")
        assertContains(ran(strict), "dev.demo.lib.StyleTest", strict)
        assertFalse("an IDE's state" in strict, strict)
    }

    @Test
    fun `with the defaults turned off a change to documentation forces as before`(@TempDir dir: File) {
        val project = captured(dir, "<pathIgnoreDefaults>false</pathIgnoreDefaults>")
        write(project, "docs/guide.md", "# Guide, again\n")

        val output = selecting(project)

        assertEquals(setOf("dev.demo.lib.GreeterTest", "dev.demo.lib.CounterTest"), ran(output), output)
        assertFalse("pathIgnore left out" in output, output)
        assertContains(output, "List \"docs/guide.md\" in pathIgnore if no test or build step reads it.")
    }

    @Test
    fun `a change to declared paths only runs nothing extra and names each path`(@TempDir dir: File) {
        val project = captured(dir, "<pathIgnore><path>notes/**</path></pathIgnore>", "notes/plan.txt" to "plan\n")
        write(project, "notes/plan.txt", "plan, again\n")
        write(project, "notes/new.txt", "untracked\n")

        val output = selecting(project)

        assertEquals(emptySet(), ran(output), output)
        assertContains(output, "pathIgnore left out 2 changed paths (2 by 'notes/**'): notes/new.txt, notes/plan.txt")
    }

    @Test
    fun `a test that read a declared path at capture runs`(@TempDir dir: File) {
        val project = captured(dir, "", "docs/data.txt" to "data\n", docsTest)
        write(project, "docs/data.txt", "data, again\n")

        val output = selecting(project)

        assertContains(ran(output), "dev.demo.lib.DocsTest", output)
        assertContains(output, "docs/data.txt was read at capture")
    }

    @Test
    fun `a declared file under src no module declares as a root runs nothing extra, one in a resource directory stays`(
        @TempDir dir: File,
    ) {
        val project = captured(
            dir, "<pathIgnore><path>**/changes.xml</path></pathIgnore>",
            "src/changes/changes.xml" to "<document/>\n", "lib/src/test/resources/changes.xml" to "<document/>\n",
        )
        write(project, "src/changes/changes.xml", "<document><release/></document>\n")

        val output = selecting(project)

        assertEquals(emptySet(), ran(output), output)
        assertContains(output, "pathIgnore left out 1 changed paths (1 by '**/changes.xml'): src/changes/changes.xml")

        write(project, "lib/src/test/resources/changes.xml", "<document><release/></document>\n")
        val resource = selecting(project)

        assertContains(
            resource,
            "pathIgnore entry '**/changes.xml' matches lib/src/test/resources/changes.xml, which stays in the change set (source-set)",
        )
    }

    @Test
    fun `a test that read a declared file under src at capture runs`(@TempDir dir: File) {
        val changesTest = "lib/src/test/java/dev/demo/lib/ChangesTest.java" to """
            package dev.demo.lib;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import org.junit.jupiter.api.Test;
            class ChangesTest {
                @Test void reads() throws Exception {
                    try (var files = Files.list(Path.of("../src/changes"))) {
                        for (var f : (Iterable<Path>) files::iterator) if (f.toString().endsWith(".xml")) Files.readString(f);
                    }
                }
            }
        """.trimIndent()
        val project = captured(
            dir, "<pathIgnore><path>src/changes/</path></pathIgnore>", "src/changes/changes.xml" to "<document/>\n", changesTest,
        )
        write(project, "src/changes/changes.xml", "<document><release/></document>\n")

        val output = selecting(project)

        assertContains(ran(output), "dev.demo.lib.ChangesTest", output)
        assertContains(output, "src/changes/changes.xml was read at capture")
    }

    @Test
    fun `a resource stamped on every build that stampedFiles declares runs no test that reads it`(@TempDir dir: File) {
        val pom = File(FunctionalMaven.demo, "lib/pom.xml").readText().replace(
            "<artifactId>lib</artifactId>",
            "<artifactId>lib</artifactId>\n" +
                "  <properties><maven.build.timestamp.format>yyyyMMddHHmmssSSS</maven.build.timestamp.format></properties>\n" +
                "  <build><resources><resource><directory>src/main/resources</directory><filtering>true</filtering></resource></resources>" +
                // First, so no changed class has loaded in its JVM when it runs, and only the stamp could select it.
                "<plugins><plugin><artifactId>maven-surefire-plugin</artifactId><configuration><runOrder>alphabetical</runOrder></configuration></plugin></plugins></build>",
        )
        val stampTest = "lib/src/test/java/dev/demo/lib/AaStampTest.java" to """
            package dev.demo.lib;
            import java.io.InputStream;
            import java.util.Properties;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertNotNull;
            class AaStampTest {
                @Test void reads() throws Exception {
                    Properties stamp = new Properties();
                    try (InputStream in = getClass().getResourceAsStream("/stamp.properties")) { stamp.load(in); }
                    assertNotNull(stamp.getProperty("built"));
                }
            }
        """.trimIndent()
        val project = captured(
            dir, "<stampedFiles><path>**/stamp.properties</path></stampedFiles>", "lib/pom.xml" to pom,
            "lib/src/main/resources/stamp.properties" to "built=\${maven.build.timestamp}\n", stampTest,
        )
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").apply {
            writeText(readText().replace("    public String greet", "    // Greets by name.\n    public String greet"))
        }

        val output = selecting(project)

        assertEquals(setOf("dev.demo.lib.GreeterTest"), ran(output), output)
        assertContains(output, "stampedFiles left out 1 changed file(s) of build output")
        assertContains(output, "lib/target/classes/stamp.properties")
        assertContains(output, "test(s) that read them when the map was captured do not run for them")
    }

    @Test
    fun `a declared pom stays in the change set as a build file`(@TempDir dir: File) {
        val project = captured(dir, "<pathIgnore><path>**/*.xml</path></pathIgnore>")
        // An edit to what Surefire runs with, which keeps the POM forcing.
        File(project, "lib/pom.xml").apply {
            writeText(readText().replace("<artifactId>lib</artifactId>", "<artifactId>lib</artifactId>\n  <properties><surefire.timeout>60</surefire.timeout></properties>"))
        }

        val output = selecting(project)

        assertContains(output, "pathIgnore entry '**/*.xml' matches lib/pom.xml, which stays in the change set (build-file)")
    }

    @Test
    fun `a file in a test resource directory outside src stays in the change set`(@TempDir dir: File) {
        val pom = File(FunctionalMaven.demo, "lib/pom.xml").readText().replace(
            "<artifactId>lib</artifactId>",
            "<artifactId>lib</artifactId>\n  <build><testResources><testResource><directory>testdata</directory></testResource></testResources></build>",
        )
        val project = captured(dir, "", "lib/pom.xml" to pom, "lib/testdata/notes.md" to "notes\n")
        write(project, "lib/testdata/notes.md", "notes, again\n")

        val output = selecting(project)

        assertContains(output, "pathIgnore entry 'default:**/*.md' matches lib/testdata/notes.md, which stays in the change set (source-set)")
    }

    @Test
    fun `a file a module copies from its own directory onto the classpath stays, and its other files do not`(@TempDir dir: File) {
        val pom = File(FunctionalMaven.demo, "lib/pom.xml").readText().replace(
            "<artifactId>lib</artifactId>",
            "<artifactId>lib</artifactId>\n  <build><resources><resource><directory>\${project.basedir}</directory>" +
                "<targetPath>META-INF</targetPath><includes><include>NOTES.md</include></includes></resource></resources></build>",
        )
        val project = captured(dir, "", "lib/pom.xml" to pom, "lib/NOTES.md" to "notes\n", "lib/README.md" to "# lib\n")
        write(project, "lib/NOTES.md", "notes, again\n")
        write(project, "lib/README.md", "# lib, again\n")

        val output = selecting(project)

        assertContains(output, "pathIgnore entry 'default:**/*.md' matches lib/NOTES.md, which stays in the change set (source-set)")
        assertContains(output, "pathIgnore left out 1 changed paths (1 by 'default:**/README*'): lib/README.md")
    }

    @Test
    fun `a declared clone a module copies files of onto the classpath stays`(@TempDir dir: File) {
        val pom = File(FunctionalMaven.demo, "lib/pom.xml").readText().replace(
            "<artifactId>lib</artifactId>",
            "<artifactId>lib</artifactId>\n  <build><resources><resource><directory>\${project.basedir}</directory>" +
                "<includes><include>conf/*.txt</include></includes></resource></resources></build>",
        )
        val project = captured(dir, "<pathIgnore><entry>lib/conf/</entry><entry>lib/data/</entry></pathIgnore>", "lib/pom.xml" to pom)
        // git lists a repository inside this one as its directory.
        for (clone in listOf("lib/conf", "lib/data")) {
            write(project, "$clone/mode.txt", "strict\n")
            git(File(project, clone), "init")
        }

        val output = selecting(project)

        assertContains(output, "matches lib/conf/, which stays in the change set (source-set)")
        assertContains(output, "pathIgnore left out 1 changed paths (1 by 'lib/data/'): lib/data/")
    }

    @Test
    fun `paths pathIgnore takes out are not counted towards largeChangeThreshold`(@TempDir dir: File) {
        val project = captured(dir, "<largeChangeThreshold>2</largeChangeThreshold>")
        write(project, "README.md", "# Demo, again\n")
        write(project, "CHANGES.md", "# Changes, again\n")
        write(project, "docs/guide.md", "# Guide, again\n")
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").apply {
            writeText(readText().replace("    public String greet", "    // Greets by name.\n    public String greet"))
        }

        val output = selecting(project)

        assertNotEquals("large-change", notes(project)["full-run-kind"], output)
        assertEquals(setOf("dev.demo.lib.GreeterTest"), ran(output), output)
    }

    /** The demo with the plugin given [configuration], committed, and nothing captured. */
    private fun configured(dir: File, configuration: String): File =
        FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
            File(project, "pom.xml").apply {
                writeText(
                    readText().replace(
                        "<extensions>true</extensions>\n      </plugin>",
                        "<extensions>true</extensions>\n        <configuration>$configuration</configuration>\n      </plugin>",
                    )
                )
            }
            git(project, "init", "-q")
            git(project, "add", ".")
            git(project, "commit", "-q", "-m", "demo")
        }

    @Test
    fun `an entry outside the grammar fails the build naming pathIgnore and the entry`(@TempDir dir: File) {
        val project = configured(dir, "<pathIgnore><path>!docs/**</path></pathIgnore>")

        val result = FunctionalMaven.run(maven, project, "verify", "-pl", "lib")

        assertNotEquals(0, result.exitCode, result.output)
        assertContains(result.output, "pathIgnore holds '!docs/**', which starts with `!`")
    }

    @Test
    fun `a changed file notReadByTests lists is no change, with a deprecation warning`(@TempDir dir: File) {
        val project = captured(dir, "<notReadByTests><path>notes/*</path></notReadByTests>", "notes/deep/plan.txt" to "plan\n")
        write(project, "notes/deep/plan.txt", "plan, again\n")

        val output = selecting(project)

        assertEquals(emptySet(), ran(output), output)
        assertEquals("narrowed", notes(project)["outcome"], output)
        assertContains(output, "lib: notReadByTests is deprecated and will be removed in a later release. Use pathIgnore")
    }

    @Test
    fun `paths notReadByTests lists are not counted towards largeChangeThreshold`(@TempDir dir: File) {
        val project = captured(
            dir, "<largeChangeThreshold>1</largeChangeThreshold><notReadByTests><path>notes/*</path></notReadByTests>",
            "notes/a.txt" to "a\n", "notes/b.txt" to "b\n",
        )
        write(project, "notes/a.txt", "a, again\n")
        write(project, "notes/b.txt", "b, again\n")

        val output = selecting(project)

        assertNotEquals("large-change", notes(project)["full-run-kind"], output)
        assertEquals(emptySet(), ran(output), output)
    }

    @Test
    fun `a path the pom-packaged root declares for an execution runs its module's execution in full`(@TempDir dir: File) {
        // In the root POM, so the module-relative glob resolves against lib, the module that inherits it.
        val project = captured(
            dir, "<dependsOn><entry>default-test=/docker/**</entry><entry>default-test=fixtures/**</entry></dependsOn>",
            "lib/fixtures/data.json" to "{}\n",
        )
        write(project, "lib/fixtures/data.json", "{ \"a\": 1 }\n")

        val output = selecting(project)

        assertEquals(setOf("dev.demo.lib.GreeterTest", "dev.demo.lib.CounterTest"), ran(output), output)
        assertEquals("declared-path-changed", notes(project)["refusal-kind"], output)
        assertContains(output, "lib/fixtures/data.json changed, which dependsOn declares every test of this task depends on (fixtures/**)")
        // Named, and not offered: pathIgnore would not stop a declared path running every test.
        assertContains(output, "1 changed tracked path coverage cannot see forces this run: lib/fixtures/data.json.")
        assertFalse("in pathIgnore" in output, output)

        val explained = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:explain", "-pl", "lib", "-Dyoriwake.base=HEAD")
            .succeeded().output
        assertContains(File(mapDir(project), "explain.json").readText(), """"refusalKind": "declared-path-changed"""", message = explained)
    }

    @Test
    fun `a dependsOn entry that matches no file is reported by a selecting run and by explain`(@TempDir dir: File) {
        val project = captured(
            dir, "<dependsOn><entry>default-test=/docker/compose.yml</entry><entry>default-test=/docker/compose.yaml</entry></dependsOn>",
            "docker/compose.yaml" to "services: {}\n",
        )
        write(project, "docs/guide.md", "# Guide, again\n")

        val output = selecting(project)

        assertContains(output, "[yoriwake] lib surefire:test (default-test): dependsOn entry '/docker/compose.yml' matches no file")
        assertEquals(1, Regex("matches no file").findAll(output).count(), output)

        val explained = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:explain", "-pl", "lib", "-Dyoriwake.base=HEAD")
            .succeeded().output
        assertContains(explained, "dependsOn entry '/docker/compose.yml' matches no file")
        assertContains(File(mapDir(project), "explain.json").readText(), """{ "kind": "dependsOn", "glob": "/docker/compose.yml" }""")
    }

    @Test
    fun `a dependsOn entry naming no execution of the build is unused and named`(@TempDir dir: File) {
        // As in a build of one module, or one without the profile that adds the execution.
        val project = configured(dir, "<dependsOn><entry>integration=/docker/**</entry></dependsOn>")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded().output

        assertContains(output, "dependsOn holds 'integration=/docker/**', whose id names no Surefire or Failsafe execution of this build")
    }

    @Test
    fun `a dependsOn entry that matches every path fails the build naming it`(@TempDir dir: File) {
        val project = configured(dir, "<dependsOn><entry>default-test=**</entry></dependsOn>")

        val result = FunctionalMaven.run(maven, project, "verify", "-pl", "lib")

        assertNotEquals(0, result.exitCode, result.output)
        assertContains(result.output, "dependsOn holds 'default-test=**', which has a glob that matches every path")
    }

    /** The reason column of [test]'s rows across every test JVM's decision record. */
    private fun rowReasons(project: File, test: String): Set<String> =
        mapDir(project).listFiles { file -> file.name.startsWith("decisions.tsv") }.orEmpty()
            .flatMap { it.readLines() }.filter { it.isNotBlank() && !it.startsWith("#") && test in it }
            .map { it.split("\t")[2] }.toSet()

    @Test
    fun `a changed path a scoped dependsOn entry matches selects only the tests it names on Maven`(@TempDir dir: File) {
        // In the root POM, so the module-relative glob resolves against lib, the module that inherits it.
        val project = captured(
            // Ignored, as a path no class names must be to narrow at all, and beside a plain entry the
            // change does not reach, which leaves the execution narrowed.
            dir,
            "<pathIgnore><path>lib/fixtures/**</path></pathIgnore>" +
                "<dependsOn><entry>default-test=/docker/**</entry><entry>default-test=fixtures/**{dev.demo.lib.CounterTest}</entry></dependsOn>",
            "lib/fixtures/data.json" to "{}\n", "docker/compose.yaml" to "services: {}\n",
        )
        write(project, "lib/fixtures/data.json", "{ \"a\": 1 }\n")

        val output = selecting(project)

        assertEquals(setOf("dev.demo.lib.CounterTest"), ran(output), output)
        assertContains(rowReasons(project, "CounterTest"), "DECLARES_CHANGED_PATH", output)
        assertEquals(null, notes(project)["refusal-kind"], output)
        assertFalse("matched NO test" in output, output)

        val explained = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:explain", "-pl", "lib", "-Dyoriwake.base=HEAD")
            .succeeded().output
        assertFalse("declared-path-changed" in File(mapDir(project), "explain.json").readText(), explained)

        val queried = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:query", "-pl", "lib", "-Dyoriwake.base=HEAD")
            .succeeded().output
        assertContains(
            File(mapDir(project), "query.json").readText(), """"scopedDependsOn": ["fixtures/**{dev.demo.lib.CounterTest}"]""",
            message = queried,
        )
    }

    @Test
    fun `a pin or a scoped dependsOn naming an inherited nested class under its subclass runs its test on JUnit 5_14_5`(@TempDir dir: File) {
        val demo = File(FunctionalMaven.demo, "pom.xml").readText()
        val newer = demo.replace("<version>5.11.4</version>", "<version>5.14.5</version>")
        assertNotEquals(demo, newer)
        val project = captured(
            dir,
            "<pathIgnore><path>lib/fixtures/**</path></pathIgnore>" +
                "<dependsOn><entry>default-test=fixtures/**{dev.demo.lib.SubTest\$Save}</entry></dependsOn>",
            "pom.xml" to newer,
            "lib/src/test/java/dev/demo/lib/Contract.java" to """
                package dev.demo.lib;
                import org.junit.jupiter.api.*;
                abstract class Contract {
                    @Nested class Save { @Test void inherited() { new Counter().twice(1); } }
                }
            """.trimIndent(),
            "lib/src/test/java/dev/demo/lib/SubTest.java" to "package dev.demo.lib;\nclass SubTest extends Contract {}\n",
            "lib/fixtures/data.json" to "{}\n",
        )
        write(project, "docs/guide.md", "# Guide, again\n")
        val unnamed = selecting(project)
        assertEquals(setOf("SKIPPED"), rowReasons(project, "inherited()"), unnamed)

        val pinned = selecting(project, "-Dyoriwake.alwaysRun=dev.demo.lib.SubTest\$Save")
        assertEquals(setOf("ALWAYS_RUN"), rowReasons(project, "inherited()"), pinned)

        write(project, "lib/fixtures/data.json", "{ \"a\": 1 }\n")
        val declared = selecting(project)
        assertEquals(setOf("DECLARES_CHANGED_PATH"), rowReasons(project, "inherited()"), declared)
        assertContains(declared, "Tests run: 1, Failures: 0", message = declared)
    }

    @Test
    fun `a scoped test pattern that names no test is reported once, across Surefire forks`(@TempDir dir: File) {
        val project = captured(
            dir,
            // A space before the braces, as an XML entry is easily written, is no part of the glob.
            "<pathIgnore><path>lib/fixtures/**</path></pathIgnore>" +
                "<dependsOn><entry>default-test=fixtures/** {dev.demo.lib.CounterTest, dev.demo.lib.GreeterTest, dev.demo.lib.Typoo}</entry></dependsOn>",
            "lib/fixtures/data.json" to "{}\n",
        )
        val forks = arrayOf("-DforkCount=2", "-DreuseForks=false")
        // Recorded with the forks too, or the changed environment runs everything.
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", *forks).succeeded()
        write(project, "lib/fixtures/data.json", "{ \"a\": 1 }\n")

        val output = selecting(project, *forks)

        assertEquals(setOf("dev.demo.lib.GreeterTest", "dev.demo.lib.CounterTest"), ran(output), output)
        val warnings = output.lines().filter { "matched NO test" in it && "dependsOn test pattern" in it }
        assertEquals(1, warnings.size, output)
        assertContains(warnings.single(), "'dev.demo.lib.Typoo'")
    }

    @Test
    fun `a scoped dependsOn entry with an empty or match-everything pattern fails the Maven build naming it`(@TempDir dir: File) {
        for ((index, case) in listOf(
            "default-test=fixtures/**{}" to "which has an empty test pattern",
            "default-test=fixtures/**{*}" to "that would run every test of the task: use `id=glob` for that",
        ).withIndex()) {
            val (entry, why) = case
            val project = configured(File(dir, "case$index"), "<dependsOn><entry>$entry</entry></dependsOn>")

            val result = FunctionalMaven.run(maven, project, "verify", "-pl", "lib")

            assertNotEquals(0, result.exitCode, result.output)
            assertContains(result.output, "dependsOn holds '$entry', ")
            assertContains(result.output, why)
        }
    }
}
