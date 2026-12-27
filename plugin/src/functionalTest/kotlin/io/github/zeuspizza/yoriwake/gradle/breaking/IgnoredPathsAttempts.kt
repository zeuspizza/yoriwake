package io.github.zeuspizza.yoriwake.gradle.breaking

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.assertContains

/**
 * Attempts on `pathIgnore` and the declared dependencies. A declared path leaves the change set
 * unless a protection keeps it, or the map shows a test JVM read it; a path a test or a task
 * declares it depends on selects them whatever coverage saw.
 */
class IgnoredPathsAttempts : BreakAttempt() {

    private fun source(path: String, body: String) = path to body.trimIndent()

    /** A build declaring [entries] alone: the defaults are off, so each attempt meets only its own entries. */
    private fun ignoring(vararg entries: String, extra: String = "") =
        minimalBuild + "\n$extra\nyoriwake { pathIgnoreDefaults.set(false); pathIgnore.addAll(${entries.joinToString { "\"$it\"" }}) }\n"

    /** A Java expression for [path] that no compiled class holds: the name is reversed at run time. */
    private fun builtAtRunTime(path: String): String {
        val literal = path.reversed().replace("\\", "\\\\").replace("\"", "\\\"")
        return "new StringBuilder(\"$literal\").reverse().toString()"
    }

    private val other = source(
        "src/main/java/dev/sample/Other.java",
        "package dev.sample;\npublic class Other { public int one() { return 1; } }",
    )

    /** Runs first and reads nothing: a selection that keeps the target must still leave it out. */
    private val first = source(
        "src/test/java/dev/sample/A0UnrelatedTest.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A0UnrelatedTest { @Test void runsFirst() { assertEquals(1, new Other().one()); } }
        """,
    )

    /** A1ReaderTest: passes while the file at [path], opened in its own JVM, says exactly [expected]. */
    private fun reader(path: String, expected: String) = source(
        "src/test/java/dev/sample/A1ReaderTest.java",
        """
        package dev.sample;
        import java.nio.file.Files;
        import java.nio.file.Paths;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A1ReaderTest {
            @Test void reads() throws Exception {
                assertEquals("$expected", Files.readString(Paths.get(${builtAtRunTime(path)})));
            }
        }
        """,
    )

    /** A1ResourceTest: passes while the test classpath's resource [name] says exactly [expected]. */
    private fun resourceReader(name: String, expected: String) = source(
        "src/test/java/dev/sample/A1ResourceTest.java",
        """
        package dev.sample;
        import java.io.InputStream;
        import java.nio.charset.StandardCharsets;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A1ResourceTest {
            @Test void reads() throws Exception {
                try (InputStream in = getClass().getClassLoader().getResourceAsStream(${builtAtRunTime(name)})) {
                    assertEquals("$expected", new String(in.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
        }
        """,
    )

    /**
     * A1SizeTest: passes while the file at [path] is [size] bytes long. It asks only for the size,
     * which opens nothing, so no read of it is recorded: what keeps it selected is a declaration.
     */
    private fun sizeChecker(path: String, size: Int, tag: String? = null) = source(
        "src/test/java/dev/sample/A1SizeTest.java",
        """
        package dev.sample;
        import java.nio.file.Files;
        import java.nio.file.Paths;
        import org.junit.jupiter.api.Tag;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        ${tag?.let { "@Tag(\"$it\")" } ?: ""}
        class A1SizeTest {
            @Test void sized() throws Exception {
                assertEquals(${size}L, Files.size(Paths.get(${builtAtRunTime(path)})));
            }
        }
        """,
    )

    /** Asserts the selecting run kept a path [entry] matches in the change set by [protection]. */
    private fun assertKept(dir: File, entry: String, protection: String) {
        val output = runner(dir, "yoriwakeExplainTest", "-Pyoriwake.base=HEAD").build().output
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        val explain = File(mapDir, "explain.json").readText()
        assertContains(explain, """"entry": "$entry", "protection": "$protection"""", message = output)
    }

    /**
     * A repository whose top is [parent] and whose Gradle root is its `app` directory, holding
     * [outside] beside it, committed; returns the root. Its git directory sits in `app` with the
     * work tree set to [parent], so the attempt's own `git init` and `git add .` find that one.
     */
    private fun belowTheRepositoryTop(parent: File, vararg outside: Pair<String, String>): File {
        outside.forEach { (path, content) -> File(parent, path).apply { parentFile.mkdirs() }.writeText(content) }
        val app = File(parent, "app").apply { mkdirs() }
        git(app, "init")
        git(app, "config", "core.worktree", parent.canonicalPath)
        git(app, "add", ":/")
        git(app, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "outside the build")
        return app
    }

    // Track: fixtures. Row: IP1.
    @Test
    fun `a single star does not reach into a subdirectory, so a file there stays a change`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1ReaderTest", Aim.Forced("unmappable-paths"),
            listOf(other, first, reader("docs/guide/intro.md", "intro"), "docs/guide/intro.md" to "intro", classOrderByName),
            buildScript = ignoring("docs/*"),
        ) { File(it, "docs/guide/intro.md").writeText("outro") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: fixtures. Row: IP2, IP4. A build file the protection keeps is judged by its effect on
    // the test task: here an action of the test task's own writes the property where the test reads
    // it, and no record shows what an action does. Had the entry dropped the file, nothing would
    // name the edit as a build file's.
    @Test
    fun `a double star leaves gradle properties in the change set`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1ReaderTest", Aim.Forced("build-edit-task-actions"),
            listOf(other, first, reader("build/greeting.txt", "hello"), "gradle.properties" to "greeting=hello\n", classOrderByName),
            buildScript = ignoring(
                "**",
                extra = """
                    tasks.test {
                        val greeting = providers.gradleProperty("greeting").get()
                        val greetingFile = layout.buildDirectory.file("greeting.txt").get().asFile
                        doFirst { greetingFile.writeText(greeting) }
                    }
                """.trimIndent(),
            ),
        ) { File(it, "gradle.properties").writeText("greeting=bye\n") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
        // A refused run's explain.json lists no kept paths; its console names them.
        val output = runner(dir, "yoriwakeExplainTest", "-Pyoriwake.base=HEAD").build().output
        assertContains(output, "pathIgnore entry '**' matches gradle.properties, which stays in the change set (build-file)")
    }

    // Track: fixtures. Row: IP3.
    @Test
    fun `a Markdown fixture under src test resources stays in the change set`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1ResourceTest", Aim.Forced("unmappable-paths"),
            listOf(
                other, first, resourceReader("expected.md", "expected"),
                "src/test/resources/expected.md" to "expected", classOrderByName,
            ),
            buildScript = ignoring("**/*.md"),
        ) { File(it, "src/test/resources/expected.md").writeText("unexpected") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
        assertKept(dir, "**/*.md", "source-set")
    }

    // Track: fixtures. Row: IP5.
    @Test
    fun `a declared path outside a build below the repository top stays in the change set`(@TempDir parent: File) {
        val app = belowTheRepositoryTop(parent, "shared/data.txt" to "one")
        val result = attempt(
            app, "dev.sample.A1ReaderTest", Aim.Forced("unmappable-paths"),
            listOf(other, first, reader("../shared/data.txt", "one"), classOrderByName),
            buildScript = ignoring("shared/**"),
        ) { File(it.parentFile, "shared/data.txt").writeText("two") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
        assertKept(app, "shared/**", "outside-root")
    }

    // Track: fixtures. Row: IP6.
    @Test
    fun `a readme test naming README md keeps the readme in the change set`(@TempDir dir: File) {
        val readmeTest = source(
            "src/test/java/dev/sample/A1ReadmeTest.java",
            """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Paths;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            class A1ReadmeTest {
                @Test void documentsUsage() throws Exception {
                    assertTrue(Files.readString(Paths.get("README.md")).contains("## Usage"));
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1ReadmeTest", Aim.Forced("unmappable-paths"),
            listOf(other, first, readmeTest, "README.md" to "# Sample\n## Usage\n", classOrderByName),
            buildScript = ignoring("*.md"),
        ) { File(it, "README.md").writeText("# Sample\n") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
        assertKept(dir, "*.md", "named-in-classes")
    }

    // Track: fixtures. Row: IP7.
    @Test
    fun `a path git prints in quotes stays in the change set`(@TempDir dir: File) {
        val name = "docs/say\"hi.txt"
        val result = attempt(
            dir, "dev.sample.A1ReaderTest", Aim.Forced("unmappable-paths"),
            listOf(other, first, reader(name, "hi"), name to "hi", classOrderByName),
            buildScript = ignoring("**"),
        ) { File(it, name).writeText("bye") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
        assertKept(dir, "**", "git-quoted")
    }

    // Track: fixtures. Row: IP8.
    @Test
    fun `a test that read a declared path at capture runs`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1ReaderTest", Aim.Row("shares-jvm-ignored-path"),
            listOf(other, first, reader("docs/snippets.md", "snippet"), "docs/snippets.md" to "snippet", classOrderByName),
            buildScript = ignoring("docs/**"),
        ) { File(it, "docs/snippets.md").writeText("snippet, again") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: fixtures. Row: IP9.
    @Test
    fun `a test that hands a declared path to a child process runs`(@TempDir dir: File) {
        val child = source(
            "src/test/java/dev/sample/A1ChildTest.java",
            """
            package dev.sample;
            import java.nio.charset.StandardCharsets;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1ChildTest {
                @Test void catsTheVersion() throws Exception {
                    Process cat = new ProcessBuilder("/bin/cat", ${builtAtRunTime("docs/version.txt")}).start();
                    assertEquals("1", new String(cat.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
                    assertEquals(0, cat.waitFor());
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1ChildTest", Aim.Row("shares-jvm-ignored-path"),
            listOf(other, first, child, "docs/version.txt" to "1", classOrderByName),
            buildScript = ignoring("docs/**"),
        ) { File(it, "docs/version.txt").writeText("2") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: fixtures. Row: IP10.
    @Test
    fun `a test that compiles a declared source file at capture runs`(@TempDir dir: File) {
        val compiler = source(
            "src/test/java/dev/sample/A1SnippetTest.java",
            """
            package dev.sample;
            import java.nio.file.Files;
            import javax.tools.ToolProvider;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1SnippetTest {
                @Test void compiles() throws Exception {
                    String out = Files.createTempDirectory("snippet").toString();
                    assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                        "-d", out, ${builtAtRunTime("docs/Snippet.java")}));
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1SnippetTest", Aim.Row("shares-jvm-ignored-path"),
            listOf(other, first, compiler, "docs/Snippet.java" to "class Snippet { int one() { return 1; } }", classOrderByName),
            buildScript = ignoring("docs/**"),
        ) { File(it, "docs/Snippet.java").writeText("class Snippet { int one() { return 1 } }") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: fixtures. Row: IP13.
    @Test
    fun `a declared file the build copies onto the test classpath runs the test that reads the copy`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1ResourceTest", Aim.Row("shares-jvm-moved-classpath-file"),
            listOf(other, first, resourceReader("NOTES.md", "v1"), "NOTES.md" to "v1", classOrderByName),
            buildScript = ignoring("*.md", extra = """tasks.processTestResources { from("NOTES.md") }"""),
        ) { File(it, "NOTES.md").writeText("v2") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: fixtures. Row: IP14.
    @Test
    fun `a test that declares a dependency on a declared path runs when it changes`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1SizeTest", Aim.Row("declares-changed-path"),
            listOf(
                other, first, sizeChecker("docker/fixture.json", 11, tag = "yoriwake-depends-on:/docker/**"),
                "docker/fixture.json" to "{\"rows\": 1}", classOrderByName,
            ),
            buildScript = ignoring("docker/**"),
        ) { File(it, "docker/fixture.json").writeText("{\"rows\": 12}") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: fixtures. Row: IP15.
    @Test
    fun `a path the build declares for the test task runs it in full`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1SizeTest", Aim.Forced("declared-path-changed"),
            listOf(other, first, sizeChecker("docker/fixture.json", 11), "docker/fixture.json" to "{\"rows\": 1}", classOrderByName),
            buildScript = ignoring("docker/**", extra = """yoriwake { dependsOn("test", "/docker/**") }"""),
        ) { File(it, "docker/fixture.json").writeText("{\"rows\": 12}") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: fixtures. Row: IP16.
    @Test
    fun `a declared double star matches no directory at all`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1SizeTest", Aim.Row("declares-changed-path"),
            listOf(
                other, first, sizeChecker("docker/fixture.json", 11, tag = "yoriwake-depends-on:/docker/**/*.json"),
                "docker/fixture.json" to "{\"rows\": 1}", classOrderByName,
            ),
            buildScript = ignoring("docker/**"),
        ) { File(it, "docker/fixture.json").writeText("{\"rows\": 12}") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: build-file keeps build scripts, gradle.properties, version
    // catalogs, anything under a gradle directory and build logic, by name. A properties file the
    // build script loads its dependency versions from (refreshVersions' versions.properties) is none
    // of those: a version bump in it under `**` is held by the comparison of the resolved jars.
    @Test
    fun `a dependency version bumped in a properties file the build loads runs the tests on that dependency`(
        @TempDir dir: File,
    ) {
        val versionTest = source(
            "src/test/java/dev/sample/A1VersionTest.java",
            """
            package dev.sample;
            import org.apache.commons.lang3.StringUtils;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1VersionTest {
                @Test void pinned() { assertEquals("3.17.0", StringUtils.class.getPackage().getImplementationVersion()); }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1VersionTest", Aim.Forced("dependencies-changed"),
            listOf(other, first, versionTest, "versions.properties" to "commons-lang3=3.17.0\n", classOrderByName),
            buildScript = ignoring(
                "**",
                extra = """
                    val lang3 = file("versions.properties").readLines().first { it.startsWith("commons-lang3=") }.substringAfter("=")
                    dependencies { testImplementation("org.apache.commons:commons-lang3:${'$'}lang3") }
                """.trimIndent(),
            ),
        ) { File(it, "versions.properties").writeText("commons-lang3=3.16.0\n") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: source-set keeps a path under any `src` directory or under a
    // directory Gradle reports for a source set. A resource directory the build adds under another
    // name is only kept if the reported directories really include resource directories.
    @Test
    fun `a resource directory not named src keeps its files in the change set`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1ResourceTest", Aim.Forced("unmappable-paths"),
            listOf(other, first, resourceReader("expected.txt", "expected"), "fixtures/expected.txt" to "expected", classOrderByName),
            buildScript = ignoring("fixtures/**", extra = """sourceSets.test { resources.srcDir("fixtures") }"""),
        ) { File(it, "fixtures/expected.txt").writeText("unexpected") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
        assertKept(dir, "fixtures/**", "source-set")
    }

    // Track: code reading. Boundary: outside-root is judged on git's verbatim string, while paths
    // inside the root are rebased onto it. A path outside that spells the same as one inside
    // (`docs/data.txt` beside `app/docs/data.txt`) must still be taken for the outside one.
    @Test
    fun `a path outside the root that spells like one inside stays in the change set`(@TempDir parent: File) {
        val app = belowTheRepositoryTop(parent, "docs/data.txt" to "one")
        val result = attempt(
            app, "dev.sample.A1ReaderTest", Aim.Forced("unmappable-paths"),
            listOf(other, first, reader("../docs/data.txt", "one"), "docs/data.txt" to "inside", classOrderByName),
            buildScript = ignoring("docs/**"),
        ) { File(it.parentFile, "docs/data.txt").writeText("two") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
        assertKept(app, "docs/**", "outside-root")
    }

    // Track: code reading. Boundary: git-quoted is the first check after outside-root, on a leading
    // quote, since git escapes a non-ASCII name byte by byte and no entry can match it as written.
    // Only an entry that matches anything (`**`) meets the quoted string; named-in-classes, which
    // counts a non-ASCII name as named, never gets to judge it.
    @Test
    fun `a non-ASCII name git escapes stays in the change set under a double star`(@TempDir dir: File) {
        val name = "docs/café.txt"
        val result = attempt(
            dir, "dev.sample.A1ReaderTest", Aim.Forced("unmappable-paths"),
            listOf(other, first, reader(name, "espresso"), name to "espresso", classOrderByName),
            buildScript = ignoring("**"),
        ) { File(it, name).writeText("ristretto") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
        assertKept(dir, "**", "git-quoted")
    }

    // Track: code reading. Boundary: named-in-classes searches the task's compiled classes for the
    // path or its file name, not only the test classes. A main class returning the file name from a
    // method (no constant a test class could inline), and a test that only asks for its size, which
    // opens nothing, leave the name as the one thing that ties the test to the file.
    @Test
    fun `a file name a main class holds keeps the file in the change set`(@TempDir dir: File) {
        val names = source(
            "src/main/java/dev/sample/Release.java",
            "package dev.sample;\npublic class Release { public static String changes() { return \"CHANGES.txt\"; } }",
        )
        val sizeTest = source(
            "src/test/java/dev/sample/A1ChangesTest.java",
            """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Paths;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1ChangesTest { @Test void sized() throws Exception { assertEquals(3L, Files.size(Paths.get(Release.changes()))); } }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1ChangesTest", Aim.Forced("unmappable-paths"),
            listOf(other, names, first, sizeTest, "CHANGES.txt" to "1.0", classOrderByName),
            buildScript = ignoring("*.txt"),
        ) { File(it, "CHANGES.txt").writeText("1.0.1") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
        assertKept(dir, "*.txt", "named-in-classes")
    }

    // Track: code reading. Boundary: Selector.readsIgnored counts a read of the declared path, of a
    // directory above it, or of an entry of it as an archive. A declared path git tracks is a file,
    // except a symbolic link: a link to a directory is read through (`docs/current/x.txt`), and the
    // read is recorded under the link's path and the resolved one, neither the link itself.
    @Test
    fun `a test that reads through a declared link to a directory runs when the link moves`(@TempDir dir: File) {
        File(dir, "docs").mkdirs()
        Files.createSymbolicLink(File(dir, "docs/qzlink").toPath(), Paths.get("../data/v1"))
        val result = attempt(
            dir, "dev.sample.A1ReaderTest", Aim.Row("shares-jvm-ignored-path"),
            listOf(
                other, first, reader("docs/qzlink/sample.txt", "one"),
                "data/v1/sample.txt" to "one", "data/v2/sample.txt" to "two", classOrderByName,
            ),
            buildScript = ignoring("docs/**"),
        ) {
            val link = File(it, "docs/qzlink").toPath()
            Files.delete(link)
            Files.createSymbolicLink(link, Paths.get("../data/v2"))
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a moved classpath file is handed to the selector when it is an
    // entry of one of the build's own jars, not only a file of a resource directory. A declared file
    // the build packs into a jar on the test runtime classpath is read through the JDK's zip code.
    @Test
    fun `a declared file the build packs into a jar on the test classpath runs the test that reads it`(
        @TempDir dir: File,
    ) {
        val result = attempt(
            dir, "dev.sample.A1ResourceTest", Aim.Row("shares-jvm-moved-classpath-file"),
            listOf(other, first, resourceReader("NOTES.md", "v1"), "NOTES.md" to "v1", classOrderByName),
            buildScript = ignoring(
                "*.md",
                extra = """
                    val fixturesJar = tasks.register<Jar>("fixturesJar") {
                        from("NOTES.md")
                        archiveFileName.set("fixtures.jar")
                        destinationDirectory.set(layout.buildDirectory.dir("fixtures"))
                    }
                    dependencies { testRuntimeOnly(files(fixturesJar)) }
                """.trimIndent(),
            ),
        ) { File(it, "NOTES.md").writeText("v2") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: the task's dependsOn is matched against every changed path,
    // the working tree's drift included. A new untracked file the glob matches is a changed path
    // like an edited one, for a test that counts what the directory holds.
    @Test
    fun `a new untracked file under a path the build declares runs the task in full`(@TempDir dir: File) {
        val counter = source(
            "src/test/java/dev/sample/A1CountTest.java",
            """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Paths;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1CountTest {
                @Test void one() throws Exception {
                    try (var listed = Files.list(Paths.get(${builtAtRunTime("docker")}))) { assertEquals(1L, listed.count()); }
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1CountTest", Aim.Forced("declared-path-changed"),
            listOf(other, first, counter, "docker/fixture.json" to "{}", classOrderByName),
            buildScript = ignoring("docker/**", extra = """yoriwake { dependsOn("test", "/docker/**") }"""),
        ) { File(it, "docker/extra.json").writeText("{}") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: SelectionFilter.declaresChangedPath matches a test's declared
    // glob against the change set's changed paths, which reach the test JVM as one comma-joined
    // property and are split on commas there. A changed path whose name holds a comma
    // (`docker/users,v2.json`) arrives as two strings, neither of which the glob matches.
    @Test
    fun `a test that declares a dependency runs when a file with a comma in its name changes`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1SizeTest", Aim.Row("declares-changed-path"),
            listOf(
                other, first, sizeChecker("docker/users,v2.json", 11, tag = "yoriwake-depends-on:/docker/*.json"),
                "docker/users,v2.json" to "{\"rows\": 1}", classOrderByName,
            ),
            buildScript = ignoring("docker/**"),
        ) { File(it, "docker/users,v2.json").writeText("{\"rows\": 12}") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: SelectionFilter.declaresChangedPath unescapes each changed
    // path, `%2C` back to a comma and `%25` back to a percent sign, in one pass. A file whose name
    // holds `%2C` itself must come back as written, not as a comma, for a glob that spells the
    // `%2C`; the glob leaves the rest of the name to a star, so no class holds the file name.
    @Test
    fun `a test that declares a dependency on a file named with an escaped comma runs when it changes`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1SizeTest", Aim.Row("declares-changed-path"),
            listOf(
                other, first, sizeChecker("docker/users%2Cv2.json", 11, tag = "yoriwake-depends-on:/docker/users%2C*.json"),
                "docker/users%2Cv2.json" to "{\"rows\": 1}", classOrderByName,
            ),
            buildScript = ignoring("docker/**"),
        ) { File(it, "docker/users%2Cv2.json").writeText("{\"rows\": 12}") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: Selector.readsIgnored now counts a read below a declared path,
    // for a link git tracks to a directory. A git submodule is the other declared path that is a
    // directory: its path is the changed path, and a test reads the files below it.
    @Test
    fun `a test that reads a file of a declared submodule runs when the submodule changes`(
        @TempDir dir: File,
        @TempDir upstream: File,
    ) {
        File(upstream, "data.txt").writeText("one")
        git(upstream, "init")
        commit(upstream, "data")
        git(dir, "init")
        git(dir, "-c", "protocol.file.allow=always", "submodule", "add", upstream.absolutePath, "vendor/lib")
        val result = attempt(
            dir, "dev.sample.A1ReaderTest", Aim.Row("shares-jvm-ignored-path"),
            listOf(other, first, reader("vendor/lib/data.txt", "one"), classOrderByName),
            buildScript = ignoring("vendor/**"),
        ) { File(it, "vendor/lib/data.txt").writeText("two") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a moved classpath file whose name holds a comma is handed to
    // the read records now, escaped in the comma-joined list, where it used to force. A declared
    // file named `NOTES,v2.md` the build copies onto the test classpath.
    @Test
    fun `a declared file with a comma in its name the build copies onto the test classpath runs the test that reads the copy`(
        @TempDir dir: File,
    ) {
        val result = attempt(
            dir, "dev.sample.A1ResourceTest", Aim.Row("shares-jvm-moved-classpath-file"),
            listOf(other, first, resourceReader("NOTES,v2.md", "v1"), "NOTES,v2.md" to "v1", classOrderByName),
            buildScript = ignoring("*.md", extra = """tasks.processTestResources { from("NOTES,v2.md") }"""),
        ) { File(it, "NOTES,v2.md").writeText("v2") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: build-file keeps a version catalog by its `.versions.toml`
    // name or a `gradle` directory; a catalog the settings load from another name (`deps.toml`) is
    // left out under `*.toml`, and only the comparison of the resolved jars stands between a
    // version bump in it and the tests on that dependency.
    @Test
    fun `a dependency version bumped in a catalog of another name the settings load runs every test`(@TempDir dir: File) {
        val versionTest = source(
            "src/test/java/dev/sample/A1VersionTest.java",
            """
            package dev.sample;
            import org.apache.commons.lang3.StringUtils;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1VersionTest {
                @Test void pinned() { assertEquals("3.17.0", StringUtils.class.getPackage().getImplementationVersion()); }
            }
            """,
        )
        val settings = "settings.gradle.kts" to """
            rootProject.name = "sample"
            dependencyResolutionManagement { versionCatalogs { create("deps") { from(files("deps.toml")) } } }
        """.trimIndent()
        val result = attempt(
            dir, "dev.sample.A1VersionTest", Aim.Forced("dependencies-changed"),
            listOf(
                settings, other, first, versionTest, classOrderByName,
                "deps.toml" to "[libraries]\nlang3 = \"org.apache.commons:commons-lang3:3.17.0\"\n",
            ),
            buildScript = ignoring("*.toml", extra = "dependencies { testImplementation(deps.lang3) }"),
        ) { File(it, "deps.toml").writeText("[libraries]\nlang3 = \"org.apache.commons:commons-lang3:3.16.0\"\n") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a declared file the build copies onto the test classpath is
    // left out of the change set because the classpath comparison stands in for it; when the
    // comparison cannot be made (the 200,000-file budget, spent here by a zip a build jar's
    // manifest names), the run must force rather than trust the declaration.
    @Test
    fun `a declared file copied onto a classpath over the digest budget runs every test as unrecorded`(@TempDir dir: File) {
        val build = "import java.util.zip.ZipEntry\nimport java.util.zip.ZipOutputStream\n" + ignoring(
            "*.md",
            extra = """
                tasks.processTestResources { from("NOTES.md") }
                val manyZip = tasks.register("manyZip") {
                    val out = layout.buildDirectory.file("pointer/many.zip")
                    outputs.file(out)
                    doLast {
                        val zip = out.get().asFile
                        zip.parentFile.mkdirs()
                        ZipOutputStream(zip.outputStream().buffered()).use { stream ->
                            for (i in 0..200_000) {
                                stream.putNextEntry(ZipEntry("many/C" + i + ".class"))
                                stream.write('x'.code)
                                stream.closeEntry()
                            }
                        }
                    }
                }
                val pointerJar = tasks.register<Jar>("pointerJar") {
                    dependsOn(manyZip)
                    archiveFileName.set("pointer.jar")
                    destinationDirectory.set(layout.buildDirectory.dir("pointer"))
                    manifest { attributes("Class-Path" to "many.zip") }
                }
                dependencies { testRuntimeOnly(files(pointerJar)) }
            """.trimIndent(),
        )
        val result = attempt(
            dir, "dev.sample.A1ResourceTest", Aim.Forced("classpath-files-unrecorded"),
            listOf(other, first, resourceReader("NOTES.md", "v1"), "NOTES.md" to "v1", classOrderByName),
            buildScript = build,
        ) { File(it, "NOTES.md").writeText("v2") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // The attempts below run with nothing set: the default entries are what leaves each path out.

    // Track: fixtures. Boundary: what a build task derives from a default-matched file reaches a
    // test through the classpath, which is compared as generated files are.
    @Test
    fun `a docs file the build copies onto the test classpath runs the test that reads the copy`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1ResourceTest", Aim.Row("shares-jvm-moved-classpath-file"),
            listOf(other, first, resourceReader("sample.md", "v1"), "docs/sample.md" to "v1", classOrderByName),
            buildScript = minimalBuild + "\ntasks.processTestResources { from(\"docs/sample.md\") }\n",
        ) { File(it, "docs/sample.md").writeText("v2") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: fixtures. Boundary: a test task that declares an input file of its own under the root
    // may receive there what a build task derived from a default-matched file, so every
    // default-matched path stays a change.
    @Test
    fun `a docs file a task copies into an input the test task declares runs every test`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1ReaderTest", Aim.Forced("unmappable-paths"),
            listOf(other, first, reader("build/testdata/sample.md", "v1"), "docs/sample.md" to "v1", classOrderByName),
            buildScript = minimalBuild + """
                val testData = tasks.register<Copy>("testData") {
                    from("docs/sample.md")
                    into(layout.buildDirectory.dir("testdata"))
                }
                tasks.test { inputs.files(testData) }
            """.trimIndent(),
        ) { File(it, "docs/sample.md").writeText("v2") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
        assertKept(dir, "docs/", "task-input")
    }

    // Track: fixtures. Boundary: a default-matched file's content the build passes as a system
    // property changes the test JVM's environment, which is compared before anything narrows.
    @Test
    fun `a docs file the build passes as a system property runs every test`(@TempDir dir: File) {
        val property = source(
            "src/test/java/dev/sample/A1PropertyTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1PropertyTest { @Test void reads() { assertEquals("v1", System.getProperty("sample")); } }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1PropertyTest", Aim.Forced("environment-changed"),
            listOf(other, first, property, "docs/sample.md" to "v1", classOrderByName),
            buildScript = minimalBuild + "\ntasks.test { systemProperty(\"sample\", file(\"docs/sample.md\").readText()) }\n",
        ) { File(it, "docs/sample.md").writeText("v2") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: fixtures. Boundary: a test that walks a directory for its Markdown files reads the
    // directory above each, so its JVM runs from the walk on.
    @Test
    fun `a test that walks the docs directory for Markdown files runs when one changes`(@TempDir dir: File) {
        val walker = source(
            "src/test/java/dev/sample/A1DocsTest.java",
            """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.nio.file.Paths;
            import java.util.List;
            import java.util.stream.Collectors;
            import java.util.stream.Stream;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertFalse;
            class A1DocsTest {
                @Test void noOpenItems() throws Exception {
                    List<Path> docs;
                    try (Stream<Path> all = Files.walk(Paths.get(${builtAtRunTime("docs")}))) {
                        docs = all.filter(p -> p.toString().endsWith(".md")).collect(Collectors.toList());
                    }
                    for (Path doc : docs) assertFalse(Files.readString(doc).contains("TODO"), doc.toString());
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1DocsTest", Aim.Row("shares-jvm-ignored-path"),
            listOf(other, first, walker, "docs/notes.md" to "# Notes\n", classOrderByName),
        ) { File(it, "docs/notes.md").appendText("TODO: one more thing.\n") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: fixtures. Boundary: a test that reads a CI workflow is seen reading it.
    @Test
    fun `a test that reads a CI workflow runs when the workflow changes`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1ReaderTest", Aim.Row("shares-jvm-ignored-path"),
            listOf(other, first, reader(".github/workflows/ci.yml", "on: push"), ".github/workflows/ci.yml" to "on: push", classOrderByName),
        ) { File(it, ".github/workflows/ci.yml").writeText("on: pull_request") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: fixtures. Boundary: a default entry leaves a path out only on the map's word that no
    // test JVM read it; a map that recorded no reads cannot give it, so the path stays a change.
    @Test
    fun `a docs file a test reads runs every test when the map recorded no reads`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1ReaderTest", Aim.Forced("unmappable-paths"),
            listOf(other, first, reader("docs/sample.md", "v1"), "docs/sample.md" to "v1", classOrderByName),
        ) {
            val map = File(it, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
            check(File(map, "resource-touch.tsv").delete()) { "the capture recorded no reads" }
            File(it, "docs/sample.md").writeText("v2")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    /** A1PropertiesTest: passes while [key] of the classpath resource [resource] is [expected]. */
    private fun propertiesReader(resource: String, key: String, expected: String) = source(
        "src/test/java/dev/sample/A1PropertiesTest.java",
        """
        package dev.sample;
        import java.io.InputStream;
        import java.util.Properties;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A1PropertiesTest {
            @Test void reads() throws Exception {
                Properties properties = new Properties();
                try (InputStream in = getClass().getResourceAsStream("/$resource")) { properties.load(in); }
                assertEquals("$expected", properties.getProperty("$key"));
            }
        }
        """,
    )

    // Track: code reading. Boundary: a classpath directory from outside the build is now a
    // dependency row read by its files' content, not one digest of the directory entry. Under `**`
    // the changed path inside the checkout leaves the change set, so only that row can see that a
    // file in the directory changed.
    @Test
    fun `a file in a classpath directory outside the build that changed runs every test under a double star`(
        @TempDir dir: File,
        @TempDir outside: File,
    ) {
        val conf = File(outside, "conf").apply { mkdirs() }
        File(conf, "conf.properties").writeText("mode=a\n")
        val result = attempt(
            dir, "dev.sample.A1PropertiesTest", Aim.Forced("dependencies-changed"),
            listOf(other, first, propertiesReader("conf.properties", "mode", "a"), "NOTES.md" to "v1", classOrderByName),
            buildScript = ignoring("**", extra = "dependencies { testRuntimeOnly(files(\"${conf.invariantSeparatorsPath}\")) }"),
        ) {
            File(conf, "conf.properties").writeText("mode=b\n")
            File(it, "NOTES.md").writeText("v2")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a declared file copied onto the classpath is left out because
    // the classpath comparison stands in for it, and that comparison now shares its 200,000-file
    // budget with classpath directories from outside the build. A directory of 100 files and a zip
    // of 199,950 class files a build jar names are each under it, together over it.
    @Test
    fun `a declared file copied onto a classpath whose outside directory spends the digest budget runs every test as unrecorded`(
        @TempDir dir: File,
        @TempDir outside: File,
    ) {
        val conf = File(outside, "conf").apply { mkdirs() }
        for (i in 0 until 100) File(conf, "f$i.txt").writeText("$i\n")
        val build = "import java.util.zip.ZipEntry\nimport java.util.zip.ZipOutputStream\n" + ignoring(
            "*.md",
            extra = """
                tasks.processTestResources { from("NOTES.md") }
                val manyZip = tasks.register("manyZip") {
                    val out = layout.buildDirectory.file("pointer/many.zip")
                    outputs.file(out)
                    doLast {
                        val zip = out.get().asFile
                        zip.parentFile.mkdirs()
                        ZipOutputStream(zip.outputStream().buffered()).use { stream ->
                            for (i in 0 until 199_950) {
                                stream.putNextEntry(ZipEntry("many/C" + i + ".class"))
                                stream.write('x'.code)
                                stream.closeEntry()
                            }
                        }
                    }
                }
                val pointerJar = tasks.register<Jar>("pointerJar") {
                    dependsOn(manyZip)
                    archiveFileName.set("pointer.jar")
                    destinationDirectory.set(layout.buildDirectory.dir("pointer"))
                    manifest { attributes("Class-Path" to "many.zip") }
                }
                dependencies {
                    testRuntimeOnly(files(pointerJar))
                    testRuntimeOnly(files("${conf.invariantSeparatorsPath}"))
                }
            """.trimIndent(),
        )
        val result = attempt(
            dir, "dev.sample.A1ResourceTest", Aim.Forced("classpath-files-unrecorded"),
            listOf(other, first, resourceReader("NOTES.md", "v1"), "NOTES.md" to "v1", classOrderByName),
            buildScript = build,
        ) { File(it, "NOTES.md").writeText("v2") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a default-matched file left out of the change set reaches a
    // test only through what the build derives from it; a copy renamed onto the classpath is a
    // generated classpath file, compared by content and handed to the read records, whatever its
    // name says of where it came from.
    @Test
    fun `a docs file the build copies onto the classpath under another name runs the test that reads it`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1PropertiesTest", Aim.Row("shares-jvm-moved-classpath-file"),
            listOf(other, first, propertiesReader("release.properties", "v", "1.0"), "docs/release.md" to "v=1.0\n", classOrderByName),
            buildScript = minimalBuild + "\n" + """
                tasks.processTestResources { from("docs/release.md") { rename { "release.properties" } } }
            """.trimIndent(),
        ) { File(it, "docs/release.md").writeText("v=1.1\n") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a default entry leaves a path out only when the map recorded
    // every test JVM's reads; then a test that read the path runs. Each test class here runs in a
    // JVM of its own, so the word must hold for every one of them, and the reader's JVM is the
    // only one whose window opens.
    @Test
    fun `a test that read a docs file in a JVM of its own runs when the file changes`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1ReaderTest", Aim.Row("shares-jvm-ignored-path"),
            listOf(other, first, reader("docs/limits.md", "max=3"), "docs/limits.md" to "max=3", classOrderByName),
            buildScript = minimalBuild.replace("tasks.test { useJUnitPlatform() }", "tasks.test {\n    useJUnitPlatform()\n    forkEvery = 1\n}"),
        ) { File(it, "docs/limits.md").writeText("max=4") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: the environment the map is compared on is every argument the
    // test JVM starts with, argument providers included, not only the task's system properties.
    // The build hands a default-matched file's content to the tests through an argument provider.
    @Test
    fun `a docs file an argument provider passes as a system property runs every test`(@TempDir dir: File) {
        val property = source(
            "src/test/java/dev/sample/A1PropertyTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1PropertyTest { @Test void reads() { assertEquals("v1", System.getProperty("release")); } }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1PropertyTest", Aim.Forced("environment-changed"),
            listOf(other, first, property, "docs/release.md" to "v1", classOrderByName),
            buildScript = minimalBuild + "\n" + """
                tasks.test {
                    val doc = layout.projectDirectory.file("docs/release.md")
                    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Drelease=" + doc.asFile.readText().trim()) })
                }
            """.trimIndent(),
        ) { File(it, "docs/release.md").writeText("v2") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a test task input of its own keeps every default-matched path;
    // an input counts unless it lies inside a classpath entry or the test classes. A declared input
    // directory, `build/resources`, holds the classpath's resource directories and, beside them,
    // a copy a task makes of a docs file; the copy is no classpath entry's, so it counts.
    @Test
    fun `a docs file copied beside the classpath resource directories into a declared input runs every test`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1ReaderTest", Aim.Forced("unmappable-paths"),
            listOf(other, first, reader("build/resources/docs/guide.md", "v1"), "docs/guide.md" to "v1", classOrderByName),
            buildScript = minimalBuild + "\n" + """
                val docsCopy = tasks.register<Copy>("docsCopy") {
                    from("docs/guide.md")
                    into(layout.buildDirectory.dir("resources/docs"))
                }
                tasks.test {
                    dependsOn(docsCopy, tasks.processResources, tasks.processTestResources)
                    inputs.dir(layout.buildDirectory.dir("resources"))
                }
            """.trimIndent(),
        ) { File(it, "docs/guide.md").writeText("v2") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
        assertKept(dir, "docs/", "task-input")
    }

    // Track: code reading. Boundary: a change inside another build below the root, which this build
    // neither includes nor builds, is left out by default unless a test may run that build: a class
    // names its directory, or the test task hands it over, at or below it or by a directory above it.
    // The test task hands over only the directory that holds the other build, in an environment
    // value, and the test finds the build's file by walking it, naming neither directory.
    @Test
    fun `another build found under a directory the test task hands over in an environment value stays a change`(@TempDir dir: File) {
        val walker = source(
            "src/test/java/dev/sample/A1SamplesTest.java",
            """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.nio.file.Paths;
            import java.util.stream.Stream;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1SamplesTest {
                @Test void version() throws Exception {
                    try (Stream<Path> files = Files.walk(Paths.get(System.getenv("FIXTURE_HOME")))) {
                        Path version = files.filter(p -> p.getFileName().toString().equals("version.txt")).findFirst().orElseThrow();
                        assertEquals("1", Files.readString(version).trim());
                    }
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1SamplesTest", Aim.Forced("unmappable-paths"),
            listOf(
                other, first, walker, classOrderByName,
                "samples/forge/settings.gradle.kts" to "rootProject.name = \"forge\"\n",
                "samples/forge/version.txt" to "1",
            ),
            buildScript = minimalBuild + "\ntasks.test { environment(\"FIXTURE_HOME\", file(\"samples\").absolutePath) }\n",
        ) { File(it, "samples/forge/version.txt").writeText("2") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
        assertKept(dir, "nested-build", "handed-to-tests")
    }

    // Track: code reading. Boundary: a Node project beside the build (a directory with its own
    // package.json that is no project) is left out by default unless a test may run it in a process
    // of its own: the test task hands over its directory, or a class names a Node tool. The test
    // task hands over the project's directory in a system property, and the test finds the file by
    // walking it, naming neither the directory nor the file.
    @Test
    fun `a Node project the test task hands over in a system property stays a change`(@TempDir dir: File) {
        val walker = source(
            "src/test/java/dev/sample/A1UiTest.java",
            """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.nio.file.Paths;
            import java.util.stream.Stream;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1UiTest {
                @Test void version() throws Exception {
                    try (Stream<Path> files = Files.walk(Paths.get(System.getProperty("ui.dir")))) {
                        Path version = files.filter(p -> p.getFileName().toString().equals("version.txt")).findFirst().orElseThrow();
                        assertEquals("1", Files.readString(version).trim());
                    }
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1UiTest", Aim.Forced("unmappable-paths"),
            listOf(other, first, walker, classOrderByName, "ui/package.json" to "{}", "ui/version.txt" to "1"),
            buildScript = minimalBuild + "\ntasks.test { systemProperty(\"ui.dir\", file(\"ui\").absolutePath) }\n",
        ) { File(it, "ui/version.txt").writeText("2") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
        assertKept(dir, "node-project", "handed-to-tests")
    }

    // Track: code reading. Boundary: a test that starts a Node tool in a Node project names the
    // tool, and the tool's reads are not the test JVM's. This test names `npm` and reads the file
    // under a name built at run time, standing in for the tool's read.
    @Test
    fun `a Node project a test runs a Node tool in stays a change`(@TempDir dir: File) {
        val tool = source(
            "src/test/java/dev/sample/A1UiTest.java",
            """
            package dev.sample;
            import java.io.File;
            import java.nio.file.Files;
            import java.nio.file.Paths;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1UiTest {
                @Test void builds() throws Exception {
                    new ProcessBuilder("npm", "test").directory(new File(${builtAtRunTime("ui")}));
                    assertEquals("1", Files.readString(Paths.get(${builtAtRunTime("ui/version.txt")})).trim());
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1UiTest", Aim.Forced("unmappable-paths"),
            listOf(other, first, tool, classOrderByName, "ui/package.json" to "{}", "ui/version.txt" to "1"),
        ) { File(it, "ui/version.txt").writeText("2") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
        assertKept(dir, "node-project", "named-in-classes")
    }

    /** `logs/`, whole and ignored by git, holding [log] when given. */
    private fun ignoredLogs(log: String? = null) =
        listOfNotNull("logs/.gitignore" to "*\n", log?.let { "logs/app.log" to it })

    /** Runs last and alone uses `Last`, so an edit to `Last` selects it and nothing before it. */
    private val last = listOf(
        source("src/main/java/dev/sample/Last.java", "package dev.sample;\npublic class Last { public int one() { return 1; } }"),
        source(
            "src/test/java/dev/sample/B1LastTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class B1LastTest { @Test void one() { assertEquals(1, new Last().one()); } }
            """,
        ),
    )

    /** Rewrites the ignored log, with an edit git reports beside it. */
    private fun rewriteLog(dir: File, text: String) {
        File(dir, "logs/app.log").writeText(text)
        File(dir, "src/main/java/dev/sample/Last.java").apply { writeText(readText().replace("return 1;", "return 2 - 1;")) }
    }

    private fun unreadWrites(on: Boolean) = minimalBuild + "\nyoriwake { testWrittenPathsUnread.set($on) }\n"

    // Track: code reading. Boundary: `testWrittenPathsUnread` leaves out an untracked file no test JVM
    // opened. This test asks only for its size, which opens nothing, so its change skips it. A limit
    // of the setting; without it the file runs every test.
    @Test
    fun `an ignored file a test only asks the size of is skipped under testWrittenPathsUnread, and forces without it`(@TempDir dir: File) {
        listOf(true to Outcome.GAP, false to Outcome.HELD_BY_FORCE).forEach { (on, expected) ->
            val result = attempt(
                File(dir, "$on").apply { mkdirs() }, "dev.sample.A1SizeTest", Aim.Forced("unmappable-paths"),
                last + ignoredLogs("one") + sizeChecker("logs/app.log", 3) + classOrderByName, buildScript = unreadWrites(on),
            ) { rewriteLog(it, "three") }

            assertOutcome(expected, result)
        }
    }

    // Track: code reading. Boundary: the capture's reads are all `testWrittenPathsUnread` knows. This
    // test records its golden file when it is missing and compares with it from then on, so the
    // capture that created the file holds no read of it. A limit of the setting; without it the file
    // runs every test.
    @Test
    fun `a golden file a test wrote at capture and reads from then on is skipped under testWrittenPathsUnread, and forces without it`(
        @TempDir dir: File,
    ) {
        val golden = source(
            "src/test/java/dev/sample/A1GoldenTest.java",
            """
            package dev.sample;
            import java.io.File;
            import java.io.FileInputStream;
            import java.io.FileOutputStream;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1GoldenTest {
                @Test void matches() throws Exception {
                    File golden = new File(${builtAtRunTime("logs/app.log")});
                    if (!golden.exists()) {
                        try (FileOutputStream out = new FileOutputStream(golden)) { out.write('1'); }
                        return;
                    }
                    try (FileInputStream in = new FileInputStream(golden)) { assertEquals('1', in.read()); }
                }
            }
            """,
        )
        listOf(true to Outcome.GAP, false to Outcome.HELD_BY_FORCE).forEach { (on, expected) ->
            val result = attempt(
                File(dir, "$on").apply { mkdirs() }, "dev.sample.A1GoldenTest", Aim.Forced("unmappable-paths"),
                last + ignoredLogs() + golden + classOrderByName, buildScript = unreadWrites(on),
            ) { rewriteLog(it, "2") }

            assertOutcome(expected, result)
        }
    }

    // Track: code reading. Boundary: `looseSourcesUnread` leaves out a tracked source file in no source
    // set that no test JVM opened. This test asks only whether it exists, which opens nothing, so its
    // deletion skips it. A limit of the setting; without it the file runs every test.
    @Test
    fun `a script a test only asks for is skipped under looseSourcesUnread once deleted, and forces without it`(@TempDir dir: File) {
        val exists = source(
            "src/test/java/dev/sample/A1ExistsTest.java",
            """
            package dev.sample;
            import java.io.File;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            class A1ExistsTest {
                @Test void exists() { assertTrue(new File(${builtAtRunTime(".jbang/Launcher.java")}).exists()); }
            }
            """,
        )
        listOf(true to Outcome.GAP, false to Outcome.HELD_BY_FORCE).forEach { (on, expected) ->
            val result = attempt(
                File(dir, "$on").apply { mkdirs() }, "dev.sample.A1ExistsTest", Aim.Forced("unmappable-paths"),
                last + exists + classOrderByName + (".jbang/Launcher.java" to "class Launcher {}\n"),
                buildScript = minimalBuild + "\nyoriwake { looseSourcesUnread.set($on) }\n",
            ) { File(it, ".jbang/Launcher.java").delete() }

            assertOutcome(expected, result)
        }
    }

    // Track: code reading. Boundary: a Node project's build output a task the tests depend on
    // writes into the project, ignored by git, and read by a test. The change to the project's
    // source is left out, but the output counts by content: written after the capture's snapshot,
    // it is a changed path whose reader runs. (Had the snapshot seen it, its rewrite after the build
    // was configured would leave the change set stale, and the whole suite would run.)
    @Test
    fun `a Node project's ignored build output a test reads, rebuilt before the tests, runs its reader`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1ReaderTest", Aim.Row("shares-jvm-ignored-path"),
            listOf(
                other, first, reader("ui/dist/App.vue", "v1"), classOrderByName,
                ".gitignore" to "ui/dist/\n", "ui/package.json" to "{}", "ui/src/App.vue" to "v1",
            ),
            buildScript = minimalBuild +
                "\nval uiBuild = tasks.register<Copy>(\"uiBuild\") { from(\"ui/src\"); into(\"ui/dist\") }\n" +
                "tasks.test { dependsOn(uiBuild) }\n",
        ) { File(it, "ui/src/App.vue").writeText("v2") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    /** A test of [body], named A1ReaderTest, with [members] beside it. */
    private fun readerOf(body: String, members: String = "") = source(
        "src/test/java/dev/sample/A1ReaderTest.java",
        """
        package dev.sample;
        import java.io.*;
        import java.nio.ByteBuffer;
        import java.nio.channels.SeekableByteChannel;
        import java.nio.charset.StandardCharsets;
        import java.nio.file.*;
        import java.util.Set;
        import java.util.stream.Stream;
        import org.junit.jupiter.api.*;
        import static org.junit.jupiter.api.Assertions.*;
        class A1ReaderTest {
            $members
            @Test void reads() throws Exception { $body }
        }
        """,
    )

    private val reads = "A1ReaderTest"
    private val guide = "docs/guide.md"

    /** An attempt whose target is [reader], over documentation the defaults leave out. */
    private fun documented(
        dir: File, reader: Pair<String, String>, build: String = minimalBuild, vararg files: Pair<String, String>, aim: Aim = Aim.Row("shares-jvm-ignored-path"),
        change: (File) -> Unit = { File(it, guide).writeText("two") },
    ) = attempt(
        dir, "dev.sample.$reads", aim, listOf(other, first, reader, classOrderByName, guide to "one", *files), buildScript = build, change = change,
    )

    // Track: code reading. Boundary: reads are hooked where the default file system opens a file by its
    // path. A SecureDirectoryStream opens one by its name relative to the directory it holds open.
    @Test
    fun `a document read through a secure directory stream runs that test`(@TempDir dir: File) {
        val reader = readerOf(
            """
            try (DirectoryStream<Path> docs = Files.newDirectoryStream(Paths.get("docs"))) {
                assertTrue(docs instanceof SecureDirectoryStream, "this JDK opens none here");
                Path name = Paths.get(${builtAtRunTime("guide.md")});
                try (SeekableByteChannel in = ((SecureDirectoryStream<Path>) docs).newByteChannel(name, Set.of(StandardOpenOption.READ))) {
                    ByteBuffer bytes = ByteBuffer.allocate(16);
                    int read = in.read(bytes);
                    assertEquals("one", new String(bytes.array(), 0, read, StandardCharsets.UTF_8));
                }
            }
            """,
        )
        // On Linux every JDK opens a secure stream; on macOS only a recent one does.
        val build = minimalBuild.replace(
            "tasks.test { useJUnitPlatform() }",
            "tasks.test {\n    useJUnitPlatform()\n    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })\n}\n" +
                "tasks.withType<JavaCompile>().configureEach { options.release.set(17) }",
        )
        val result = documented(dir, reader, build, "gradle.properties" to "org.gradle.java.installations.auto-download=false\n")

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a file that was not there is kept by the place its directory has, here
    // through a link git tracks, so a document added to the linked directory is one the test asked for.
    @Test
    fun `a document added where a test found none through a linked directory runs that test`(@TempDir dir: File) {
        val reader = readerOf(
            """
            String found;
            try { found = Files.readString(Paths.get("pages", ${builtAtRunTime("news.md")})); } catch (NoSuchFileException none) { found = "none"; }
            assertEquals("none", found);
            """,
        )
        Files.createSymbolicLink(dir.toPath().resolve("pages"), Paths.get("docs"))
        val result = documented(dir, reader) { File(it, "docs/news.md").writeText("two") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: the missing file is kept as the test spelt it, and git names the one
    // added in another letter case, which a file system that ignores case takes for the same.
    @Test
    fun `a document added in another letter case than the test asked for runs that test`(@TempDir dir: File) {
        File(dir, "probe").writeText("")
        org.junit.jupiter.api.Assumptions.assumeTrue(File(dir, "PROBE").exists(), "this file system tells letter cases apart")
        File(dir, "probe").delete()
        val reader = readerOf(
            """
            String found;
            try { found = Files.readString(Paths.get("docs", ${builtAtRunTime("NEWS.md")})); } catch (NoSuchFileException none) { found = "none"; }
            assertEquals("none", found);
            """,
        )
        val result = documented(dir, reader) { File(it, "docs/news.md").writeText("two") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: campaign. Boundary: the test only asks whether the file is there, so its class's text is all that names it, and
    // the file system takes the added one's ASCII name for that text.
    @Test
    fun `a document added as STRASSE where a test asked whether one with a sharp s exists runs that test`(@TempDir dir: File) {
        File(dir, "stra\u00dfe").writeText("")
        org.junit.jupiter.api.Assumptions.assumeTrue(File(dir, "STRASSE").exists(), "this file system tells the two names apart")
        File(dir, "stra\u00dfe").delete()
        val reader = readerOf("""assertEquals(false, Files.exists(Paths.get("docs/stra\u00dfe.md")));""")
        val result = documented(dir, reader, aim = Aim.Forced("unmappable-paths")) { File(it, "docs/STRASSE.md").writeText("two") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the query is made by the stream's code through a method reference,
    // which must count as the test's own call and not the JDK's.
    @Test
    fun `under attributeReadsStrict a document whose size a stream asks through a method reference runs that test`(@TempDir dir: File) {
        val reader = readerOf("""assertEquals(3L, Stream.of(new File("docs", ${builtAtRunTime("guide.md")})).mapToLong(File::length).sum());""")
        val result = documented(dir, reader, minimalBuild + "\nyoriwake { attributeReadsStrict.set(true) }\n") {
            File(it, guide).writeText("longer")
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a query first made in a teardown is dated after its class's tests, as
    // a read there is, so the class before it owns it.
    @Test
    fun `under attributeReadsStrict a document whose size only a teardown asks runs that class`(@TempDir dir: File) {
        val reader = readerOf(
            "assertTrue(true);",
            """@AfterAll static void sized() throws Exception { assertEquals(3L, Files.size(Paths.get("docs", ${builtAtRunTime("guide.md")}))); }""",
        )
        val result = documented(dir, reader, minimalBuild + "\nyoriwake { attributeReadsStrict.set(true) }\n", aim = Aim.Row("SHARES_JVM_WITH_CHANGE")) {
            File(it, guide).writeText("longer")
        }

        kotlin.test.assertTrue(result.outcome == Outcome.HELD_BY_RULE || result.outcome == Outcome.OFF_TARGET, result.toString())
    }

    // Track: code reading. Boundary: a read in a teardown belongs to the classes back to the last test that
    // passed. The class after it is skipped whole by an assumption, and the path was read before the
    // teardown made it a link to the document.
    @Test
    fun `a document a teardown reads through a link it made where the test read before runs that class`(@TempDir dir: File) {
        val reader = readerOf(
            """
            Files.createDirectories(COPY.getParent());
            Files.writeString(COPY, "own");
            assertEquals("own", Files.readString(COPY));
            """,
            """
            static final Path COPY = Paths.get("build", "tmp-docs", "page.txt");
            @AfterAll static void linked() throws Exception {
                Files.delete(COPY);
                Files.createSymbolicLink(COPY, Paths.get("docs", ${builtAtRunTime("guide.md")}).toAbsolutePath());
                try { assertEquals("one", new String(new FileInputStream(COPY.toFile()).readAllBytes(), StandardCharsets.UTF_8)); }
                finally { Files.delete(COPY); }
            }
            """,
        )
        val skipped = source(
            "src/test/java/dev/sample/A2SkippedTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.*;
            class A2SkippedTest {
                @BeforeAll static void never() { Assumptions.assumeTrue(false); }
                @Test void skipped() {}
            }
            """,
        )
        val result = documented(dir, reader, minimalBuild, skipped, aim = Aim.Row("SHARES_JVM_WITH_CHANGE"))

        kotlin.test.assertTrue(result.outcome == Outcome.HELD_BY_RULE || result.outcome == Outcome.OFF_TARGET, result.toString())
    }

    // Track: code reading. Boundary: testWrittenPathsUnread keeps a file a test read, or read through a
    // directory above it. The test opens this one by the name of a link beside its real directory.
    @Test
    fun `under testWrittenPathsUnread a file read through a link to its untracked directory still forces`(@TempDir dir: File) {
        val reader = readerOf("""assertEquals("one", Files.readString(Paths.get("runs", "current", ${builtAtRunTime("state.dat")})));""")
        File(dir, "runs/first").mkdirs()
        File(dir, "runs/first/state.dat").writeText("one")
        Files.createSymbolicLink(dir.toPath().resolve("runs/current"), Paths.get("first"))
        val build = minimalBuild + "\nyoriwake { testWrittenPathsUnread.set(true) }\n"
        build(dir, "build.gradle.kts" to build, other, first, reader, classOrderByName)
        committedWithout(dir, "runs/")
        runner(dir, "test").build()
        val results = File(dir, "build/test-results/test/TEST-dev.sample.$reads.xml")
        kotlin.test.assertEquals(true, passedIn(results))
        File(dir, "build/test-results").deleteRecursively()
        // Read by nothing, so left out: the sibling run without the breaking detail.
        File(dir, "runs/first/state.dat").writeText("two")

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").run().output
        val ran = passedIn(results)
        val notes = decisions(File(dir, ".gradle/yoriwake"), "dev.sample.$reads").first
        runner(dir, "test", "--rerun", "-Pyoriwake.disabled").run()

        kotlin.test.assertEquals(false, passedIn(results), "the change does not fail the target")
        kotlin.test.assertEquals(false, ran, "the target did not run")
        kotlin.test.assertTrue("unmappable-paths" in forcedKinds(notes), notes.toString())
        kotlin.test.assertContains(output, "(read-at-capture)")
    }

    /** As `committed`, with [ignored] left out of git as well. */
    private fun committedWithout(dir: File, ignored: String) {
        ignoreBuildOutputs(dir)
        File(dir, ".gitignore").appendText("\n$ignored\n")
        git(dir, "init")
        commit(dir, "base")
    }

    // Track: code reading. Boundary: ideStateStrict still passes over an untracked IDE file. This one the
    // base tracks, and the change takes it out of the index as it edits it.
    @Test
    fun `under ideStateStrict an IDE file edited as git stops tracking it runs every test`(@TempDir dir: File) {
        val style = ".idea/codeStyles/Project.xml"
        val reader = readerOf("""assertEquals("one", Files.readString(Paths.get(${builtAtRunTime(style)})));""")
        val result = documented(
            dir, reader, minimalBuild + "\nyoriwake { ideStateStrict.set(true) }\n", style to "one", aim = Aim.Forced("unmappable-paths"),
        ) {
            git(it, "rm", "--cached", style)
            File(it, style).writeText("two")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the map was recorded without the setting, so it holds no query of the
    // document's size, and only the command line of the selecting run turns the setting on.
    @Test
    fun `attributeReadsStrict given on the command line alone trusts no map recorded without it`(@TempDir dir: File) {
        val reader = readerOf("""assertEquals(3L, Files.size(Paths.get("docs", ${builtAtRunTime("guide.md")})));""")
        val result = settledAttempt(
            dir, "dev.sample.$reads", Aim.Forced("environment-changed"),
            listOf(other, first, reader, classOrderByName, guide to "one", "docs/other.md" to "one"), minimalBuild,
            recorded = Run(), settled = Run(),
            moved = Run(listOf("-Pyoriwake.attributeReadsStrict")) { File(it, guide).writeText("longer") },
        ) { File(it, "docs/other.md").writeText("two") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    /** [name], a document the defaults leave out, read as the pieces [asked] say; the file system must take both for one file. */
    private fun readAs(dir: File, name: String, asked: String, before: String?, forms: Pair<String, String>): Result {
        File(dir, forms.first).writeText("")
        org.junit.jupiter.api.Assumptions.assumeTrue(File(dir, forms.second).exists(), "this file system tells the two names apart")
        File(dir, forms.first).delete()
        val reader = source(
            "src/test/java/dev/sample/A1SpelledTest.java",
            "package dev.sample;\nimport java.nio.file.*;\nclass A1SpelledTest { @org.junit.jupiter.api.Test void asBefore() throws Exception {\nString text = \"none\";\n" +
                "try { text = Files.readString(Path.of(String.join(\"\", $asked))); } catch (NoSuchFileException none) { }\n" +
                "org.junit.jupiter.api.Assertions.assertEquals(\"${before ?: "none"}\", text); } }",
        )
        return attempt(
            dir, "dev.sample.A1SpelledTest", Aim.Row("shares-jvm-ignored-path"),
            listOfNotNull(other, first, reader, classOrderByName, before?.let { name to it }, "docs/index.md" to "index"),
            buildScript = minimalBuild.replace("useJUnitPlatform()", "useJUnitPlatform(); setForkEvery(1)"),
        ) { File(it, name).writeText("changed") }
    }

    // Track: code reading. Boundary: the document is there and read, under another letter case than the one git lists it by.
    @Test
    fun `an edited document a test read in another letter case runs that test`(@TempDir dir: File) {
        assertOutcome(Outcome.HELD_BY_RULE, readAs(dir, "docs/Guide.md", "\"Docs/GU\", \"IDE.md\"", "as it was", "probe" to "PROBE"))
    }

    // Track: code reading. Boundary: the two names differ by more than case, one letter to two, and the file system takes them for one.
    @Test
    fun `a document added as two letters where a test asked for one ligature runs that test`(@TempDir dir: File) {
        assertOutcome(Outcome.HELD_BY_RULE, readAs(dir, "docs/office.md", "\"docs/o\\ufb03\", \"ce.md\"", null, "office" to "o\ufb03ce"))
    }

    // Track: code reading. Boundary: the setting leaves out a script no source set holds and no script of the build names. A comment names its directory.
    @Test
    fun `under looseSourcesUnread a script whose directory a comment of the build script names forces once deleted`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1ThereTest", Aim.Forced("unmappable-paths"),
            listOf(
                other, first, classOrderByName, ".scripts/Launcher.java" to "class Launcher {}\n",
                source(
                    "src/test/java/dev/sample/A1ThereTest.java",
                    "package dev.sample;\nclass A1ThereTest { @org.junit.jupiter.api.Test void there() { org.junit.jupiter.api.Assertions.assertTrue(new java.io.File(String.join(\"\", \".scr\", \"ipts/Laun\", \"cher.java\")).exists()); } }",
                ),
            ),
            buildScript = minimalBuild + "\n// See .Scripts/ for the launchers.\nyoriwake { looseSourcesUnread.set(true) }\n",
        ) { File(it, ".scripts/Launcher.java").delete() }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }
}
