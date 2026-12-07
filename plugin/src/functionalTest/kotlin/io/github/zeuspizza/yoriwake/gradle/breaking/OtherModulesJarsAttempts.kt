package io.github.zeuspizza.yoriwake.gradle.breaking

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Attempts on code and files that reach a test from another module of the same build: a sibling's
 * jar on the classpath, what the sibling stamps into it, and a sibling's files a test reads by path
 * although the sibling is not on its classpath at all.
 */
class OtherModulesJarsAttempts : BreakAttempt() {

    private fun source(path: String, body: String) = path to body.trimIndent()

    private val codec = source(
        "src/main/java/dev/sample/Codec.java",
        """
        package dev.sample;
        public class Codec { public String encode(String s) { return new StringBuilder(s).reverse().toString(); } }
        """,
    )

    private val other = source(
        "src/main/java/dev/sample/Other.java",
        "package dev.sample;\npublic class Other { public int one() { return 1; } }",
    )

    private val first = source(
        "src/test/java/dev/sample/A0UnrelatedTest.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A0UnrelatedTest { @Test void runsFirst() { assertEquals(1, new Other().one()); } }
        """,
    )

    private val codecTest = source(
        "src/test/java/dev/sample/A9CodecTest.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A9CodecTest { @Test void reverses() { assertEquals("cba", new Codec().encode("abc")); } }
        """,
    )

    private fun changeCodec(dir: File) {
        val file = File(dir, codec.first)
        file.writeText(file.readText().replace("reverse()", "reverse().append(\"!\")"))
    }

    private fun settings(module: String) = "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"$module\")\n"

