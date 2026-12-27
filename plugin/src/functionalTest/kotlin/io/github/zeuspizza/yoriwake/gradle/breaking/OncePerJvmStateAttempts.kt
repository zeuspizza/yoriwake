package io.github.zeuspizza.yoriwake.gradle.breaking

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Attempts on state a test JVM builds once and every later test shares. Coverage credits such
 * work to whichever test or window triggered it, so a changed class selects every test that ran at
 * or after it first arrived in the JVM. Work no test owns runs every test of the JVM that ran it,
 * and forces a full run when that is every test. A map that cannot
 * be read runs everything.
 */
class OncePerJvmStateAttempts : BreakAttempt() {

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

    /** Codec's class file copied to a name that is not a class file: reading it dates nothing. */
    private val copiedCodecBuild = minimalBuild.replace(
        "tasks.test { useJUnitPlatform() }",
        """
        val copyCodec = tasks.register<Copy>("copyCodec") {
            dependsOn(tasks.compileJava)
            from(layout.buildDirectory.file("classes/java/main/dev/sample/Codec.class"))
            rename { "Codec.bytes" }
            into(layout.buildDirectory.dir("copies"))
        }
        tasks.test {
            useJUnitPlatform()
            dependsOn(copyCodec)
            systemProperty("codec.copy", layout.buildDirectory.file("copies/Codec.bytes").get().asFile.absolutePath)
        }
        """.trimIndent(),
    )

    /** A test that asserts on Codec's bytes, read from the copy, without loading or executing Codec. */
    private fun copyReader(name: String) = source(
        "src/test/java/dev/sample/$name.java",
        """
        package dev.sample;
        import java.nio.charset.StandardCharsets;
        import java.nio.file.Files;
        import java.nio.file.Paths;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertFalse;
        class $name {
            @Test void noAppend() throws Exception {
                byte[] bytes = Files.readAllBytes(Paths.get(System.getProperty("codec.copy")));
                assertFalse(new String(bytes, StandardCharsets.ISO_8859_1).contains("append"));
            }
        }
        """,
    )

    private fun changeCodec(dir: File) {
        val file = File(dir, codec.first)
        file.writeText(file.readText().replace("reverse()", "reverse().append(\"!\")"))
    }

