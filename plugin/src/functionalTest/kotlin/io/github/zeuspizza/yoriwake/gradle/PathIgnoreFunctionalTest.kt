package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `pathIgnore`: declared paths leave the change set, protected paths stay, and every use is named. */
class PathIgnoreFunctionalTest : FunctionalTestSupport() {

    /** A build declaring [entries] alone: the defaults are off, so each test sees only its own entries. */
    private fun declaring(vararg entries: String, extra: String = "") =
        minimalBuild + "\n$extra\nyoriwake { pathIgnoreDefaults.set(false); pathIgnore.addAll(${entries.joinToString { "\"$it\"" }}) }\n"

    private val guide = "docs/guide.md" to "# Guide\n"

    /** The two-class sample and [sources], committed and captured, with the test results cleared. */
    private fun captured(dir: File, buildScript: String, vararg sources: Pair<String, String>) {
        build(dir, "build.gradle.kts" to buildScript, oneClass, oneTest, secondClass, secondTest, classOrderByName, *sources)
        committed(dir)
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
    }

    private fun selecting(dir: File, vararg extra: String) =
        runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", *extra).build().output

    private fun explained(dir: File): String {
        runner(dir, "yoriwakeExplainTest", "-Pyoriwake.base=HEAD").build()
        return File(mapDir(dir), "explain.json").readText()
    }

    private fun mapDir(dir: File) = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)

    /**
     * A test that reads [path] by walking its top directory, links followed, for files of its
     * extension, so no compiled class holds its name, and that passes whatever the file says.
     */
    private fun reader(name: String, path: String) = "src/test/java/dev/sample/$name.java" to """
        package dev.sample;
        import java.nio.file.FileVisitOption;
        import java.nio.file.Files;
        import java.nio.file.Path;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertTrue;
        class $name {
            @Test void reads() throws Exception {
                int read = 0;
                try (var files = Files.walk(Path.of("${path.substringBefore('/')}"), FileVisitOption.FOLLOW_LINKS)) {
                    for (var f : (Iterable<Path>) files::iterator)
                        if (Files.isRegularFile(f) && f.toString().endsWith(".${path.substringAfterLast('.')}")) read += Files.readString(f).length();
                }
                assertTrue(read > 0);
            }
        }
    """.trimIndent()

    private val laterTest = "src/test/java/dev/sample/ZuluTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        class ZuluTest { @Test void passes() {} }
    """.trimIndent()

    @Test
    fun `a change to declared paths only runs nothing extra and names each path`(@TempDir dir: File) {
        captured(dir, declaring("docs/**"), guide)
        File(dir, "docs/guide.md").writeText("# Guide, again\n")
        File(dir, "docs/new.md").writeText("# New, untracked\n")

        val output = selecting(dir)

        assertEquals(emptySet(), ranTests(dir), output)
        val notes = decisionNotes(dir)
        assertEquals("narrowed", notes["outcome"], output)
        assertEquals("2", notes["paths-ignored"], output)
        assertContains(notes["input.yoriwake.change.ignored"].orEmpty(), "docs/guide.md")
        assertContains(output, "pathIgnore left out 2 changed paths (2 by 'docs/**'): docs/guide.md, docs/new.md")

        val explanation = explained(dir)
        assertContains(explanation, """{ "path": "docs/guide.md", "entry": "docs/**", "evidence": "not-read" }""")
        assertContains(explanation, """"fullRun": false""")
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "links need a privilege there")
    fun `documentation read through a link made where the test found nothing before runs that test`(@TempDir dir: File) {
        val reader = "src/test/java/dev/sample/LatestTest.java" to """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertThrows;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            class LatestTest {
                @Test void reads() throws Exception {
                    Path latest = Path.of("docs", "latest");
                    assertThrows(java.io.IOException.class, () -> Files.readString(latest));
                    Path found;
                    try (var files = Files.list(latest.getParent())) { found = files.findFirst().get().getFileName(); }
                    Files.createSymbolicLink(latest, found);
                    try { assertTrue(Files.readString(latest).startsWith("#")); } finally { Files.delete(latest); }
                }
            }
        """.trimIndent()
        captured(dir, minimalBuild, guide, reader)
        File(dir, "docs/guide.md").writeText("# Guide, again\n")

        val output = selecting(dir)

        assertTrue("LatestTest" in ranTests(dir).joinToString(), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
    }

    @Test
    fun `documentation a test asked for in vain in another letter case runs that test where the file system finds it so`(@TempDir dir: File) {
        val asking = "src/test/java/dev/sample/NewsTest.java" to """
            package dev.sample;
            import java.io.IOException;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import org.junit.jupiter.api.Test;
            class NewsTest {
                @Test void asks() throws Exception {
                    try { Files.readString(Path.of("docs", "news".toUpperCase() + ".md")); } catch (IOException missing) { }
                }
            }
        """.trimIndent()
        captured(dir, declaring("docs/**"), guide, asking)
        File(dir, "docs/news.md").writeText("# News\n")
        val found = File(dir, "docs/NEWS.md").exists()

        val output = selecting(dir)

        assertEquals(found, "NewsTest" in ranTests(dir).joinToString(), output)
        assertEquals(if (found) "true" else null, decisionNotes(dir)["input.yoriwake.change.ignoresCase"]?.ifEmpty { null }, output)
    }

    @Test
    fun `a build that still sets notReadByTests is told it is deprecated`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to minimalBuild + "\nyoriwake { notReadByTests.add(\"docs/*\") }\n", oneClass, oneTest)

        val output = runner(dir, "help").build().output

        assertContains(output, "notReadByTests is deprecated and will be removed in a later release. Use pathIgnore")
    }

    @Test
    fun `with nothing set a change to documentation and CI configuration only runs nothing extra`(@TempDir dir: File) {
        captured(dir, minimalBuild, guide, "README.md" to "# Sample\n", ".github/workflows/ci.yml" to "on: push\n")
        File(dir, "README.md").writeText("# Sample, again\n")
        File(dir, "docs/guide.md").writeText("# Guide, again\n")
        File(dir, ".github/workflows/ci.yml").writeText("on: pull_request\n")

        val output = selecting(dir)

        assertEquals(emptySet(), ranTests(dir), output)
        val notes = decisionNotes(dir)
        assertEquals("narrowed", notes["outcome"], output)
        assertEquals("3", notes["paths-ignored"], output)
        assertContains(notes["input.yoriwake.change.ignored"].orEmpty(), "default:docs/")
        assertContains(
            output,
            "pathIgnore left out 3 changed paths (1 by 'default:.github/', 1 by 'default:**/README*', " +
                "1 by 'default:docs/'): .github/workflows/ci.yml, README.md, docs/guide.md",
        )

        val explanation = explained(dir)
        assertContains(explanation, """{ "path": "docs/guide.md", "entry": "docs/", "evidence": "not-read", "default": true }""")
        assertContains(explanation, """"fullRun": false""")
    }

    @Test
    fun `with the defaults turned off a change to documentation forces as before`(@TempDir dir: File) {
        captured(dir, minimalBuild + "\nyoriwake { pathIgnoreDefaults.set(false) }\n", guide)
        File(dir, "docs/guide.md").writeText("# Guide, again\n")

        val output = selecting(dir)

        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"], output)
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir), output)
        assertFalse("pathIgnore left out" in output, output)
        assertContains(output, "List \"docs/guide.md\" in pathIgnore if no test or build step reads it.")

        val explanation = explained(dir)
        assertContains(explanation, """"fullRun": true""")
        assertFalse(""""default": true""" in explanation, explanation)
    }

    @Test
    fun `a stock test task with JaCoCo declares no input under the root beyond its classpath and classes`(
        @TempDir dir: File,
    ) {
        // What the defaults' task-input rule relies on: otherwise every build would keep them.
        val listing = """
            tasks.register("extraInputs") {
                val test = tasks.test.get()
                val inputs = test.inputs.files
                val within = test.classpath + test.testClassesDirs
                val root = rootDir
                doLast {
                    val owned = within.files
                    inputs.files.filter { it.startsWith(root) && owned.none { o -> it.startsWith(o) } }
                        .forEach { println("extra input: " + it) }
                    println("inputs listed")
                }
            }
        """.trimIndent()
        build(dir, "build.gradle.kts" to minimalBuild + "\n" + listing + "\n", oneClass, oneTest)

        val output = runner(dir, "extraInputs").build().output

        assertContains(output, "inputs listed")
        assertFalse("extra input:" in output, output)
    }

    @Test
    fun `a default-matched path stays when the test task declares an input of its own under the root`(
        @TempDir dir: File,
    ) {
        captured(dir, minimalBuild + "\ntasks.test { inputs.dir(\"docs\") }\n", guide)
        File(dir, "docs/guide.md").writeText("# Guide, again\n")

        val output = selecting(dir)

        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"], output)
        assertContains(output, "pathIgnore entry 'default:docs/' matches docs/guide.md, which stays in the change set (task-input)")
        assertContains(
            explained(dir),
            """{ "path": "docs/guide.md", "entry": "docs/", "protection": "task-input", "default": true }""",
        )
    }

    @Test
    fun `a declared path under src stays in the change set, and a forced run still names what it left out`(
        @TempDir dir: File,
    ) {
        captured(dir, declaring("**/*.md"), guide, "src/test/resources/expected.md" to "expected\n")
        File(dir, "docs/guide.md").writeText("# Guide, again\n")
        File(dir, "src/test/resources/expected.md").writeText("expected, again\n")

        val output = selecting(dir)

        val notes = decisionNotes(dir)
        assertEquals("unmappable-paths", notes["full-run-kind"], output)
        assertEquals("1", notes["paths-ignored"], output)
        assertContains(output, "pathIgnore entry '**/*.md' matches src/test/resources/expected.md, which stays in the change set (source-set)")
        assertContains(
            explained(dir),
            """{ "path": "src/test/resources/expected.md", "entry": "**/*.md", "protection": "source-set" }""",
        )
    }

    @Test
    fun `a declared file under src that no source set holds runs nothing extra`(@TempDir dir: File) {
        captured(dir, declaring("**/changes.xml"), "src/changes/changes.xml" to "<document/>\n")
        File(dir, "src/changes/changes.xml").writeText("<document><release/></document>\n")

        val output = selecting(dir)

        assertEquals(emptySet(), ranTests(dir), output)
        assertEquals("1", decisionNotes(dir)["paths-ignored"], output)
        assertContains(output, "pathIgnore left out 1 changed paths (1 by '**/changes.xml'): src/changes/changes.xml")
    }

    @Test
    fun `a test that read a declared file under src at capture runs, with every later test in its JVM`(@TempDir dir: File) {
        captured(
            dir, declaring("**/changes.xml"), "src/changes/changes.xml" to "<document/>\n",
            reader("ChangesTest", "src/changes/changes.xml"), laterTest,
        )
        File(dir, "src/changes/changes.xml").writeText("<document><release/></document>\n")

        val output = selecting(dir)

        assertEquals(setOf("dev.sample.ChangesTest", "dev.sample.ZuluTest"), ranTests(dir), output)
        assertContains(output, "src/changes/changes.xml was read at capture")
    }

    @Test
    fun `a declared path beside a source change runs what the source change alone runs`(@TempDir dir: File) {
        captured(dir, declaring("docs/**"), guide)
        File(dir, "docs/guide.md").writeText("# Guide, again\n")
        changeBeta(dir)

        val output = selecting(dir)

        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), output)
    }

    @Test
    fun `a test that read a declared path at capture runs, with every later test in its JVM`(@TempDir dir: File) {
        captured(
            dir, declaring("docs/**"), "docs/snippets.md" to "snippet\n",
            reader("DocsTest", "docs/snippets.md"), laterTest,
        )
        File(dir, "docs/snippets.md").writeText("snippet, again\n")

        val output = selecting(dir)

        assertEquals(setOf("dev.sample.DocsTest", "dev.sample.ZuluTest"), ranTests(dir), output)
        assertContains(output, "docs/snippets.md was read at capture")
        assertEquals("SHARES_JVM_WITH_CHANGE", decisionReasons(dir).filterKeys { "DocsTest" in it }.values.single(), output)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "git for Windows records a link as a plain file unless core.symlinks is on")
    fun `a test that reads through a declared link to a directory runs when the link moves`(@TempDir dir: File) {
        File(dir, "docs").mkdirs()
        val link = File(dir, "docs/current").toPath()
        Files.createSymbolicLink(link, Paths.get("../data/v1"))
        captured(
            dir, declaring("docs/**"), "data/v1/sample.txt" to "one\n", "data/v2/sample.txt" to "two\n",
            reader("DocsTest", "docs/current/sample.txt"), laterTest,
        )
        Files.delete(link)
        Files.createSymbolicLink(link, Paths.get("../data/v2"))

        val output = selecting(dir)

        assertEquals(setOf("dev.sample.DocsTest", "dev.sample.ZuluTest"), ranTests(dir), output)
        assertContains(output, "docs/current was read at capture")
        assertEquals("SHARES_JVM_WITH_CHANGE", decisionReasons(dir).filterKeys { "DocsTest" in it }.values.single(), output)
    }

    /** The defaults take `docs/` and `*.md` for no test's input; the link makes one of them a test's, the other's name is no source set's. */
    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "git for Windows records a link as a plain file unless core.symlinks is on")
    fun `documentation a tracked link puts among the tests' files counts, and another name of it elsewhere does not`(@TempDir dir: File) {
        File(dir, "src/test").mkdirs()
        Files.createSymbolicLink(File(dir, "src/test/data").toPath(), Paths.get("../../docs/examples"))
        Files.createSymbolicLink(File(dir, ".assistantrules").toPath(), Paths.get("AGENTS.md"))
        captured(
            dir, minimalBuild, "docs/examples/dev/A.java" to "package dev;\nclass A {}\n", "AGENTS.md" to "# Rules\n",
            "src/test/java/dev/sample/LinkTest.java" to """
                package dev.sample;
                import java.nio.file.*;
                class LinkTest {
                    @org.junit.jupiter.api.Test void oneFile() throws Exception {
                        try (var files = Files.walk(Path.of("src/test/data"), FileVisitOption.FOLLOW_LINKS)) {
                            org.junit.jupiter.api.Assertions.assertEquals(1, files.filter(Files::isRegularFile).count());
                        }
                    }
                }
            """.trimIndent(),
        )
        File(dir, "AGENTS.md").writeText("# Rules, again\n")
        val rules = selecting(dir)
        assertEquals(emptySet(), ranTests(dir), rules)

        for (added in listOf("docs/examples/dev/B.java", "docs/examples/b.txt")) {
            val file = File(dir, added).apply { writeText("package dev;\nclass B {}\n") }
            val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").run().output
            assertContains(output, "LinkTest > oneFile() FAILED", message = added)
            assertContains(output, "$added as src/test/data/${added.removePrefix("docs/examples/")}")
            file.delete()
        }
    }

    @Test
    fun `a test that read a declared source file at capture runs`(@TempDir dir: File) {
        captured(
            dir, declaring("docs/**"), "docs/snippets/Example.kt" to "fun main() {}\n",
            reader("DocsTest", "docs/snippets/Example.kt"), laterTest,
        )
        File(dir, "docs/snippets/Example.kt").writeText("fun main() { println() }\n")

        val output = selecting(dir)

        assertEquals(setOf("dev.sample.DocsTest", "dev.sample.ZuluTest"), ranTests(dir), output)
    }

    @Test
    fun `a declared file the build copies onto the test classpath runs the test that reads the copy`(
        @TempDir dir: File,
    ) {
        captured(
            dir, declaring("**/*.md", extra = "tasks.processResources { from(\"CHANGELOG.md\") }"),
            "CHANGELOG.md" to "# 1.0\n",
            "src/test/java/dev/sample/ChangelogTest.java" to """
                package dev.sample;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertTrue;
                class ChangelogTest {
                    @Test void reads() throws Exception {
                        int read = 0;
                        for (var root : java.util.Collections.list(ChangelogTest.class.getClassLoader().getResources(""))) {
                            if (!"file".equals(root.getProtocol())) continue;
                            try (var files = java.nio.file.Files.walk(java.nio.file.Path.of(root.toURI()))) {
                                for (var f : (Iterable<java.nio.file.Path>) files::iterator)
                                    if (f.toString().endsWith(".md")) read += java.nio.file.Files.readString(f).length();
                            }
                        }
                        assertTrue(read > 0);
                    }
                }
            """.trimIndent(),
        )
        File(dir, "CHANGELOG.md").writeText("# 1.1\n")

        val output = selecting(dir)

        assertContains(ranTests(dir), "dev.sample.ChangelogTest", output)
        assertContains(output, "pathIgnore left out 1 changed paths")
    }

    @Test
    fun `editing the same declared file twice runs the task both times`(@TempDir dir: File) {
        captured(dir, declaring("docs/**"), guide)

        File(dir, "docs/guide.md").writeText("# Guide, once\n")
        val first = selecting(dir)
        File(dir, "docs/guide.md").writeText("# Guide, twice\n")
        val second = selecting(dir)

        assertContains(first, "pathIgnore left out 1 changed paths")
        assertContains(second, "pathIgnore left out 1 changed paths", message = "the second edit left the task up to date")
    }

    @Test
    fun `changing a declared submodule twice runs the task both times under the configuration cache`(@TempDir dir: File) {
        val data = File(dir, "vendor/data/a.txt").apply { parentFile.mkdirs() }
        data.writeText("one\n")
        git(data.parentFile, "init")
        commit(data.parentFile, "data")
        captured(dir, declaring("vendor/"))

        data.writeText("two\n")
        val first = selecting(dir, "--configuration-cache")
        data.writeText("three, longer\n")
        val second = selecting(dir, "--configuration-cache")

        val leftOut = "pathIgnore left out 1 changed paths (1 by 'vendor/'): vendor/data"
        assertContains(first, leftOut)
        assertContains(second, leftOut, message = "the second change left the task up to date")
    }

    @Test
    fun `a declared path outside a build below the repository root stays in the change set`(@TempDir dir: File) {
        val backend = File(dir, "backend").also { it.mkdirs() }
        build(backend, "build.gradle.kts" to declaring("docs/**"), oneClass, oneTest, secondClass, secondTest)
        File(backend, ".gitignore").writeText("build/\n.gradle/\n")
        File(dir, "docs/x.md").also { it.parentFile.mkdirs() }.writeText("x\n")
        git(dir, "init")
        commit(dir, "base")
        runner(backend, "test").build()
        File(backend, "build/test-results").deleteRecursively()
        File(dir, "docs/x.md").writeText("x, again\n")

        val output = runner(backend, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        assertContains(output, "matches docs/x.md, which stays in the change set (outside-root)")
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(backend), output)
    }

    @Test
    fun `a declared path a compiled test class names stays in the change set`(@TempDir dir: File) {
        captured(
            dir, declaring("*.md"), "README.md" to "# Readme\n",
            "src/test/java/dev/sample/ReadmeTest.java" to """
                package dev.sample;
                import java.nio.file.Files;
                import java.nio.file.Paths;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertTrue;
                class ReadmeTest {
                    @Test void exists() { assertTrue(Files.exists(Paths.get("README.md"))); }
                }
            """.trimIndent(),
        )
        File(dir, "README.md").writeText("# Readme, again\n")

        val output = selecting(dir)

        assertContains(output, "matches README.md, which stays in the change set (named-in-classes)")
        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"], output)
        assertContains(ranTests(dir), "dev.sample.ReadmeTest", output)
    }

    @Test
    fun `a declared path in a build this one includes stays in the change set`(@TempDir dir: File) {
        // No settings file of its own: what keeps it is that the build includes it.
        captured(
            dir, declaring("**/*.md"),
            "settings.gradle.kts" to "rootProject.name = \"sample\"\nincludeBuild(\"build-logic\")\n",
            "build-logic/build.gradle.kts" to "",
            "build-logic/README.md" to "# Logic\n",
        )
        File(dir, "build-logic/README.md").writeText("# Logic, again\n")

        val output = selecting(dir)

        assertContains(output, "matches build-logic/README.md, which stays in the change set (build-file)")
        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"], output)
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir), output)
    }

    /** A build of its own beside the root build's sources, as grails-core keeps `grails-forge`. */
    private val forge = arrayOf(
        "forge/settings.gradle" to "rootProject.name = 'forge'\n",
        "forge/sub/build.gradle" to "plugins { id 'java' }\n",
        "forge/infrastructure/shared.yaml" to "stack: one\n",
        "forge/sub/src/main/java/forge/Page.rocker.raw" to "@args ()\n",
    )

    private fun editForge(dir: File) {
        File(dir, "forge/infrastructure/shared.yaml").writeText("stack: two\n")
        File(dir, "forge/sub/build.gradle").writeText("plugins { id 'java-library' }\n")
        File(dir, "forge/sub/src/main/java/forge/Page.rocker.raw").writeText("@args (String title)\n")
    }

    @Test
    fun `a change inside another build the build does not include runs nothing extra`(@TempDir dir: File) {
        captured(dir, minimalBuild, *forge)
        editForge(dir)

        val output = selecting(dir)

        assertEquals(emptySet(), ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        assertContains(output, "pathIgnore left out 3 changed paths (3 by 'default:nested-build')")
        assertContains(output, "forge holds a build of its own that this build neither includes nor builds")
    }

    @Test
    fun `a change inside another build forces when the build includes it, even for plugins only`(@TempDir dir: File) {
        captured(dir, minimalBuild, *forge, "settings.gradle.kts" to "pluginManagement { includeBuild(\"forge\") }\nrootProject.name = \"sample\"\n")
        editForge(dir)

        val output = selecting(dir)

        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"], output)
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir), output)
    }

    @Test
    fun `a change inside another build forces when a test names it, the test task hands it over, or the defaults are off`(@TempDir dir: File) {
        val names = "src/test/java/dev/sample/ForgeTest.java" to """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Paths;
            import org.junit.jupiter.api.Test;
            class ForgeTest { @Test void runsIt() { Files.exists(Paths.get("forge")); } }
        """.trimIndent()
        val cases = listOf(
            "named-in-classes" to Triple(minimalBuild, arrayOf(names), true),
            "handed-to-tests" to Triple(minimalBuild + "\ntasks.test { systemProperty(\"samples\", file(\"forge\").absolutePath) }\n", emptyArray<Pair<String, String>>(), true),
            "defaults off" to Triple(minimalBuild + "\nyoriwake { pathIgnoreDefaults.set(false) }\n", emptyArray(), false),
        )
        cases.forEach { (case, setup) ->
            val (script, extra, matched) = setup
            val root = File(dir, case.replace(' ', '-')).also { it.mkdirs() }
            captured(root, script, *forge, *extra)
            editForge(root)

            val output = selecting(root)

            assertEquals("unmappable-paths", decisionNotes(root)["full-run-kind"], "$case: $output")
            assertContains(ranTests(root), "dev.sample.AlphaTest", "$case: $output")
            if (matched) assertContains(output, "which stays in the change set ($case)", message = case)
        }
    }

    @Test
    fun `a change inside another build or a Node project forces when only a doFirst hands its directory over`(@TempDir dir: File) {
        for ((at, files, edit) in listOf(Triple("forge", forge, ::editForge), Triple("ui", ui, ::editUi))) {
            val root = File(dir, at).also { it.mkdirs() }
            captured(root, minimalBuild + "\ntasks.test { val at = file(\"$at\").path; doFirst { (this as Test).systemProperty(\"samples\", at) } }\n", *files)
            edit(root)

            val output = selecting(root)

            assertEquals("path-handed-late", decisionNotes(root)["refusal-kind"], "$at: $output")
            assertContains(output, "a path in or above $at, and this run had left out changed files there")
            assertContains(ranTests(root), "dev.sample.AlphaTest", "$at: $output")
        }
    }

    /** A web UI beside the JVM build, with its own `package.json`, as kestra keeps `ui/`. */
    private val ui = arrayOf(
        "ui/package.json" to "{ \"name\": \"ui\" }\n",
        "ui/package-lock.json" to "{}\n",
        "ui/src/App.vue" to "<template/>\n",
        "ui/dist/index.html" to "<html/>\n",
    )

    private fun editUi(dir: File) {
        File(dir, "ui/src/App.vue").writeText("<template><main/></template>\n")
        File(dir, "ui/package-lock.json").writeText("{ \"lockfileVersion\": 3 }\n")
    }

    @Test
    fun `a change to a Node project beside the build, a docs site or an API dump runs nothing extra`(@TempDir dir: File) {
        captured(
            dir, minimalBuild, *ui,
            "site/intro.mdx" to "# Intro\n", "mkdocs.yml" to "site_name: sample\n", "api/jvm/sample.api" to "public final class A\n",
        )
        editUi(dir)
        File(dir, "site/intro.mdx").writeText("# Intro, again\n")
        File(dir, "mkdocs.yml").writeText("site_name: sample two\n")
        File(dir, "api/jvm/sample.api").writeText("public final class B\n")

        val output = selecting(dir)

        assertEquals(emptySet(), ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        assertContains(output, "pathIgnore left out 5 changed paths")
        assertContains(output, "2 by 'default:node-project'")
        assertContains(output, "1 by 'default:**/*.mdx'")
        assertContains(output, "1 by 'default:**/mkdocs.yml'")
        assertContains(output, "1 by 'default:**/api/**/*.api'")
        assertFalse("a build of its own" in output, output)
        assertContains(explained(dir), """"entry": "node-project"""")
    }

    @Test
    fun `a test that read a Node project's file at capture runs when it changes`(@TempDir dir: File) {
        captured(dir, minimalBuild, *ui, reader("UiTest", "ui/dist/index.html"), laterTest)
        File(dir, "ui/dist/index.html").writeText("<html><body/></html>\n")

        val output = selecting(dir)

        assertEquals(setOf("dev.sample.UiTest", "dev.sample.ZuluTest"), ranTests(dir), output)
        assertContains(output, "ui/dist/index.html was read at capture")
    }

    @Test
    fun `a change to a Node project forces when a test may run a Node tool there, it is handed over or a task input, or the defaults are off`(
        @TempDir dir: File,
    ) {
        val npm = "src/test/java/dev/sample/UiBuildTest.java" to """
            package dev.sample;
            import java.io.File;
            import org.junit.jupiter.api.Test;
            class UiBuildTest { @Test void builds() { new ProcessBuilder("npm", "test").directory(new File("ui")); } }
        """.trimIndent()
        val cases = listOf(
            "named-in-classes" to Triple(minimalBuild, arrayOf(npm), true),
            "handed-to-tests" to Triple(minimalBuild + "\ntasks.test { systemProperty(\"ui.dir\", file(\"ui\").absolutePath) }\n", emptyArray<Pair<String, String>>(), true),
            // An input inside the project is handed over as well; one elsewhere leaves only the gate.
            "task-input" to Triple(minimalBuild + "\ntasks.test { inputs.dir(\"assets\") }\n", arrayOf("assets/a.txt" to "a\n"), true),
            "defaults off" to Triple(minimalBuild + "\nyoriwake { pathIgnoreDefaults.set(false) }\n", emptyArray(), false),
        )
        cases.forEach { (case, setup) ->
            val (script, extra, matched) = setup
            val root = File(dir, case.replace(' ', '-')).also { it.mkdirs() }
            captured(root, script, *ui, *extra)
            editUi(root)

            val output = selecting(root)

            assertEquals("unmappable-paths", decisionNotes(root)["full-run-kind"], "$case: $output")
            assertContains(ranTests(root), "dev.sample.AlphaTest", "$case: $output")
            if (matched) assertContains(output, "pathIgnore entry 'default:node-project' matches ui/src/App.vue, which stays in the change set ($case)", message = case)
        }
    }

    @Test
    fun `a test class naming node keeps a Node project's change only when the build is strict about Node`(@TempDir dir: File) {
        val runsNode = "src/test/java/dev/sample/UiScriptTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            class UiScriptTest { @Test void builds() { new ProcessBuilder("node", "check.js"); } }
        """.trimIndent()
        listOf(false, true).forEach { strict ->
            val root = File(dir, "strict-$strict").also { it.mkdirs() }
            captured(root, minimalBuild + "\nyoriwake { pathIgnoreNodeStrict.set($strict) }\n", *ui, runsNode)
            editUi(root)

            val output = selecting(root)

            if (strict) {
                assertEquals("unmappable-paths", decisionNotes(root)["full-run-kind"], output)
                assertContains(output, "pathIgnore entry 'default:node-project' matches ui/src/App.vue, which stays in the change set (named-in-classes)")
                assertContains(explained(root), """"entry": "node-project", "protection": "named-in-classes"""")
            } else {
                assertEquals(emptySet(), ranTests(root), output)
                assertContains(output, "2 by 'default:node-project'")
            }
        }
    }

    @Test
    fun `strict keeps a Node project's change, and a setting the build gives or strict=false leaves it out`(@TempDir dir: File) {
        val runsNode = "src/test/java/dev/sample/UiScriptTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            class UiScriptTest { @Test void builds() { new ProcessBuilder("node", "check.js"); } }
        """.trimIndent()
        val explicit = "pathIgnoreDefaults.set(true); pathIgnoreNodeStrict.set(false)"
        listOf("strict" to "", "explicit" to explicit, "off" to "").forEach { (case, settings) ->
            val root = File(dir, case).also { it.mkdirs() }
            captured(root, minimalBuild + "\nyoriwake { strict.set(true); $settings }\n", *ui, runsNode)
            editUi(root)

            val output = if (case == "off") selecting(root, "-Pyoriwake.strict=false") else selecting(root)

            if (case == "strict") {
                assertContains(ranTests(root), "dev.sample.UiScriptTest", "$case: $output")
            } else {
                assertEquals(emptySet(), ranTests(root), "$case: $output")
                assertContains(output, "by 'default:node-project'", message = case)
            }
        }
    }

    @Test
    fun `asciidoc under a src directory no source set names, and release notes, run nothing extra`(@TempDir dir: File) {
        captured(
            dir, minimalBuild,
            "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"doc\", \"mongo\")\n",
            "doc/build.gradle.kts" to "plugins { java }\n",
            "doc/src/en/guide/upgrading.adoc" to "= Upgrading\n",
            "mongo/build.gradle.kts" to "plugins { java }\n",
            "mongo/docs/src/docs/asciidoc/index.adoc" to "= Mongo\n",
            "RELEASE_NOTES.txt" to "1.0\n",
        )
        File(dir, "doc/src/en/guide/upgrading.adoc").writeText("= Upgrading, again\n")
        File(dir, "mongo/docs/src/docs/asciidoc/index.adoc").writeText("= Mongo, again\n")
        File(dir, "RELEASE_NOTES.txt").writeText("1.1\n")

        val output = selecting(dir)

        assertEquals(emptySet(), ranTests(dir), output)
        assertContains(output, "pathIgnore left out 3 changed paths (1 by 'default:**/RELEASE_NOTES*', 2 by 'default:**/*.adoc')")
    }

    /** A script of another tool beside the build, which the root project owns: no scoping rule drops it. */
    @Test
    fun `a changed file outside every source set is named with the entry that leaves it out, and listed it narrows`(
        @TempDir dir: File,
    ) {
        val launcher = ".jbang/Launcher.java"
        val module = arrayOf(
            "settings.gradle.kts" to "rootProject.name = \"multi\"\ninclude(\"app\", \"other\")\n",
            "build.gradle.kts" to "",
            "app/build.gradle.kts" to minimalBuild,
            "other/build.gradle.kts" to "plugins { java }\n",
            launcher to "class Launcher {}\n",
        ) + listOf(oneClass, oneTest, secondClass, secondTest).map { (path, text) -> "app/$path" to text }
        build(dir, *module)
        committed(dir)
        runner(dir, ":app:test").build()
        File(dir, launcher).writeText("class Launcher { int n; }\n")
        fun run(mode: String): String {
            File(dir, "app/build/test-results").deleteRecursively()
            return runner(dir, ":app:test", mode, "-Pyoriwake.base=HEAD").build().output
        }
        val named = "[yoriwake] :app:test: 1 changed tracked path coverage cannot see forces this run: $launcher. " +
            "List \"$launcher\" in pathIgnore if no test or build step reads it."

        val selecting = run("-Pyoriwake.select")

        assertContains(selecting, named)
        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"], selecting)
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(File(dir, "app")), selecting)

        val observing = run("-Pyoriwake.observe")

        assertContains(observing, named)

        File(dir, "app/build.gradle.kts").appendText("\nyoriwake { pathIgnore.add(\"$launcher\") }\n")
        commit(dir, "listed")
        runner(dir, ":app:test").build()
        File(dir, launcher).writeText("class Launcher { int m; }\n")
        val listed = run("-Pyoriwake.select")

        assertContains(listed, "0 paths coverage cannot see")
        assertFalse("coverage cannot see forces" in listed, listed)
        assertEquals(emptySet(), ranTests(File(dir, "app")), listed)
    }

    @Test
    fun `an entry outside the grammar fails the build naming pathIgnore and the entry`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to declaring("!docs/**"), oneClass, oneTest)

        val output = runner(dir, "test").buildAndFail().output

        assertContains(output, "pathIgnore holds '!docs/**'")
        assertTrue("negation is not supported" in output, output)
    }
}
