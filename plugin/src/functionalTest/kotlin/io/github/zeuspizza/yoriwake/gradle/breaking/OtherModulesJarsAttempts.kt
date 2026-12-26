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
    // the change set when the task depends on a task of that module; a changed class no test JVM
    // loaded or read then forces. The sibling copies its class file, under its outside build
    // directory, to a name that is not a class file, the test task depends on that copy, and the
    // test reads it, so no read is filed under the class.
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

    /** A module nothing here depends on, with a file outside its `src`. */
    private val unreached = arrayOf(
        settings("beta"),
        source("beta/build.gradle.kts", "plugins { `java-library` }"),
        source("beta/src/main/java/dev/beta/Beta.java", "package dev.beta;\npublic class Beta {}"),
        "beta/data/limit.txt" to "10\n",
    )

    private fun limitTest(read: String) = source(
        "src/test/java/dev/sample/A1LimitTest.java",
        """
        package dev.sample;
        import java.nio.file.*;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A1LimitTest { @Test void limit() throws Exception { assertEquals("10", $read.trim()); } }
        """,
    )

    private fun raise(dir: File) = File(dir, "beta/data/limit.txt").writeText("11\n")

    // Track: code reading. Boundary: no build script names the file or its module, a plugin of buildSrc does.
    @Test
    fun `a value a buildSrc plugin reads from a file of a module the task does not reach`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1LimitTest", Aim.Forced("environment-changed"),
            listOf(
                *unreached, codec, other, first, codecTest, classOrderByName, limitTest("System.getProperty(\"limit\")"),
                source("buildSrc/build.gradle.kts", "plugins { `kotlin-dsl` }\nrepositories { gradlePluginPortal(); mavenCentral() }"),
                source(
                    "buildSrc/src/main/kotlin/limits.gradle.kts",
                    """
                    tasks.withType<Test>().configureEach {
                        systemProperty("limit", listOf("beta", "data", "limit.txt").fold(rootProject.projectDir, ::File).readText())
                    }
                    """,
                ),
            ),
            buildScript = minimalBuild.replace("jacoco\n", "jacoco\n    id(\"limits\")\n"),
        ) { raise(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the file changed is another module's, the link that leads to it is this one's.
    @Test
    fun `a test resource that is a link to a file of a module the task does not reach`(@TempDir dir: File) {
        val link = File(dir, "src/test/resources/limit.txt").toPath()
        java.nio.file.Files.createDirectories(link.parent)
        java.nio.file.Files.createSymbolicLink(link, java.nio.file.Path.of("../../../beta/data/limit.txt"))
        val result = attempt(
            dir, "dev.sample.A1LimitTest", Aim.Forced("unmappable-paths"),
            listOf(
                *unreached, codec, other, first, codecTest, classOrderByName,
                limitTest("new String(getClass().getResourceAsStream(\"/limit.txt\").readAllBytes())"),
            ),
        ) { raise(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the test reads the module's file through a directory a variable hands it.
    @Test
    fun `a file of a module the task does not reach that a test finds from a variable`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1LimitTest", Aim.Forced("unmappable-paths"),
            listOf(
                *unreached, codec, other, first, codecTest, classOrderByName,
                limitTest("Files.readString(Path.of(System.getenv(\"SHARED\"), \"da\" + \"ta\".trim(), \"limit.txt\"))"),
            ),
            buildScript = rootBuild(extra = "environment(\"SHARED\", projectDir.path + \"/\" + listOf(\"be\", \"ta\").joinToString(\"\"))"),
        ) { raise(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the module's directory has a second name in this project, a link.
    @Test
    fun `a file of a module the task does not reach that a test reads through a link of its own`(@TempDir dir: File) {
        java.nio.file.Files.createSymbolicLink(File(dir, "shared").toPath(), java.nio.file.Path.of("beta/data"))
        val result = attempt(
            dir, "dev.sample.A1LimitTest", Aim.Forced("unmappable-paths"),
            listOf(
                *unreached, codec, other, first, codecTest, classOrderByName,
                limitTest("Files.readString(Path.of(\"shared\", \"limit.txt\"))"),
            ),
        ) { raise(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    private fun libClass(name: String, inPackage: String = "dev.lib") = source(
        "lib/src/main/java/${inPackage.replace('.', '/')}/$name.java", "package $inPackage;\npublic class $name { public int n() { return 1; } }",
    )

    /** A test holding [check], a statement that may use `loader`. */
    private fun lookupTest(check: String) = source(
        "src/test/java/dev/sample/A1LookupTest.java",
        """
        package dev.sample;
        import java.net.*;
        import java.util.jar.*;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.*;
        class A1LookupTest {
            private final ClassLoader loader = getClass().getClassLoader();
            private static long classesIn(URL directory) throws Exception {
                JarURLConnection connection = (JarURLConnection) directory.openConnection();
                connection.setUseCaches(false);
                try (JarFile jar = connection.getJarFile()) {
                    return jar.stream().filter(e -> e.getName().startsWith(connection.getEntryName()) && e.getName().endsWith(".class")).count();
                }
            }
            @Test void looks() throws Exception { $check }
        }
        """,
    )

    /** A module's jar written again with entries for those directories alone [listed] says, an expression over `it`. */
    private fun repacked(listed: String) = "import java.util.zip.ZipEntry\nimport java.util.zip.ZipFile\nimport java.util.zip.ZipOutputStream\n" + """
        plugins { `java-library` }
        tasks.jar {
            val listed: (String) -> Boolean = { $listed }
            inputs.property("listed", listOf("a/", "b/", "dev/").map(listed).toString())
            doLast {
                val file = outputs.files.singleFile
                val kept = ZipFile(file).use { zip ->
                    zip.entries().asSequence().filter { !it.isDirectory || listed(it.name) }.map { it.name to zip.getInputStream(it).readBytes() }.toList()
                }
                ZipOutputStream(file.outputStream()).use { out ->
                    for ((name, content) in kept) { out.putNextEntry(ZipEntry(name)); out.write(content); out.closeEntry() }
                }
            }
        }
    """.trimIndent() + "\n"

    private val usesLib = rootBuild(dependencies = "testImplementation(project(\":lib\"))")

    /** As a fresh checkout builds them: an incremental compiler may leave a package's directory behind. */
    private fun freshOutputs(dir: File) = listOf("build/classes", "build/tmp", "lib/build", "shade/build")
        .forEach { File(dir, it).deleteRecursively() }

    // Track: code reading. Boundary: a jar that lists all its directories counts a package by its files alone,
    // and the only file of this one is a class, which no test loaded.
    @Test
    fun `a sibling's package whose only class is deleted runs the test that looks for its directory`(@TempDir dir: File) {
        val gone = libClass("Extra", "dev.lib.extra")
        val result = attempt(
            dir, "dev.sample.A1LookupTest", Aim.Forced("no-coverage-for-changed"),
            listOf(
                settings("lib"), source("lib/build.gradle.kts", "plugins { `java-library` }"), libClass("Thing"), gone, codec, other, first, codecTest,
                lookupTest("assertNotNull(loader.getResource(\"dev/lib/extra/\"));"), classOrderByName,
            ),
            buildScript = usesLib,
        ) { File(it, gone.first).delete(); freshOutputs(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the same package in the module's own output, a directory and no jar.
    @Test
    fun `a package of the module whose only class is deleted runs the test that looks for its directory`(@TempDir dir: File) {
        val gone = source("src/main/java/dev/sample/extra/Extra.java", "package dev.sample.extra;\npublic class Extra {}")
        val result = attempt(
            dir, "dev.sample.A1LookupTest", Aim.Forced("no-coverage-for-changed"),
            listOf(gone, codec, other, first, codecTest, lookupTest("assertNotNull(loader.getResource(\"dev/sample/extra/\"));"), classOrderByName),
        ) { File(it, gone.first).delete(); freshOutputs(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    /** The module's jar, or its class directories where [asClasses] holds, built by the same task either way. */
    private fun jarOrClasses(asClasses: String) = rootBuild(
        dependencies = "val asClasses = $asClasses\n    testImplementation(files(if (asClasses) \"lib/build/classes/java/main\" else \"lib/build/libs/lib.jar\").builtBy(\":lib:jar\"))",
    )

    private val looksForLib = listOf(
        settings("lib"), "lib/build.gradle.kts" to repacked("false"), libClass("Thing"), codec, other, first, codecTest,
        lookupTest("assertNull(loader.getResource(\"dev/lib/\"));"), classOrderByName,
    )

    // Track: code reading. Boundary: the row of a jar's directories is left out of the comparison where one
    // side has none, and a module of classes alone has no other file: once as a jar, once as class directories.
    @Test
    fun `a build edit that takes a module as class directories in place of its jar runs the test that looks for its directory`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.A1LookupTest", Aim.Forced("build-edit-dependency-outputs"), looksForLib, jarOrClasses("false")) { dir ->
            File(dir, "build.gradle.kts").let { it.writeText(it.readText().replace("asClasses = false", "asClasses = true")) }
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the same with no build file changed, as a property of one CI job does it.
    @Test
    fun `a switch outside the build that takes a module as class directories runs the test that looks for its directory`(@TempDir dir: File) {
        val switch = File(dir.path + "-as-classes")
        try {
            val result = attempt(
                dir, "dev.sample.A1LookupTest", Aim.Forced("dependencies-changed"), looksForLib,
                jarOrClasses("file(rootDir.path + \"-as-classes\").exists()"),
            ) {
                switch.writeText("")
                changeCodec(it)
            }

            assertOutcome(Outcome.HELD_BY_FORCE, result)
        } finally {
            switch.delete()
        }
    }

    // Track: code reading. Boundary: a jar that lists some directories only, as many before as after.
    @Test
    fun `a jar that lists another of its directories than before runs the test that looks for one`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1LookupTest", Aim.Forced("classpath-files-changed"),
            listOf(
                settings("lib"), "lib/build.gradle.kts" to repacked("it == \"a/\""), libClass("Thing"), codec, other, first, codecTest,
                "lib/src/main/resources/a/one.txt" to "1", "lib/src/main/resources/b/two.txt" to "2",
                lookupTest("assertNull(loader.getResource(\"b/\"));"), classOrderByName,
            ),
            buildScript = usesLib,
        ) { dir -> File(dir, "lib/build.gradle.kts").let { it.writeText(it.readText().replace("it == \"a/\"", "it == \"b/\"")) } }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    /** A jar merged of the module's own classes and `lib`'s, the only one the tests see. */
    private val shaded = arrayOf(
        "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"lib\", \"shade\")\n",
        source("lib/build.gradle.kts", "plugins { `java-library` }"),
        source(
            "shade/build.gradle.kts",
            """
            plugins { `java-library` }
            tasks.jar {
                val lib = project(":lib").tasks.named<Jar>("jar")
                dependsOn(lib)
                from(zipTree(lib.flatMap { it.archiveFile })) { exclude("META-INF/**") }
            }
            """,
        ),
        source("shade/src/main/java/dev/shade/Shade.java", "package dev.shade;\npublic class Shade {}"),
    )

    private val usesShaded = rootBuild(dependencies = "testImplementation(files(\"shade/build/libs/shade.jar\").builtBy(\":shade:jar\"))")

    // Track: code reading. Boundary: the class lies in a jar that is not its module's own.
    @Test
    fun `a class new in a shaded jar runs the test that counts the package's classes`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1LookupTest", Aim.Forced("no-coverage-for-changed"),
            listOf(
                *shaded, libClass("Thing"), codec, other, first, codecTest,
                lookupTest("assertEquals(1, classesIn(loader.getResource(\"dev/lib/\")));"), classOrderByName,
            ),
            buildScript = usesShaded,
        ) { val added = libClass("Added"); File(it, added.first).writeText(added.second) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the same jar loses a class that no test loaded, only counted.
    @Test
    fun `a class deleted from a shaded jar runs the test that counts the package's classes`(@TempDir dir: File) {
        val gone = libClass("Extra")
        val result = attempt(
            dir, "dev.sample.A1LookupTest", Aim.Forced("no-coverage-for-changed"),
            listOf(
                *shaded, libClass("Thing"), gone, codec, other, first, codecTest,
                lookupTest("assertEquals(2, classesIn(loader.getResource(\"dev/lib/\")));"), classOrderByName,
            ),
            buildScript = usesShaded,
        ) { File(it, gone.first).delete(); freshOutputs(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the settings spell the module's directory in another letter case than git does, and only a tag of the
    // test says that it depends on a file there.
    @Test
    fun `a declared file of a module whose directory the settings spell in another letter case runs its test`(@TempDir dir: File) {
        File(dir, "probe").writeText("")
        org.junit.jupiter.api.Assumptions.assumeTrue(File(dir, "PROBE").exists(), "this file system tells letter cases apart")
        File(dir, "probe").delete()
        val result = attempt(
            dir, "dev.sample.A1DeclaredTest", Aim.Row("declares-changed-path"),
            listOf(
                "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"data\")\nproject(\":data\").projectDir = file(\"DATA\")\n",
                "data/build.gradle.kts" to "plugins { base }\n", "data/docs/limits.md" to "one", other, first, classOrderByName,
                source(
                    "src/test/java/dev/sample/A1DeclaredTest.java",
                    "package dev.sample;\nclass A1DeclaredTest { @org.junit.jupiter.api.Test @org.junit.jupiter.api.Tag(\"yoriwake-depends-on:/data/docs/**\") void asBefore() {\n" +
                        "org.junit.jupiter.api.Assertions.assertEquals(3, new java.io.File(String.join(\"\", \"data/do\", \"cs/lim\", \"its.md\")).length()); } }",
                ),
            ),
        ) { File(it, "data/docs/limits.md").writeText("eleven") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: the path into the module stands in no argument, property or variable, but in an argument file a
    // first action of the test task writes and hands over, from the module's own script.
    @Test
    fun `a path into another module that an argument file written as the tests start holds runs every test`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1LimitTest", Aim.Forced("path-handed-late"),
            listOf(
                settings("beta"), codec, other, first, codecTest, classOrderByName, "beta/src/limits/most.txt" to "10\n",
                limitTest("Files.readString(Files.list(Path.of(System.getProperty(\"limits\"))).findFirst().get())"),
                source(
                    "beta/build.gradle.kts",
                    """
                    plugins { `java-library` }
                    rootProject.tasks.withType<Test>().configureEach {
                        val limits = file("src/limits").invariantSeparatorsPath
                        val options = rootDir.resolve("build/late.options")
                        doFirst {
                            options.parentFile.mkdirs()
                            options.writeText("-Dlimits=\"" + limits + "\"")
                            (this as Test).jvmArgs("@" + options.path)
                        }
                    }
                    """,
                ),
            ),
        ) { File(it, "beta/src/limits/most.txt").writeText("11\n") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    /** `A1OutsideTest` runs [body] over what the build hands it as `at`; [line] of the test task does so. */
    private fun outside(
        dir: File, line: String, body: String, sources: List<Pair<String, String>>, aim: Aim = Aim.Forced("unmappable-paths"), change: (File) -> Unit,
    ) = assertOutcome(
        Outcome.HELD_BY_FORCE,
        attempt(
            dir, "dev.sample.A1OutsideTest", aim,
            sources + codec + other + first + codecTest + classOrderByName + source(
                "src/test/java/dev/sample/A1OutsideTest.java",
                "package dev.sample;\nimport java.net.URI;\nimport java.nio.file.*;\nimport static org.junit.jupiter.api.Assertions.*;\n" +
                    "class A1OutsideTest { @org.junit.jupiter.api.Test void asBefore() throws Exception { String at = System.getProperty(\"at\"); $body } }",
            ),
            buildScript = minimalBuild.replace("tasks.test { useJUnitPlatform() }", "tasks.test { useJUnitPlatform(); $line }"), change = change,
        ),
    )

    private fun link(dir: File, at: String, to: String) {
        val path = File(dir, at).apply { parentFile.mkdirs() }.toPath()
        val made = runCatching { java.nio.file.Files.createSymbolicLink(path, java.nio.file.Path.of(to)) }
        org.junit.jupiter.api.Assumptions.assumeTrue(made.isSuccess, "this system makes no symbolic link: ${made.exceptionOrNull()}")
    }

    // Track: code reading. Boundary: the directory is of a build this one does not include, handed over as an address, and only its list changes.
    @Test
    fun `a file added to another build's directory handed over as an address runs the test that lists it`(@TempDir dir: File) = outside(
        dir, "systemProperty(\"at\", uri(rootDir.resolve(\"o\" + \"ther/data\")).toString())",
        "try (var files = Files.list(Path.of(URI.create(at)))) { assertEquals(1, files.count()); }",
        listOf("other/settings.gradle" to "rootProject.name = 'other'\n", "other/data/one.txt" to "1\n"),
    ) { File(it, "other/data/two.txt").writeText("2\n") }

    // Track: code reading. Boundary: a link git tracks leads to one file of the other module, and the test only asks how big that is.
    @Test
    fun `a file of another module a committed link leads to runs the test that asks for its size`(@TempDir dir: File) {
        link(dir, "src/test/one.lnk", "../../beta/src/fixtures/one.txt")
        outside(
            dir, "systemProperty(\"at\", file(\"src/test\"))", "assertEquals(2, Files.size(Path.of(at, \"one.lnk\")));",
            listOf(settings("beta"), "beta/build.gradle.kts" to "plugins { base }\n", "beta/src/fixtures/one.txt" to "1\n"),
        ) { File(it, "beta/src/fixtures/one.txt").writeText("100\n") }
    }

    // Track: code reading. Boundary: the link leads to a directory, nothing hands it over, and the test meets a file that is new behind it.
    @Test
    fun `a file added behind a committed link into another module runs the test that walks the link`(@TempDir dir: File) {
        link(dir, "src/test/data", "../../beta/src/fixtures")
        outside(
            dir, "", "try (var files = Files.walk(Path.of(\"src/test/data\"), FileVisitOption.FOLLOW_LINKS)) { assertEquals(1, files.filter(Files::isRegularFile).count()); }",
            listOf(settings("beta"), "beta/build.gradle.kts" to "plugins { base }\n", "beta/src/fixtures/one.txt" to "1\n"),
        ) { File(it, "beta/src/fixtures/two.txt").writeText("2\n") }
    }
}