    // Track: code reading. Boundary: MapReader reads a missing coverage file as "no map", which runs
    // everything. A run declined over in-JVM parallelism ran every test and still leaves no map, so
    // the next selecting run, with the parallelism gone, must not read the absence as a map that
    // covers nothing.
    @Test
    fun `a map a declined run never wrote runs everything once the decline is gone`(@TempDir dir: File) {
        val parallel = "src/test/resources/junit-platform.properties" to
            "junit.jupiter.execution.parallel.enabled=true\n"

        val result = attempt(
            dir, "dev.sample.A9CodecTest", Aim.Forced("map-unusable"),
            listOf(codec, other, first, codecTest, parallel),
        ) {
            File(it, parallel.first).delete()
            changeCodec(it)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: what a class's first load in the window between two test
    // classes is filed under. The take that opens the next class's first test drains it under the
    // class-scoped record of the two classes on either side, whose position precedes every later
    // test; the window's coverage selects only those two classes, so a third class that reads the
    // state the window built is reached by the JVM-wide rule alone.
    @Test
    fun `state an @AfterAll built between two classes selects a later class that reads it`(@TempDir dir: File) {
        val cache = source(
            "src/test/java/dev/sample/Cache.java",
            "package dev.sample;\npublic final class Cache { public static String value; }",
        )
        val builder = source(
            "src/test/java/dev/sample/A1BuilderTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.AfterAll;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1BuilderTest {
                @Test void runs() { assertEquals(1, new Other().one()); }
                @AfterAll static void build() { Cache.value = new Codec().encode("abc"); }
            }
            """,
        )
        val middle = source(
            "src/test/java/dev/sample/A2MiddleTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A2MiddleTest { @Test void runs() { assertEquals(1, new Other().one()); } }
            """,
        )
        val target = source(
            "src/test/java/dev/sample/A3CachedTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A3CachedTest { @Test void readsCache() { assertEquals("cba", Cache.value); } }
            """,
        )

        val result = attempt(
            dir, "dev.sample.A3CachedTest", Aim.Row("shares-jvm-changed-class"),
            listOf(codec, other, first, cache, builder, middle, target, codecTest, classOrderByName),
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a jar read with code other than the JDK's zip is recorded by
    // path, and the decoder lists its entries only when the run is over. A jar the test deleted by
    // then cannot be listed, which must count as every class touched from that test, not none.
    @Test
    fun `a jar read and deleted before the decode selects every later test in its JVM`(@TempDir dir: File) {
        val scanner = source(
            "src/test/java/dev/sample/A1JarScanTest.java",
            """
            package dev.sample;
            import java.io.File;
            import java.io.FileInputStream;
            import java.io.FileOutputStream;
            import java.util.zip.ZipEntry;
            import java.util.zip.ZipInputStream;
            import java.util.zip.ZipOutputStream;
            import org.junit.jupiter.api.Test;
            import org.junit.jupiter.api.io.TempDir;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1JarScanTest {
                @TempDir File temp;
                @Test void scans() throws Exception {
                    File jar = new File(temp, "plugin.jar");
                    try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(jar))) {
                        out.putNextEntry(new ZipEntry("dev/sample/Plugin.class"));
                        out.write(new byte[] {1, 2, 3});
                        out.closeEntry();
                    }
                    try (ZipInputStream in = new ZipInputStream(new FileInputStream(jar))) {
                        assertEquals("dev/sample/Plugin.class", in.getNextEntry().getName());
                    }
                }
            }
            """,
        )

        val result = attempt(
            dir, "dev.sample.A2ReaderTest", Aim.Row("shares-jvm-unobserved"),
            listOf(codec, other, first, scanner, copyReader("A2ReaderTest"), codecTest, classOrderByName),
            buildScript = copiedCodecBuild,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: the startup window ends at the Platform's plan start, and
    // everything before it belongs to no test. A launcher session listener runs before discovery,
    // so state it builds from a class is startup coverage, which no test owns. In the one JVM every
    // test shares, that startup work comes before every test, so the run is a full one.
    @Test
    fun `state a launcher session listener built from a changed class forces a full run`(@TempDir dir: File) {
        val sessionBuild = minimalBuild.replace(
            "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")",
            "testImplementation(\"org.junit.platform:junit-platform-launcher\")",
        )
        val listener = source(
            "src/test/java/dev/sample/CodecSession.java",
            """
            package dev.sample;
            import org.junit.platform.launcher.LauncherSession;
            import org.junit.platform.launcher.LauncherSessionListener;
            public class CodecSession implements LauncherSessionListener {
                @Override public void launcherSessionOpened(LauncherSession session) {
                    System.setProperty("codec.abc", new Codec().encode("abc"));
                }
            }
            """,
        )
        val registration = "src/test/resources/META-INF/services/org.junit.platform.launcher.LauncherSessionListener" to
            "dev.sample.CodecSession\n"
        val target = source(
            "src/test/java/dev/sample/A1SessionTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1SessionTest { @Test void readsSession() { assertEquals("cba", System.getProperty("codec.abc")); } }
            """,
        )