    /** [minimalBuild] with [dependencies] added and [extra] inside the test task's block. */
    private fun rootBuild(dependencies: String = "", extra: String = "") = minimalBuild
        .replace("testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")", "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")\n    $dependencies")
        .replace("tasks.test { useJUnitPlatform() }", "tasks.test {\n    useJUnitPlatform()\n    $extra\n}")

    // Track: code reading. Boundary: a sibling's jar is the build's own output, so each of its
    // entries is digested by content, never the jar whole: a jar keeps entry timestamps. The sibling
    // stamps `git describe --dirty` into its manifest, which an uncommitted edit anywhere moves.
    @Test
    fun `a sibling jar whose manifest stamps git describe runs the test that reads it`(@TempDir dir: File) {
        val lib = source(
            "lib/build.gradle.kts",
            """
            plugins { `java-library` }
            tasks.jar {
                val describe = providers.exec { commandLine("git", "describe", "--always", "--dirty") }
                    .standardOutput.asText.map { it.trim() }
                inputs.property("describe", describe)
                manifest { attributes("Implementation-Version" to describe.get()) }
            }
            """,
        )
        val libClass = source("lib/src/main/java/dev/lib/Lib.java", "package dev.lib;\npublic class Lib {}")
        val revisionTest = source(
            "src/test/java/dev/sample/A1RevisionTest.java",
            """
            package dev.sample;
            import java.io.InputStream;
            import java.net.URL;
            import java.util.Enumeration;
            import java.util.jar.Manifest;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertFalse;
            import static org.junit.jupiter.api.Assertions.assertNotNull;
            class A1RevisionTest {
                @Test void builtFromACleanTree() throws Exception {
                    String version = null;
                    Enumeration<URL> manifests = getClass().getClassLoader().getResources("META-INF/MANIFEST.MF");
                    // The sibling's own manifest: the test libraries' jars carry versions of their own.
                    while (manifests.hasMoreElements()) {
                        URL manifest = manifests.nextElement();
                        if (!manifest.toString().contains("/lib/build/libs/")) continue;
                        try (InputStream in = manifest.openStream()) {
                            version = new Manifest(in).getMainAttributes().getValue("Implementation-Version");
                        }
                    }
                    assertNotNull(version);
                    assertFalse(version.endsWith("-dirty"), version);
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1RevisionTest", Aim.Forced("classpath-files-changed"),
            listOf(settings("lib"), lib, libClass, codec, other, first, revisionTest, codecTest, classOrderByName),
            buildScript = rootBuild(dependencies = "testImplementation(project(\":lib\"))"),
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a sibling counts as on this task's classpath when a declared
    // project dependency names it, or when a classpath entry lies under its build directory. A file
    // dependency on the sibling's jar declares nothing, and the jar is under its build directory.
    @Test
    fun `a change in a sibling reached through a file dependency on its jar is held by its reach`(@TempDir dir: File) {
        val lib = source("lib/build.gradle.kts", "plugins { java }")
        val thing = source(
            "lib/src/main/java/dev/lib/Thing.java",
            "package dev.lib;\npublic class Thing { public int n() { return 1; } }",
        )
        val thingTest = source(
            "src/test/java/dev/sample/A1ThingTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1ThingTest { @Test void one() { assertEquals(1, new dev.lib.Thing().n()); } }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1ThingTest", Aim.Row("reaches-change"),
            listOf(settings("lib"), lib, thing, codec, other, first, thingTest, classOrderByName),
            buildScript = rootBuild(dependencies = "testImplementation(files(\"lib/build/libs/lib.jar\").builtBy(\":lib:jar\"))"),
        ) {
            File(it, thing.first).writeText("package dev.lib;\npublic class Thing { public int n() { return 2; } }")
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a source or resource file of a module that is not on this
    // task's classpath leaves the change set unless a compiled class names it, or a directory above
    // it, since a test can only read a file it can name. The build script hands the test the
    // sibling's file through a system property, so no class names it.
    @Test
    fun `a sibling's file the build script hands a test by path runs that test when it changes`(@TempDir dir: File) {
        val golden = source("golden/build.gradle.kts", "")
        val answer = source("golden/src/main/resources/answer.txt", "42")
        val siblingTest = source(
            "src/test/java/dev/sample/A1SiblingTest.java",
            """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Paths;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1SiblingTest {
                @Test void answer() throws Exception {
                    assertEquals("42", Files.readString(Paths.get(System.getProperty("sibling.path"))).trim());
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1SiblingTest", Aim.Forced("unmappable-paths"),
            listOf(settings("golden"), golden, answer, codec, other, first, siblingTest, codecTest, classOrderByName),
            buildScript = rootBuild(
                extra = "systemProperty(\"sibling.path\", file(\"golden/src/main/resources/answer.txt\").absolutePath)",
            ),
        ) {
            changeCodec(it)
            File(it, answer.first).writeText("43")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a file under `src/` of a module this task neither loads nor
    // reaches leaves the change set unless a class or a resource of the task holds its path or file
    // name, a resource's in ASCII or UTF-16. A resource the tested module generates lists the
    // sibling's file in UTF-16; the build script spells the path backwards, so it names no module.
    @Test
    fun `a sibling's file a UTF-16 resource of the tested module lists runs the test that reads it`(@TempDir dir: File) {
        val beta = source("beta/build.gradle.kts", "")
        val answer = source("beta/src/main/resources/answer.txt", "42")
        val listTest = source(
            "src/test/java/dev/sample/A1ListedTest.java",
            """
            package dev.sample;
            import java.io.InputStream;
            import java.nio.charset.StandardCharsets;
            import java.nio.file.Files;
            import java.nio.file.Paths;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1ListedTest {
                @Test void answer() throws Exception {
                    String path;
                    try (InputStream in = getClass().getResourceAsStream("/fixtures.list")) {
                        path = new String(in.readAllBytes(), StandardCharsets.UTF_16).trim();
                    }
                    assertEquals("42", Files.readString(Paths.get(path)).trim());
                }
            }
            """,
        )
        val build = rootBuild() + "\n" + """
            val fixtureList = tasks.register("fixtureList") {
                val out = layout.buildDirectory.dir("gen/list")
                outputs.dir(out)
                doLast {
                    val file = out.get().asFile.resolve("fixtures.list")
                    file.parentFile.mkdirs()
                    file.writeBytes("txt.rewsna/secruoser/niam/crs/ateb".reversed().toByteArray(Charsets.UTF_16))
                }
            }
            sourceSets.test { resources.srcDir(fixtureList) }
        """.trimIndent()
        val result = attempt(
            dir, "dev.sample.A1ListedTest", Aim.Forced("unmappable-paths"),
            listOf(settings("beta"), beta, answer, codec, other, first, listTest, codecTest, classOrderByName),
            buildScript = build,
        ) {
            changeCodec(it)
            File(it, answer.first).writeText("43")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a Java source of a module off this task's classpath stays in
    // the change set only when a compiled class holds a path to it of two or more segments; the
    // module's own `build` directory is one such form, for a test that reads its output by path.
    // The test names nothing else of the source's path: not its file name, nor a part of it. Its
    // read of the class file dates the class, so the test runs by that window.
    @Test
    fun `a test that reads a sibling's compiled class by path is selected when that sibling's source changes`(@TempDir dir: File) {
        val beta = source("beta/build.gradle.kts", "plugins { java }")
        val thing = source(
            "beta/src/main/java/dev/beta/Thing.java",
            "package dev.beta;\npublic class Thing { public String v() { return \"v1\"; } }",
        )
        val outputTest = source(
            "src/test/java/dev/sample/A1BuildOutputTest.java",
            """
            package dev.sample;
            import java.nio.charset.StandardCharsets;
            import java.nio.file.Files;
            import java.nio.file.Paths;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            class A1BuildOutputTest {
                @Test void compiledFromTheFirstVersion() throws Exception {
                    byte[] bytes = Files.readAllBytes(Paths.get("beta/build/classes/java/main/dev/beta/Thing.class"));
                    assertTrue(new String(bytes, StandardCharsets.ISO_8859_1).contains("v1"));
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1BuildOutputTest", Aim.Row("shares-jvm-changed-class"),
            listOf(settings("beta"), beta, thing, codec, other, first, outputTest, codecTest, classOrderByName),
            buildScript = rootBuild(extra = "dependsOn(\":beta:classes\")"),
        ) {
            changeCodec(it)
            File(it, thing.first).writeText(File(it, thing.first).readText().replace("v1", "v2"))
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: the same two-segment rule, at its shortest trailing part, the
    // package's last name and the file name; every other name the test holds is a single segment,
    // which does not count. The source declares constants only, so once kept it cannot be mapped
    // to a class at all.
    @Test
    fun `a sibling's constants interface a test reads by its last two path segments forces the run`(@TempDir dir: File) {
        val beta = source("beta/build.gradle.kts", "plugins { java }")
        val limits = source(
            "beta/src/main/java/dev/beta/Limits.java",
            """
            package dev.beta;
            public interface Limits {
                int MAX = 3;
            }
            """,
        )
        val limitsTest = source(
            "src/test/java/dev/sample/A1LimitsTest.java",
            """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.nio.file.Paths;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            class A1LimitsTest {
                @Test void maxIsThree() throws Exception {
                    Path source = Paths.get("beta").resolve("src").resolve("main").resolve("java").resolve("dev")
                        .resolve("beta/Limits.java");
                    assertTrue(Files.readString(source).contains("MAX = 3;"));
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1LimitsTest", Aim.Forced("unmappable-paths"),
            listOf(settings("beta"), beta, limits, codec, other, first, limitsTest, codecTest, classOrderByName),
            buildScript = rootBuild(),
        ) {
            changeCodec(it)
            File(it, limits.first).writeText(File(it, limits.first).readText().replace("MAX = 3;", "MAX = 4;"))
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a classpath entry is the build's own output, compared entry by
    // entry, when it lies under the root or under a module's build directory, and is not under a
    // directory dependencies come from. A sibling whose build directory lies outside the root is
    // only output by the second test; its jar stamps `git describe --dirty` into its manifest.
    @Test
    fun `a sibling jar built outside the root whose manifest stamps git describe runs the test that reads it`(@TempDir dir: File) {
        val outside = File(dir.parentFile, "${dir.name}-lib-build")
        val lib = source(
            "lib/build.gradle.kts",
            """
            plugins { `java-library` }
            layout.buildDirectory.set(file("${'$'}{rootDir.parentFile}/${'$'}{rootDir.name}-lib-build"))
            tasks.jar {
                val describe = providers.exec { commandLine("git", "describe", "--always", "--dirty") }
                    .standardOutput.asText.map { it.trim() }
                inputs.property("describe", describe)
                manifest { attributes("Implementation-Version" to describe.get()) }
            }
            """,
        )
        val libClass = source("lib/src/main/java/dev/lib/Lib.java", "package dev.lib;\npublic class Lib {}")
        val revisionTest = source(
            "src/test/java/dev/sample/A1RevisionTest.java",
            """
            package dev.sample;
            import java.io.InputStream;
            import java.net.URL;
            import java.util.Enumeration;
            import java.util.jar.Manifest;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertFalse;
            import static org.junit.jupiter.api.Assertions.assertNotNull;
            class A1RevisionTest {
                @Test void builtFromACleanTree() throws Exception {
                    String version = null;
                    Enumeration<URL> manifests = getClass().getClassLoader().getResources("META-INF/MANIFEST.MF");
                    while (manifests.hasMoreElements()) {
                        URL manifest = manifests.nextElement();
                        if (!manifest.toString().contains("-lib-build/libs/")) continue;
                        try (InputStream in = manifest.openStream()) {
                            version = new Manifest(in).getMainAttributes().getValue("Implementation-Version");
                        }
                    }
                    assertNotNull(version);
                    assertFalse(version.endsWith("-dirty"), version);
                }
            }
            """,
        )
        try {
            val result = attempt(
                dir, "dev.sample.A1RevisionTest", Aim.Forced("classpath-files-changed"),
                listOf(settings("lib"), lib, libClass, codec, other, first, revisionTest, codecTest, classOrderByName),
                buildScript = rootBuild(dependencies = "testImplementation(project(\":lib\"))"),
            ) { changeCodec(it) }

            assertOutcome(Outcome.HELD_BY_FORCE, result)
        } finally {
            outside.deleteRecursively()
        }
    }

    // Track: code reading. Boundary: moved build output is handed to the read records only when a
    // file changed in place; one that appeared in, or went from, a sibling's jar is not, since no
    // read of it was recorded, so the run forces. The sibling packs a flag file into its jar only
    // when the tree is dirty.
    @Test
    fun `a file that appears in a sibling jar when the tree is dirty forces the run`(@TempDir dir: File) {
        val lib = source(
            "lib/build.gradle.kts",
            """
            plugins { `java-library` }
            val flag = tasks.register("flag") {
                val out = layout.buildDirectory.dir("gen/flag")
                val root = rootDir
                outputs.dir(out)
                outputs.upToDateWhen { false }
                doLast {
                    val dir = out.get().asFile
                    dir.deleteRecursively()
                    dir.mkdirs()
                    val git = ProcessBuilder("git", "status", "--porcelain").directory(root).redirectErrorStream(true).start()
                    val dirty = git.inputStream.bufferedReader().readText().isNotBlank()
                    git.waitFor()
                    if (dirty) dir.resolve("dirty.flag").writeText("dirty\n")
                }
            }
            tasks.jar { from(flag) }
            """,
        )
        val libClass = source("lib/src/main/java/dev/lib/Lib.java", "package dev.lib;\npublic class Lib {}")
        val flagTest = source(
            "src/test/java/dev/sample/A1FlagTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertNull;
            class A1FlagTest { @Test void clean() { assertNull(getClass().getResource("/dirty.flag")); } }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1FlagTest", Aim.Forced("classpath-files-changed"),
            listOf(settings("lib"), lib, libClass, codec, other, first, flagTest, codecTest, classOrderByName),
            buildScript = rootBuild(dependencies = "testImplementation(project(\":lib\"))"),
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a Java source of a module off this task's classpath stays in
    // the change set when a compiled class holds a path to it; for a module whose build directory
    // lies outside its own directory, the last two or more segments of that directory are such a
    // path. The sibling builds into `build/modules/beta-out`, and the test holds exactly
    // `modules/beta-out/...`, joined to `build` at run time, and reads the class file there, which
    // dates the class. Nothing hands the test a path into the sibling or depends on a task of it:
    // `test` from the root runs the sibling's tasks by name.
    @Test
    fun `a test that reads a class file under the last two segments of a sibling's outside build directory is held by the read`(
        @TempDir dir: File,
    ) {
        val beta = source(
            "beta/build.gradle.kts",
            "plugins { java }\nlayout.buildDirectory.set(file(\"../build/modules/beta-out\"))",
        )
        val thing = source(
            "beta/src/main/java/dev/beta/Thing.java",
            "package dev.beta;\npublic class Thing { public String v() { return \"v1\"; } }",
        )
        val outputTest = source(
            "src/test/java/dev/sample/A1BuildOutputTest.java",
            """
            package dev.sample;
            import java.nio.charset.StandardCharsets;
            import java.nio.file.Files;
            import java.nio.file.Paths;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            class A1BuildOutputTest {
                @Test void compiledFromTheFirstVersion() throws Exception {
                    byte[] bytes = Files.readAllBytes(Paths.get("build").resolve("modules/beta-out/classes/java/main/dev/beta/Thing.class"));
                    assertTrue(new String(bytes, StandardCharsets.ISO_8859_1).contains("v1"));
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1BuildOutputTest", Aim.Row("shares-jvm-changed-class"),
            listOf(settings("beta"), beta, thing, codec, other, first, outputTest, codecTest, classOrderByName),
            buildScript = rootBuild(),
        ) {
            changeCodec(it)
            File(it, thing.first).writeText(File(it, thing.first).readText().replace("v1", "v2"))
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a Java source of a module off this task's classpath stays in
    // the change set when a compiled class holds a path to it, here the last two segments of the
    // sibling's outside build directory; a class no test JVM loaded or read then forces. The sibling
    // copies its class file to a name that is not a class file, and the test reads that copy, so no
    // read is filed under the class. The test task waits for the copy, which the sibling's own
    // build writes.
    @Test
    fun `a copy of a sibling's class under its outside build directory keeps the sibling's source change forcing`(
        @TempDir dir: File,
    ) {
        val beta = source(
            "beta/build.gradle.kts",
            """
            plugins { java }
            layout.buildDirectory.set(file("../build/modules/beta-out"))
            val copyThing = tasks.register<Copy>("copyThing") {
                from(tasks.compileJava.flatMap { it.destinationDirectory.file("dev/beta/Thing.class") })
                rename { "Thing.bin" }
                into(layout.buildDirectory.dir("copies"))
            }
            tasks.named("classes") { finalizedBy(copyThing) }
            """,
        )
        val thing = source(
            "beta/src/main/java/dev/beta/Thing.java",
            "package dev.beta;\npublic class Thing { public String v() { return \"v1\"; } }",
        )
        val outputTest = source(
            "src/test/java/dev/sample/A1BuildOutputTest.java",
            """
            package dev.sample;
            import java.nio.charset.StandardCharsets;
            import java.nio.file.Files;
            import java.nio.file.Paths;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            class A1BuildOutputTest {
                @Test void compiledFromTheFirstVersion() throws Exception {
                    byte[] bytes = Files.readAllBytes(Paths.get("build").resolve("modules/beta-out/copies/Thing.bin"));
                    assertTrue(new String(bytes, StandardCharsets.ISO_8859_1).contains("v1"));
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1BuildOutputTest", Aim.Forced("no-coverage-for-changed"),
            listOf(settings("beta"), beta, thing, codec, other, first, outputTest, codecTest, classOrderByName),
            buildScript = rootBuild(extra = "dependsOn(\":beta:copyThing\")"),
        ) {
            changeCodec(it)
            File(it, thing.first).writeText(File(it, thing.first).readText().replace("v1", "v2"))
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }
}
