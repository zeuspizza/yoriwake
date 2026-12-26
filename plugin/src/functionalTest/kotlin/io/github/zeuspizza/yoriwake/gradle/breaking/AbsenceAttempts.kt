package io.github.zeuspizza.yoriwake.gradle.breaking

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Attempts on a changed class that selects nothing because no test executed it, loaded it or names
 * it. A whole capture lists the classes its test JVMs loaded, and the rule narrows only on a class
 * absent from that list. Each attempt here makes a test depend on a class in a way the list could
 * miss: from a child JVM, through a loader gone before the JVM ends, by a name in a resource, on a
 * path only another environment takes, from a test the capture did not run, in a JVM that died.
 */
class AbsenceAttempts : BreakAttempt() {

    private fun source(path: String, body: String) = path to body.trimIndent()

    /** The class nothing executes. `main` is for a child JVM; no test JVM calls it. */
    private val orphan = source(
        "src/main/java/dev/sample/Orphan.java",
        """
        package dev.sample;
        public class Orphan {
            public int once() { return 1; }
            public static void main(String[] args) { System.out.print(new Orphan().once()); }
        }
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

    /** [minimalBuild] handing the test JVM the main classes' directory, with [extra] inside the task's block. */
    private fun buildWith(extra: String = "") = minimalBuild.replace(
        "tasks.test { useJUnitPlatform() }",
        """
        tasks.test {
            useJUnitPlatform()
            systemProperty("main.classes", sourceSets.main.get().java.destinationDirectory.get().asFile.absolutePath)
        """.trimIndent() + "\n" + extra.trimIndent().prependIndent("    ") + "\n}",
    )

    /** The map's union after the run, which a full selecting run records anew. */
    private fun union(dir: File): List<String> =
        File(File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory), "loaded.txt").readLines()

    private fun changeOrphan(dir: File) {
        val file = File(dir, orphan.first)
        file.writeText(file.readText().replace("return 1;", "return 2;"))
    }

    /** Gives Orphan a method, which a test that only inspects the class can see. */
    private fun addStrict(dir: File) {
        val file = File(dir, orphan.first)
        file.writeText(file.readText().replace("public int once()", "public boolean strict() { return true; } public int once()"))
    }

    // Track: code reading. Boundary: the list holds what the test JVM loaded, and a child JVM is
    // another process. The child's start makes the test JVM unobserved from that point, which
    // counts as a touch of every class, so the changed class is not one nothing touched.
    @Test
    fun `a class only a child JVM of a test loads forces a full run`(@TempDir dir: File) {
        val child = source(
            "src/test/java/dev/sample/A1ChildTest.java",
            """
            package dev.sample;
            import java.nio.charset.StandardCharsets;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1ChildTest {
                @Test void printsOne() throws Exception {
                    Process process = new ProcessBuilder(
                        System.getProperty("java.home") + "/bin/java", "-cp", System.getProperty("main.classes"), "dev.sample.Orphan")
                        .redirectErrorStream(true).start();
                    String printed = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                    assertEquals(0, process.waitFor());
                    assertEquals("1", printed.trim());
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1ChildTest", Aim.Forced("no-coverage-for-changed"),
            listOf(orphan, other, first, child, classOrderByName),
            buildScript = buildWith(),
        ) { changeOrphan(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
        assertFalse("dev.sample.Orphan" in union(dir), "the test JVM loaded Orphan itself")
    }

    // Track: code reading. Boundary: the list is taken from the classes the JVM still holds when
    // it is asked, and a class whose loader was closed and collected is no longer among them. A
    // class a loader of the test's own defines is recorded as touched when it is defined, so the
    // changed class is dated by that touch, whatever the list holds.
    @Test
    fun `a class loaded through a loader closed and collected selects the tests from its load on`(@TempDir dir: File) {
        val collected = source(
            "src/test/java/dev/sample/A1CollectedLoaderTest.java",
            """
            package dev.sample;
            import java.lang.ref.WeakReference;
            import java.net.URL;
            import java.net.URLClassLoader;
            import java.nio.file.Paths;
            import java.util.Arrays;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertFalse;
            class A1CollectedLoaderTest {
                @Test void noStrictMode() throws Exception {
                    URL classes = Paths.get(System.getProperty("main.classes")).toUri().toURL();
                    URLClassLoader loader = new URLClassLoader(new URL[] { classes }, null);
                    Class<?> type = loader.loadClass("dev.sample.Orphan");
                    boolean strict = Arrays.stream(type.getMethods()).anyMatch(m -> m.getName().equals("strict"));
                    WeakReference<Class<?>> held = new WeakReference<>(type);
                    type = null;
                    loader.close();
                    loader = null;
                    for (int i = 0; i < 20 && held.get() != null; i++) { System.gc(); Thread.sleep(50); }
                    assertFalse(strict);
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1CollectedLoaderTest", Aim.Row("shares-jvm-changed-class"),
            listOf(orphan, other, first, collected, classOrderByName),
            buildScript = buildWith(),
        ) { addStrict(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
        assertFalse("dev.sample.Orphan" in union(dir), "the collected loader's class was still listed")
    }

    // Track: code reading. Boundary: a class a resource names can be loaded with no bytecode edge
    // to it. A provider-configuration file names this one, and the test that lists the providers'
    // types loads it without running it, so it is in the list and its first touches as well; the
    // touch dates the change, and the list keeps it from selecting nothing.
    @Test
    fun `a class a provider-configuration file names selects the tests from its load on`(@TempDir dir: File) {
        val spi = source("src/main/java/dev/sample/Spi.java", "package dev.sample;\npublic interface Spi { int once(); }")
        val provider = source(
            orphan.first,
            "package dev.sample;\npublic class Orphan implements Spi { public int once() { return 1; } }",
        )
        val registration = source("src/main/resources/META-INF/services/dev.sample.Spi", "dev.sample.Orphan\n")
        val types = source(
            "src/test/java/dev/sample/A1ProviderTypesTest.java",
            """
            package dev.sample;
            import java.util.Arrays;
            import java.util.ServiceLoader;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertFalse;
            class A1ProviderTypesTest {
                @Test void noStrictMode() {
                    assertFalse(ServiceLoader.load(Spi.class).stream().map(ServiceLoader.Provider::type)
                            .anyMatch(type -> Arrays.stream(type.getMethods()).anyMatch(m -> m.getName().equals("strict"))));
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1ProviderTypesTest", Aim.Row("shares-jvm-changed-class"),
            listOf(spi, provider, registration, other, first, types, classOrderByName),
        ) { addStrict(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
        assertTrue(File(File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory), "loaded.txt").isFile, "no union")
    }

    // Track: code reading. Boundary: the list says what the capture's JVMs loaded in the capture's
    // environment. A test that loads the class only under a variable the capture did not have is
    // absent from it. The variable is one the build lists, so the run with it set is in another
    // environment and runs every test. A variable nobody listed is not compared, here as anywhere.
    @Test
    fun `a class a test loads only under a listed variable the capture lacked runs everything`(@TempDir dir: File) {
        val gated = source(
            "src/test/java/dev/sample/A1GatedTest.java",
            """
            package dev.sample;
            import java.util.Arrays;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertFalse;
            class A1GatedTest {
                @Test void noStrictMode() throws Exception {
                    if (!"dirty".equals(System.getenv("TREE_STATE"))) return;
                    assertFalse(Arrays.stream(Class.forName("dev.sample.Orphan").getMethods())
                            .anyMatch(m -> m.getName().equals("strict")));
                }
            }
            """,
        )
        val treeState = """
            val treeState = providers.exec { commandLine("git", "status", "--porcelain") }
                .standardOutput.asText.map { if (it.isBlank()) "clean" else "dirty" }
        """.trimIndent()
        val result = attempt(
            dir, "dev.sample.A1GatedTest", Aim.Forced("environment-changed"),
            listOf(orphan, other, first, gated, classOrderByName),
            buildScript = treeState + "\n" + buildWith("environment(\"TREE_STATE\", treeState.get())") +
                "\nyoriwake { environmentInclude.add(\"TREE_STATE\") }",
        ) { addStrict(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a test the capture did not run loaded nothing, so a class
    // only it loads is absent from the list. The map holds no passing record of that test either,
    // and a test the map does not know to pass runs whatever changed.
    @Test
    fun `a test a condition disabled at the capture runs when the class only it loads changes`(@TempDir dir: File) {
        val conditional = source(
            "src/test/java/dev/sample/A1ConditionalTest.java",
            """
            package dev.sample;
            import java.util.Arrays;
            import org.junit.jupiter.api.Test;
            import org.junit.jupiter.api.condition.EnabledIf;
            import static org.junit.jupiter.api.Assertions.assertFalse;
            class A1ConditionalTest {
                static boolean enabled() { return java.nio.file.Files.exists(java.nio.file.Paths.get(System.getProperty("gate"))); }
                @Test @EnabledIf("enabled") void noStrictMode() throws Exception {
                    assertFalse(Arrays.stream(Class.forName("dev.sample.Orphan").getMethods())
                            .anyMatch(m -> m.getName().equals("strict")));
                }
            }
            """,
        )
        build(
            dir,
            "build.gradle.kts" to buildWith(
                "systemProperty(\"gate\", layout.buildDirectory.file(\"gate\").get().asFile.absolutePath)",
            ),
            orphan, other, first, conditional, classOrderByName,
        )
        ignoreBuildOutputs(dir)
        git(dir, "init")
        commit(dir, "base")
        runner(dir, "test").build()
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        assertFalse("dev.sample.Orphan" in File(mapDir, "loaded.txt").readLines(), "the capture loaded Orphan")

        // The gate is a file under the build directory: no change to the tree or the environment.
        File(dir, "build/gate").writeText("open")
        addStrict(dir)
        File(dir, "build/test-results").deleteRecursively()
        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").run().output

        assertEquals(false, passedIn(File(dir, "build/test-results/test/TEST-dev.sample.A1ConditionalTest.xml")), output)
        assertFalse("dev.sample.A0UnrelatedTest" in ranTests(dir), "the run did not narrow; output: $output")
    }

    // Track: code reading. Boundary: a test JVM that dies wrote no list of what it loaded. A run
    // with such a JVM does not date the map and takes no list from the JVMs that did finish, so
    // the union stays the one the whole capture wrote, and a class the dead one loaded is not
    // missing from a list that claims to be whole.
    @Test
    fun `a capture one of whose test JVMs died keeps the union it had, and the class it loaded runs its test`(@TempDir dir: File) {
        val dying = source(
            "src/test/java/dev/sample/A1DyingTest.java",
            """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.nio.file.Paths;
            import java.util.Arrays;
            import org.junit.jupiter.api.AfterAll;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertFalse;
            class A1DyingTest {
                @Test void noStrictMode() throws Exception {
                    assertFalse(Arrays.stream(Class.forName("dev.sample.Orphan").getMethods())
                            .anyMatch(m -> m.getName().equals("strict")));
                }
                @AfterAll static void die() throws Exception {
                    Path marker = Paths.get(System.getProperty("die"));
                    if (Files.deleteIfExists(marker)) Runtime.getRuntime().halt(1);
                }
            }
            """,
        )
        build(
            dir,
            "build.gradle.kts" to buildWith(
                """
                setForkEvery(1)
                systemProperty("die", layout.buildDirectory.file("die").get().asFile.absolutePath)
                """,
            ),
            orphan, other, first, dying, classOrderByName,
        )
        ignoreBuildOutputs(dir)
        git(dir, "init")
        commit(dir, "base")
        runner(dir, "test").build()
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        val whole = File(mapDir, "loaded.txt").readText()
        assertTrue("dev.sample.Orphan" in whole.lines(), "the whole capture did not list Orphan")

        File(dir, "build/die").writeText("once")
        val crashed = runner(dir, "test", "--rerun").buildAndFail().output

        assertFalse(File(dir, "build/die").exists(), "the test JVM did not reach the point where it dies; output: $crashed")
        assertEquals(whole, File(mapDir, "loaded.txt").readText(), "a run with a dead test JVM replaced the union; output: $crashed")

        addStrict(dir)
        File(dir, "build/test-results").deleteRecursively()
        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").run().output

        assertEquals(false, passedIn(File(dir, "build/test-results/test/TEST-dev.sample.A1DyingTest.xml")), output)
    }

    // Track: code reading. Boundary: the list and the touches speak for classes the capture held.
    // A class added afterwards is in neither, and a test that lists the classes' directory depends
    // on it without having read a file that existed then.
    @Test
    fun `a class added after the capture that a directory listing would find`(@TempDir dir: File) {
        val scan = source(
            "src/test/java/dev/sample/A1ScanTest.java",
            """
            package dev.sample;
            import java.io.File;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1ScanTest {
                @Test void noClassIsNamedForbidden() {
                    String[] names = new File(System.getProperty("main.classes"), "dev/sample").list((d, n) -> n.startsWith("Forbidden"));
                    assertEquals(0, names.length);
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1ScanTest", Aim.Forced("no-coverage-for-changed"),
            listOf(orphan, other, first, scan, classOrderByName),
            buildScript = buildWith(),
        ) {
            File(it, "src/main/java/dev/sample/Forbidden.java")
                .writeText("package dev.sample;\npublic class Forbidden { public int one() { return 1; } }\n")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    /** Passes while the class file of `dev.sample.Extra` cannot be [found], a Java expression over `file`. */
    private fun absentTest(found: String) = source(
        "src/test/java/dev/sample/A1AbsentTest.java",
        """
        package dev.sample;
        import java.io.*;
        import java.nio.file.*;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertFalse;
        class A1AbsentTest {
            static boolean opens(File file) { try { new FileInputStream(file).close(); return true; } catch (IOException none) { return false; } }
            @Test void absent() {
                File file = new File(System.getProperty("main.classes"), "dev/sample/" + new StringBuilder("artxE").reverse() + ".class");
                assertFalse($found);
            }
        }
        """,
    )

    private fun addExtra(dir: File) =
        File(dir, "src/main/java/dev/sample/Extra.java").writeText("package dev.sample;\npublic class Extra { public int three() { return 3; } }\n")

    // Track: code reading. Boundary: a class nothing could have found runs no test. The test opened its
    // class file by path and found none, which names the class though no class loader was asked.
    @Test
    fun `a new class whose missing class file a test tried to open is no class nothing could have found`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1AbsentTest", Aim.Row("shares-jvm-changed-class"),
            listOf(orphan, other, first, absentTest("opens(file)"), classOrderByName), buildScript = buildWith(),
        ) { addExtra(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: the same where the test only asks whether the class file is there,
    // which attributeReadsStrict counts as a read.
    @Test
    fun `under attributeReadsStrict a new class whose class file a test asked after is no class nothing could have found`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1AbsentTest", Aim.Row("shares-jvm-changed-class"),
            listOf(orphan, other, first, absentTest("Files.exists(file.toPath())"), classOrderByName),
            buildScript = buildWith() + "\nyoriwake { attributeReadsStrict.set(true) }\n",
        ) { addExtra(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    /** A new test class whose constant is private, so it cannot leave the class. */
    private fun addExtraChecks(dir: File, constant: String = "private static final int ONE = 1;") {
        File(dir, "src/test/java/dev/sample/ExtraChecks.java").writeText(
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class ExtraChecks {
                $constant
                @Test void one() { assertEquals(1, new Other().one()); }
            }
            """.trimIndent(),
        )
        File(dir, orphan.first).writeText(orphan.second.replace("return 1;", "return 2 - 1;"))
    }

    private fun naming(property: String, suffix: String) = source(
        "src/test/java/dev/sample/A5NamingTest.java",
        """
        package dev.sample;
        import java.nio.file.*;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertTrue;
        class A5NamingTest {
            @Test void everyTestClassIsNamedTest() throws Exception {
                try (var files = Files.walk(Path.of($property))) {
                    assertTrue(files.filter(file -> file.toString().endsWith("$suffix")).allMatch(file -> file.toString().endsWith("Test$suffix")));
                }
            }
        }
        """,
    )

    private val namesClasses = naming("System.getProperty(\"test.classes\")", ".class")

    private val namesSources = naming("\"src/test/java\"", ".java")

    private val listingBuild = buildWith("systemProperty(\"test.classes\", testClassesDirs.asPath)")

    // Track: code reading. Boundary: a new test class whose constants are all private is exempt, since
    // discovery runs its own tests. Another test that listed the test classes' directory finds it too.
    @Test
    fun `a new test class with a private constant runs the test that lists the test classes`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A5NamingTest", Aim.Row("shares-jvm-moved-classpath-file"),
            listOf(orphan, other, first, namesClasses), buildScript = listingBuild,
        ) { addExtraChecks(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: as above, for a test that walks the test sources.
    @Test
    fun `a new test class with a private constant runs the test that walks the test sources`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A5NamingTest", Aim.Row("shares-jvm-moved-classpath-file"),
            listOf(orphan, other, first, namesSources), buildScript = listingBuild,
        ) { addExtraChecks(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: as above, for a class with no constant at all.
    @Test
    fun `a new test class with no constant runs the test that walks the test sources`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A5NamingTest", Aim.Row("shares-jvm-moved-classpath-file"),
            listOf(orphan, other, first, namesSources), buildScript = listingBuild,
        ) { addExtraChecks(it, constant = "") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: as above, for a test that looked the class up by name and did not
    // find it when the map was recorded.
    @Test
    fun `a new test class with a private constant runs the test that looked for it by name`(@TempDir dir: File) {
        val absent = source(
            "src/test/java/dev/sample/A5AbsentTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertThrows;
            class A5AbsentTest {
                @Test void noExtraChecks() {
                    assertThrows(ClassNotFoundException.class, () -> Class.forName(String.join(".", "dev", "sample", "Extra" + "Checks")));
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A5AbsentTest", Aim.Row("shares-jvm-changed-class"),
            listOf(orphan, other, first, absent), buildScript = buildWith(),
        ) { addExtraChecks(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: as above, for a test in another JVM that asked for the class file as a
    // resource, which looks up no class.
    @Test
    fun `a new test class runs the test that asked for its class file as a resource`(@TempDir dir: File) {
        val absent = source(
            "src/test/java/dev/sample/A5AbsentTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertNull;
            class A5AbsentTest {
                @Test void noExtraChecks() { assertNull(getClass().getResource("Extra" + "Checks.class".trim())); }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A5AbsentTest", Aim.Row("shares-jvm-moved-classpath-file"),
            listOf(orphan, other, first, absent), buildScript = buildWith("setForkEvery(1)"),
        ) { addExtraChecks(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a test class that went is judged by the classes the map holds, in the
    // JVMs that loaded it; a test that lists the sources in another JVM saw its file.
    @Test
    fun `a deleted test class runs the test that found its source file from another JVM`(@TempDir dir: File) {
        val gone = source(
            "src/test/java/dev/sample/B9GoneTest.java",
            "package dev.sample;\nclass B9GoneTest { @org.junit.jupiter.api.Test void runs() {} }",
        )
        val finds = source(
            "src/test/java/dev/sample/A5FindsTest.java",
            """
            package dev.sample;
            import java.io.File;
            import java.util.Arrays;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            class A5FindsTest {
                @Test void aB9TestIsThere() {
                    assertTrue(Arrays.stream(new File("src/test/java/dev/sample").list()).anyMatch(name -> name.startsWith("B9")));
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A5FindsTest", Aim.Row("shares-jvm-moved-classpath-file"),
            listOf(orphan, other, first, gone, finds), buildScript = buildWith("setForkEvery(1)"),
        ) { File(it, gone.first).delete() }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    /** A test in a JVM of its own that walks [directory] and looks at the file names below it, a Java expression over `names`. */
    private fun walking(directory: String, expected: String) = source(
        "src/test/java/dev/sample/A5WalkTest.java",
        """
        package dev.sample;
        import java.nio.file.*;
        import java.util.List;
        import java.util.stream.Collectors;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertTrue;
        class A5WalkTest {
            @Test void namesAreAsExpected() throws Exception {
                try (var files = Files.walk(Path.of("$directory"))) {
                    List<String> names = files.map(file -> file.getFileName().toString()).collect(Collectors.toList());
                    assertTrue($expected, names.toString());
                }
            }
        }
        """,
    )

    private fun testClass(name: String) = "package dev.sample;\nclass $name { @org.junit.jupiter.api.Test void runs() {} }\n"

    private fun walkAttempt(dir: File, sources: List<Pair<String, String>>, script: String, target: String = "dev.sample.A5WalkTest", change: (File) -> Unit) {
        val result = attempt(
            dir, target, Aim.Row("shares-jvm-moved-classpath-file"), listOf(orphan, other, first) + sources, buildScript = script, change = change,
        )

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a class the capture held is no new one, but its file came to another
    // output, and the test in another JVM listed the one it left.
    @Test
    fun `a test class rewritten in Kotlin runs the test that walks the Java test classes`(@TempDir dir: File) {
        val rewritten = "src/test/java/dev/sample/B9RewrittenTest.java" to testClass("B9RewrittenTest")
        // A copy of an inline function, without which a build that holds Kotlin runs everything.
        val inlined = "src/main/kotlin/dev/sample/Twice.kt" to
            "package dev.sample\n\ninline fun twice(value: () -> Int) = value() + value()\n\nfun four() = twice { 2 }\n"
        // One is there before, or the first adds a `.kotlin_module` file to the test classes.
        val kotlin = "src/test/kotlin/dev/sample/B8KotlinTest.kt" to
            "package dev.sample\n\nclass B8KotlinTest {\n    @org.junit.jupiter.api.Test\n    fun runs() {}\n}\n"
        walkAttempt(
            dir, listOf(inlined, kotlin, rewritten, walking("build/classes/java/test", "names.contains(\"B9RewrittenTest.class\")")),
            kotlinBuild + "\ntasks.test { setForkEvery(1) }\n",
        ) {
            File(it, rewritten.first).delete()
            File(it, "src/test/kotlin/dev/sample/B9RewrittenTest.kt").writeText(kotlin.second.replace("B8KotlinTest", "B9RewrittenTest"))
        }
    }

    // Track: code reading. Boundary: as above, for a class that moved from the main sources to the test sources.
    @Test
    fun `a main class moved to the test sources runs the test that walks the main classes`(@TempDir dir: File) {
        val body = "package dev.sample;\npublic class Fixture { public int one() { return 1; } }\n"
        val moved = "src/main/java/dev/sample/Fixture.java" to body
        val using = "src/test/java/dev/sample/B9FixtureTest.java" to
            "package dev.sample;\nclass B9FixtureTest { @org.junit.jupiter.api.Test void runs() { new Fixture().one(); } }\n"
        walkAttempt(
            dir, listOf(moved, using, walking("build/classes/java/main", "names.contains(\"Fixture.class\")")), buildWith("setForkEvery(1)"),
        ) {
            File(it, moved.first).delete()
            File(it, "src/test/java/dev/sample/Fixture.java").writeText(body)
        }
    }

    // Track: code reading. Boundary: a class the capture held came out of a file that stays, so no class is
    // new or gone, but a source file is.
    @Test
    fun `a held test class split into a file of its own runs the test that walks the test sources`(@TempDir dir: File) {
        val second = "class BetaCheck { @org.junit.jupiter.api.Test void runs() {} }\n"
        val both = "src/test/java/dev/sample/B9PairTest.java" to testClass("B9PairTest") + second
        walkAttempt(
            dir, listOf(both, walking("src/test/java", "names.stream().noneMatch(name -> name.endsWith(\"Check.java\"))")), buildWith("setForkEvery(1)"),
        ) {
            File(it, both.first).writeText(testClass("B9PairTest"))
            File(it, "src/test/java/dev/sample/BetaCheck.java").writeText("package dev.sample;\n$second")
        }
    }

    // Track: code reading. Boundary: a test asked for a class file as a resource and found it, which loads no
    // class; gone, the class is judged in the JVMs that loaded it.
    @Test
    fun `a deleted test class runs the test that found its class file as a resource from another JVM`(@TempDir dir: File) {
        val gone = "src/test/java/dev/sample/B9GoneTest.java" to testClass("B9GoneTest")
        val finds = source(
            "src/test/java/dev/sample/A5FindsTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertNotNull;
            class A5FindsTest {
                @Test void aB9TestIsThere() { assertNotNull(getClass().getResource("B9Gone" + "Test.class".trim())); }
            }
            """,
        )
        walkAttempt(dir, listOf(gone, finds), buildWith("setForkEvery(1)"), target = "dev.sample.A5FindsTest") { File(it, gone.first).delete() }
    }

    // Track: code reading. Boundary: the module is on the class path as a jar, so its class directory is no
    // output this task knows, and the test walks it by path.
    @Test
    fun `a main class deleted in a module that is a jar here runs the test that walks its classes`(@TempDir dir: File) {
        // Else no test covers the class, and its deletion runs everything.
        val using = "src/test/java/dev/sample/B9GoneTest.java" to
            "package dev.sample;\nclass B9GoneTest { @org.junit.jupiter.api.Test void runs() { new dev.sample.lib.Gone().one(); } }\n"
        val gone = "lib/src/main/java/dev/sample/lib/Gone.java" to "package dev.sample.lib;\npublic class Gone { public int one() { return 1; } }\n"
        walkAttempt(
            dir,
            listOf(
                "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"lib\")\n",
                "lib/build.gradle.kts" to "plugins { `java-library` }\n",
                "lib/src/main/java/dev/sample/lib/Kept.java" to "package dev.sample.lib;\npublic class Kept { public int one() { return 1; } }\n",
                gone, using, walking("lib/build/classes/java/main", "names.contains(\"Gone.class\")"),
            ),
            buildWith("setForkEvery(1)") + "\ndependencies { testImplementation(project(\":lib\")) }\n",
        ) { listOf(gone, using).forEach { (path) -> File(it, path).delete() } }
    }

    // Track: code reading. Boundary: the module is on the class path, but the source set is not, so its new
    // class is no change of this task, and no comparison of classes sees it. The walk starts above the module,
    // whose build directory no class names: a test that names it keeps the module's sources as changes.
    @Test
    fun `a new class in a source set off the class path runs the test that walks from above its module`(@TempDir dir: File) {
        fun kept(directory: String, name: String) =
            "$directory/dev/sample/lib/$name.java" to "package dev.sample.lib;\npublic class $name { public int one() { return 1; } }\n"
        walkAttempt(
            dir,
            listOf(
                "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"parts:lib\")\n",
                "parts/lib/build.gradle.kts" to "plugins { `java-library` }\nval more by sourceSets.creating\ntasks.jar { dependsOn(more.output) }\n",
                kept("parts/lib/src/main/java", "Kept"), kept("parts/lib/src/more/java", "More"),
                walking("parts", "names.stream().noneMatch(name -> name.startsWith(\"Forb\"))"),
            ),
            buildWith("setForkEvery(1)") + "\ndependencies { testImplementation(project(\":parts:lib\")) }\n",
        ) { kept("parts/lib/src/more/java", "Forbidden").let { (path, body) -> File(it, path).writeText(body) } }
    }

    // Track: code reading. Boundary: the build copies the test classes elsewhere, and the test lists the copy.
    @Test
    fun `a new test class runs the test that walks a copy of the test classes`(@TempDir dir: File) {
        walkAttempt(
            dir, listOf(walking("build/checked", "names.stream().noneMatch(name -> name.endsWith(\"Checks.class\"))")),
            buildWith("setForkEvery(1)") +
                "\nval copied by tasks.registering(Sync::class) { from(sourceSets.test.get().output.classesDirs); into(layout.buildDirectory.dir(\"checked\")) }" +
                "\ntasks.test { dependsOn(copied) }\n",
        ) { addExtraChecks(it) }
    }

    // Track: code reading. Boundary: as above, for a jar of the test classes.
    @Test
    fun `a new test class runs the test that lists a jar of the test classes`(@TempDir dir: File) {
        val listsJar = source(
            "src/test/java/dev/sample/A5JarTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            class A5JarTest {
                @Test void everyTestClassIsNamedTest() throws Exception {
                    try (var jar = new java.util.jar.JarFile("build/checked/tests.jar")) {
                        assertTrue(jar.stream().noneMatch(entry -> entry.getName().endsWith("Checks.class")));
                    }
                }
            }
            """,
        )
        walkAttempt(
            dir, listOf(listsJar),
            buildWith("setForkEvery(1)") +
                "\nval packed by tasks.registering(Jar::class) { from(sourceSets.test.get().output.classesDirs); " +
                "destinationDirectory.set(layout.buildDirectory.dir(\"checked\")); archiveFileName.set(\"tests.jar\") }" +
                "\ntasks.test { dependsOn(packed) }\n",
            target = "dev.sample.A5JarTest",
        ) { addExtraChecks(it) }
    }

    /** A test of the class [name] that runs [body], with what it takes to look at files. */
    private fun lister(name: String, body: String) = source(
        "src/test/java/dev/sample/$name.java",
        "package dev.sample;\nimport java.io.*;\nimport java.nio.file.*;\nimport java.util.*;\nimport static org.junit.jupiter.api.Assertions.*;\n" +
            "class $name { @org.junit.jupiter.api.Test void runs() throws Exception { $body } }",
    )

    private val forked = minimalBuild.replace("useJUnitPlatform()", "useJUnitPlatform(); setForkEvery(1)")

    private fun addWrongName(dir: File) = File(dir, "src/test/java/dev/sample/WrongName.java")
        .writeText("package dev.sample;\nclass WrongName { @org.junit.jupiter.api.Test void runs() {} }\n")

    // Track: code reading. Boundary: the listings are recorded where the JDK opens a directory, and the compiler's
    // file manager opens it from inside the JDK for the test that asked.
    @Test
    fun `a new test class runs the test that lists the test classes through the compiler's file manager`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1ListTest", Aim.Row("shares-jvm-moved-classpath-file"),
            listOf(
                other, first, classOrderByName,
                lister(
                    "A1ListTest",
                    "try (var files = javax.tools.ToolProvider.getSystemJavaCompiler().getStandardFileManager(null, null, null)) {" +
                        " files.setLocation(javax.tools.StandardLocation.CLASS_PATH, List.of(new File(\"build/classes/java/test\")));" +
                        " for (var file : files.list(javax.tools.StandardLocation.CLASS_PATH, \"dev.sample\", EnumSet.of(javax.tools.JavaFileObject.Kind.CLASS), true))" +
                        " assertFalse(file.getName().contains(\"Wrong\")); }",
                ),
            ),
            buildScript = forked,
        ) { addWrongName(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a `file:` URL of a directory answers with its listing, and no `File.list` is in the test.
    @Test
    fun `a new test class runs the test that reads the listing its package's URL gives`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1ListTest", Aim.Row("shares-jvm-moved-classpath-file"),
            listOf(
                other, first, classOrderByName,
                lister(
                    "A1ListTest",
                    "for (var place : Collections.list(getClass().getClassLoader().getResources(\"dev/sample\")))" +
                        " try (var in = place.openStream()) { assertFalse(new String(in.readAllBytes()).contains(\"Wrong\")); }",
                ),
            ),
            buildScript = forked,
        ) { addWrongName(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: the class is still on the class path, from another module: only the jar it left answers otherwise.
    @Test
    fun `a class moved to another module runs the test that lists the jar it left`(@TempDir dir: File) {
        fun main(module: String, name: String) = "$module/src/main/java/dev/moved/$name.java" to "package dev.moved;\npublic class $name {}\n"
        val library = "plugins { `java-library` }\n"
        val result = attempt(
            dir, "dev.sample.A1JarTest", Aim.Row("shares-jvm-moved-classpath-file"),
            listOf(
                "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"left\", \"right\")\n",
                "left/build.gradle.kts" to library, "right/build.gradle.kts" to library,
                main("left", "Moved"), main("left", "Stays"), main("right", "Beside"), other, first, classOrderByName,
                lister(
                    "A1JarTest",
                    "String jar = Arrays.stream(System.getProperty(\"java.class.path\").split(File.pathSeparator)).filter(e -> e.endsWith(\"left.jar\")).findFirst().get();" +
                        " try (var zip = new java.util.zip.ZipFile(jar)) { assertEquals(2, zip.stream().filter(e -> e.getName().endsWith(\".class\")).count()); }",
                ),
            ),
            buildScript = forked.replace("dependencies {", "dependencies {\n    implementation(project(\":left\"))\n    implementation(project(\":right\"))"),
        ) { File(it, "left/src/main/java/dev/moved/Moved.java").renameTo(File(it, "right/src/main/java/dev/moved/Moved.java")) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: the class is of a build this one includes, whose build directory is none of a module of this build.
    @Test
    fun `a class of an included build that is deleted runs the test that lists its classes`(@TempDir dir: File) {
        fun main(name: String) = "inner/src/main/java/dev/inner/$name.java" to "package dev.inner;\npublic class $name {}\n"
        val result = attempt(
            dir, "dev.sample.A1ListTest", Aim.Forced("no-coverage-for-changed"),
            listOf(
                "settings.gradle.kts" to "rootProject.name = \"sample\"\nincludeBuild(\"inner\")\n",
                "inner/settings.gradle.kts" to "rootProject.name = \"inner\"\n",
                "inner/build.gradle.kts" to "plugins { `java-library` }\ngroup = \"dev.inner\"\n",
                main("Kept"), main("Gone"), other, first, classOrderByName,
                lister("A1ListTest", "assertEquals(2, new File(\"inner/build/classes/java/main/dev/inner\").list().length);"),
            ),
            buildScript = forked.replace("dependencies {", "dependencies {\n    implementation(\"dev.inner:inner\")"),
        ) { File(it, "inner/src/main/java/dev/inner/Gone.java").delete() }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: no source file of the class is in the change, only a line of what the build generates it from.
    @Test
    fun `a class the build newly generates runs the test that asks for it by a joined name`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1AskTest", Aim.Forced("no-coverage-for-changed-bytes"),
            listOf(
                other, first, classOrderByName, "docs/kinds.md" to "One\n",
                lister("A1AskTest", "assertThrows(ClassNotFoundException.class, () -> Class.forName(String.join(\".\", \"dev\", \"kinds\", \"Two\")));"),
                lister("A2UseTest", "assertNotNull(new dev.kinds.One());"),
            ),
            buildScript = forked + """

                val kinds by tasks.registering {
                    val names = file("docs/kinds.md")
                    val out = layout.buildDirectory.dir("kinds")
                    inputs.file(names)
                    outputs.dir(out)
                    doLast {
                        names.readLines().filter(String::isNotBlank).forEach { name ->
                            out.get().file("dev/kinds/" + name + ".java").asFile.apply { parentFile.mkdirs() }.writeText("package dev.kinds;\npublic class " + name + " {}\n")
                        }
                    }
                }
                sourceSets.main { java.srcDir(kinds) }
            """.trimIndent(),
        ) { File(it, "docs/kinds.md").appendText("Two\n") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }
}