        val result = attempt(
            dir, "dev.sample.A1SessionTest", Aim.Forced("startup-coverage"),
            listOf(codec, other, first, listener, registration, target, classOrderByName),
            buildScript = sessionBuild,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: startup work is credited to the JVM that ran it, at its start.
    // In a JVM per class, a post-discovery filter runs a changed class only where the plan holds
    // the class that reads its result: that JVM's tests run, and the JVM that never loaded it is
    // left out.
    @Test
    fun `a startup change in one JVM per class runs only the tests of the JVM that ran it`(@TempDir dir: File) {
        val forkedBuild = minimalBuild.replace(
            "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")",
            "testImplementation(\"org.junit.platform:junit-platform-launcher\")",
        ).replace("tasks.test { useJUnitPlatform() }", "tasks.test { useJUnitPlatform(); forkEvery = 1 }")
        val filter = source(
            "src/test/java/dev/sample/CodecFilter.java",
            """
            package dev.sample;
            import org.junit.platform.engine.FilterResult;
            import org.junit.platform.engine.TestDescriptor;
            import org.junit.platform.launcher.PostDiscoveryFilter;
            public class CodecFilter implements PostDiscoveryFilter {
                @Override public FilterResult apply(TestDescriptor descriptor) {
                    if (descriptor.getUniqueId().toString().contains("A1StartupTest")) {
                        try {
                            // By name, so a JVM whose plan lacks the class never loads Codec.
                            Class<?> codec = Class.forName("dev.sample.Codec");
                            Object encoded = codec.getMethod("encode", String.class)
                                .invoke(codec.getDeclaredConstructor().newInstance(), "abc");
                            System.setProperty("codec.abc", (String) encoded);
                        } catch (ReflectiveOperationException e) {
                            throw new IllegalStateException(e);
                        }
                    }
                    return FilterResult.included("kept");
                }
            }
            """,
        )
        val registration = "src/test/resources/META-INF/services/org.junit.platform.launcher.PostDiscoveryFilter" to
            "dev.sample.CodecFilter\n"
        val target = source(
            "src/test/java/dev/sample/A1StartupTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1StartupTest { @Test void readsFilter() { assertEquals("cba", System.getProperty("codec.abc")); } }
            """,
        )
        val otherTest = source(
            "src/test/java/dev/sample/A0OtherTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A0OtherTest { @Test void usesOther() { assertEquals(1, new Other().one()); } }
            """,
        )

        val result = attempt(
            dir, "dev.sample.A1StartupTest", Aim.Row("shares-jvm-changed-class"),
            listOf(codec, other, otherTest, filter, registration, target),
            buildScript = forkedBuild,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a JUnit 4 class's @AfterClass runs after its last test, and
    // on the vintage engine the window after a runner's test names no class, so its code is filed
    // as no test's, first touched after the JVM's first test. The JVM's tests run from its start,
    // the class whose teardown it was included, and the JVM that never ran the code is left out.
    @Test
    fun `a teardown change after the last test runs only the class whose JVM ran it`(@TempDir dir: File) {
        val build = minimalBuild.replace(
            "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")",
            "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")\n" +
                "testImplementation(\"junit:junit:4.13.2\")\ntestRuntimeOnly(\"org.junit.vintage:junit-vintage-engine\")",
        ).replace("tasks.test { useJUnitPlatform() }", "tasks.test { useJUnitPlatform(); forkEvery = 1 }")
        val otherTest = source(
            "src/test/java/dev/sample/A0OtherTest.java",
            """
            package dev.sample;
            import org.junit.Test;
            import static org.junit.Assert.assertEquals;
            public class A0OtherTest { @Test public void usesOther() { assertEquals(1, new Other().one()); } }
            """,
        )
        val target = source(
            "src/test/java/dev/sample/A1TeardownTest.java",
            """
            package dev.sample;
            import org.junit.AfterClass;
            import org.junit.Test;
            import static org.junit.Assert.assertEquals;
            public class A1TeardownTest {
                @Test public void usesOther() { assertEquals(1, new Other().one()); }
                @AfterClass public static void encodes() { assertEquals("cba", new Codec().encode("abc")); }
            }
            """,
        )

        val result = attempt(
            dir, "dev.sample.A1TeardownTest", Aim.Row("shares-jvm-changed-class"),
            listOf(codec, other, otherTest, target),
            buildScript = build,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a budgeted recording is two tasks and one map. The JVM of the class it
    // picked dies, the next recording has nothing changed to run for, and a selecting run then reads the map.
    @Test
    fun `a class whose own JVM died in a budgeted recording is recorded by the next one and selected`(@TempDir dir: File) {
        fun slow(name: String, body: String) = source(
            "src/test/java/dev/sample/$name.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class $name { @Test void one() throws Exception { Thread.sleep(500); $body } }
            """,
        )
        val budget = arrayOf("-Pyoriwake.isolatedCaptureBudget=2.2x", "-Pyoriwake.isolatedCaptureForks=1", "-Dyoriwake.internal.isolatedTask=true")
        val result = attempt(
            dir, "dev.sample.A9LaterTest", Aim.Row("reaches-change"),
            listOf(
                codec, other, classOrderByName,
                source("src/main/java/dev/sample/Late.java", "package dev.sample;\npublic class Late { public int two() { return 2; } }"),
                slow("A0UnrelatedTest", "assertEquals(1, new Other().one());"),
                slow("A5CodecTest", "assertEquals(\"cba\", new Codec().encode(\"abc\"));"),
                slow("A9LaterTest", "if (new java.io.File(\"die\").exists()) Runtime.getRuntime().halt(1); assertEquals(2, new Late().two());"),
            ),
        ) {
            File(it, ".git/info/exclude").appendText("\ndie\n")
            File(it, "die").writeText("")
            val died = runner(it, "test", *budget).run().output
            check("testYoriwakeIsolated FAILED" in died) { died }
            check(File(it, "die").delete())
            check("map updated" in runner(it, "test", *budget).build().output) { "the next recording left the map as it was" }
            File(it, "build/test-results").deleteRecursively()
            File(it, "src/main/java/dev/sample/Late.java").run { writeText(readText().replace("return 2", "return 3")) }
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    /** Records in isolation: a selecting run does not take the setting. */
    private val isolated = "gradle.properties" to "yoriwake.isolatedCapture=true\n"

    private fun checks(name: String, body: String) = source(
        "src/test/java/dev/sample/$name.java", "package dev.sample;\nclass $name { void checkIt() { $body } }",
    )

    private val codecChecks = "if (!\"cba\".equals(new Codec().encode(\"abc\"))) throw new AssertionError(\"changed\");"

    // Track: code reading. Boundary: an isolated recording gives a class file it takes for a helper no JVM of
    // its own. One that holds a test all the same has to run, and be recorded, in the JVM those classes share.
    @Test
    fun `a test class an isolated recording takes for a helper is recorded and selected`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.K1CodecChecks", Aim.Row("reaches-change"),
            listOf(codec, other, first, isolated, *checksEngine, checks("K0OtherChecks", "new Other().one();"), checks("K1CodecChecks", codecChecks)),
            buildScript = checksBuild,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: two classes taken for helpers share one JVM, and the second reads what
    // the first computed there. Its own coverage does not hold the changed class.
    @Test
    fun `state a class taken for a helper leaves to the next one runs that one when it changes`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.K2ReadsChecks", Aim.Row("shares-jvm-changed-class"),
            listOf(
                codec, other, first, isolated, *checksEngine, checks("K0OtherChecks", "new Other().one();"),
                checks("K1LeavesChecks", "System.setProperty(\"codec.abc\", new Codec().encode(\"abc\"));"),
                checks("K2ReadsChecks", "if (!\"cba\".equals(System.getProperty(\"codec.abc\"))) throw new AssertionError(\"changed\");"),
            ),
            buildScript = checksBuild,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: the file is first read once the class's last test is over, by its teardown.
    @Test
    fun `a generated resource only a teardown reads runs that teardown's class`(@TempDir dir: File) {
        val build = minimalBuild.replace(
            "tasks.test { useJUnitPlatform() }",
            """
            tasks.test { useJUnitPlatform() }
            val limits by tasks.registering(Copy::class) { from("limits"); into(layout.buildDirectory.dir("limits")); rename { "made.txt" } }
            sourceSets.test { output.dir(mapOf("builtBy" to limits), layout.buildDirectory.dir("limits")) }
            yoriwake { pathIgnore.add("limits/**") }
            """.trimIndent(),
        )
        val teardown = source(
            "src/test/java/dev/sample/A1TeardownTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.*;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1TeardownTest {
                @Test void passes() { assertEquals(1, new Other().one()); }
                @AfterAll static void limit() throws Exception {
                    assertEquals("10", new String(A1TeardownTest.class.getResourceAsStream("/made.txt").readAllBytes()).trim());
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1TeardownTest", Aim.Row("shares-jvm-moved-classpath-file"),
            listOf(codec, other, first, teardown, "limits/limit.txt" to "10\n", classOrderByName), build,
        ) { File(it, "limits/limit.txt").writeText("11\n") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }
}
