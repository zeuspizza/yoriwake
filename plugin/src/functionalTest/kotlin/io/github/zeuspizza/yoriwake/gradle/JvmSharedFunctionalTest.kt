package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Code a test JVM runs once is credited to the first test that triggers it, and some tests depend
 * on a class without executing it. Either way the dependent test holds no coverage edge to the
 * class, so every test that ran at or after the class was first loaded, or its class file first
 * read, in the same JVM is selected when it changes. Tests that ran before that point are not.
 *
 * Each fixture pins class order by name. Its `*0` test runs first and never touches the changed
 * class, so it must stay skipped: a rule that merely ran everything would select it too.
 */
class JvmSharedFunctionalTest : FunctionalTestSupport() {

    private val orderedBuild = minimalBuild.replace(
        "tasks.test { useJUnitPlatform() }",
        """
        tasks.test {
            useJUnitPlatform()
            systemProperty("junit.jupiter.testclass.order.default", "org.junit.jupiter.api.ClassOrderer\${'$'}ClassName")
        }
        """.trimIndent(),
    )

    private fun main(name: String, body: String) =
        "src/main/java/dev/sample/$name.java" to "package dev.sample;\n$body"

    private fun test(name: String, body: String, imports: String = "") =
        "src/test/java/dev/sample/$name.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.*;
            $imports
            class $name {
                $body
            }
        """.trimIndent()

    private val other = main("Other", "public class Other { public int one() { return 1; } }")

    private fun first(prefix: String) =
        test("${prefix}0UnrelatedTest", "@Test void runsFirst() { assertEquals(1, new Other().one()); }")

    /** Captures [sources], applies [edit] to [edited], runs a selecting build, returns what ran. */
    private fun selectedAfter(
        dir: File,
        edited: String,
        edit: (String) -> String,
        vararg sources: Pair<String, String>,
        buildScript: String = orderedBuild,
        /** Test classes the capture must run; null when an engine reports tests without a class. */
        testCount: Int? = sources.count { it.first.startsWith("src/test/java/") },
        /** Extra arguments for the capturing run only. */
        capture: List<String> = emptyList(),
        /** Applied to the map directory between the capture and the selecting run. */
        editMap: (File) -> Unit = {},
    ): Set<String> {
        build(dir, "build.gradle.kts" to buildScript, other, *sources)
        committed(dir)
        runner(dir, "test", *capture.toTypedArray()).build()
        val all = ranTests(dir)
        testCount?.let { assertEquals(it, all.size, "the capture ran $all") }
        if (capture == isolated) {
            assertEquals(emptyMap(), jvmsHoldingSeveralClasses(dir), "an isolated capture shared a JVM")
            assertEquals(setOf("isolated"), jvmModes(dir).values.toSet())
        }
        editMap(mapDir(dir))

        val file = File(dir, edited)
        val before = file.readText()
        file.writeText(edit(before))
        check(file.readText() != before) { "the edit changed nothing in $edited" }
        File(dir, "build/test-results").deleteRecursively()
        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        return ranTests(dir)
    }

    private fun names(vararg simple: String) = simple.map { "dev.sample.$it" }.toSet()

    @Test
    fun `a change to a static initialiser selects the later test that reads the state it built`(
        @TempDir dir: File,
    ) {
        val ran = staticInitialiser(dir)

        assertEquals(names("A1RatesFirstTest", "A2RatesLaterTest"), ran)
    }

    /** A test that only asks how large Big's class file is, before the one that calls Big; its name is in no string. */
    private val sizeOnly = arrayOf(
        main("Big", "public class Big { public int size() { return 1; } }"),
        first("S"),
        test(
            "S1SizeTest",
            """@Test void isSmall() throws Exception {
                String name = "Bi".concat("g.class");
                assertTrue(java.nio.file.Files.size(java.nio.file.Path.of("build", "classes", "java", "main", "dev", "sample", name)) < 4096);
            }""",
        ),
        test("S2BigTest", "@Test void calls() { assertTrue(new Big().size() > 0); }"),
    )

    @Test
    fun `a test that only asks a class file's size runs when the class changes under attributeReadsStrict alone`(@TempDir dir: File) {
        fun ran(name: String, buildScript: String) = selectedAfter(
            File(dir, name).apply { mkdirs() }, "src/main/java/dev/sample/Big.java", { it.replace("return 1", "return 7") }, *sizeOnly,
            buildScript = buildScript,
        )
        assertEquals(names("S2BigTest"), ran("default", orderedBuild))
        assertEquals(names("S1SizeTest", "S2BigTest"), ran("strict", orderedBuild + "\nyoriwake { attributeReadsStrict = true }\n"))
    }

    @Test
    fun `a map recorded without attributeReadsStrict runs every test once, and one recorded with it narrows`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to orderedBuild, other, *sizeOnly)
        committed(dir)
        runner(dir, "test").build()
        val big = File(dir, "src/main/java/dev/sample/Big.java")
        fun select(answer: Int): String {
            big.writeText(big.readText().replace(Regex("return \\d+"), "return $answer"))
            File(dir, "build/test-results").deleteRecursively()
            return runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pyoriwake.attributeReadsStrict").build().output
        }

        val before = select(7)
        assertEquals("environment-changed", decisionNotes(dir)["refusal-kind"], before)
        assertContains(before, "the map was recorded without attributeReadsStrict")

        big.writeText(big.readText().replace(Regex("return \\d+"), "return 1"))
        runner(dir, "test", "-Pyoriwake.attributeReadsStrict").build()
        val after = select(8)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], after)
        assertEquals(names("S1SizeTest", "S2BigTest"), ranTests(dir), after)
    }

    @Test
    fun `attributeReadsStrict selects as the default does where no test asks after a file`(@TempDir dir: File) {
        val ran = staticInitialiser(dir, buildScript = orderedBuild + "\nyoriwake { attributeReadsStrict = true }\n")

        assertEquals(names("A1RatesFirstTest", "A2RatesLaterTest"), ran)
    }

    private fun staticInitialiser(dir: File, capture: List<String> = emptyList(), buildScript: String = orderedBuild) = selectedAfter(
        dir, "src/main/java/dev/sample/Rates.java", { it.replace("\"eur\", 100", "\"eur\", 101") },
        main(
            "Rates",
            """
            import java.util.HashMap;
            import java.util.Map;
            public class Rates {
                public static final Map<String, Integer> TABLE = build();
                private static Map<String, Integer> build() {
                    Map<String, Integer> m = new HashMap<>();
                    m.put("eur", 100);
                    return m;
                }
                public static int rate(String k) { return TABLE.get(k); }
            }
            """.trimIndent(),
        ),
        first("A"),
        test("A1RatesFirstTest", "@Test void hasEur() { assertTrue(Rates.rate(\"eur\") > 0); }"),
        // Reads the initialised table without running a line of Rates.
        test("A2RatesLaterTest", "@Test void known() { assertTrue(Rates.TABLE.containsKey(\"eur\")); }"),
        capture = capture, buildScript = buildScript,
    )

    @Test
    fun `a change to a factory of a context built once selects every later test that used it`(
        @TempDir dir: File,
    ) {
        val ran = contextBuiltOnce(dir)

        assertEquals(names("B1ContextFirstTest", "B2ContextLaterTest"), ran)
    }

    private fun contextBuiltOnce(dir: File, capture: List<String> = emptyList()) = selectedAfter(
        dir, "src/main/java/dev/sample/AppConfig.java", { it.replace("\"hello\"", "\"hi\"") },
        main(
            "Greeter",
            """
            public class Greeter {
                private final String word;
                public Greeter(String word) { this.word = word; }
                public String greet(String name) { return word + " " + name; }
            }
            """.trimIndent(),
        ),
        main("AppConfig", "public class AppConfig { public Greeter greeter() { return new Greeter(\"hello\"); } }"),
        main(
            "AppContext",
            """
            public final class AppContext {
                private static AppContext cached;
                private final Greeter greeter;
                private AppContext(AppConfig config) { this.greeter = config.greeter(); }
                public static synchronized AppContext get() {
                    if (cached == null) cached = new AppContext(new AppConfig());
                    return cached;
                }
                public Greeter greeter() { return greeter; }
            }
            """.trimIndent(),
        ),
        first("B"),
        test("B1ContextFirstTest", "@Test void loads() { assertNotNull(AppContext.get().greeter()); }"),
        // Uses the bean; the factory that made it ran in the test before.
        test("B2ContextLaterTest", "@Test void greets() { assertNotNull(AppContext.get().greeter().greet(\"ann\")); }"),
        capture = capture,
    )

    @Test
    fun `a test that only introspects a class another test executes is selected when it changes`(
        @TempDir dir: File,
    ) {
        val ran = introspection(dir)

        assertEquals(names("C1PointShapeTest", "C2PointUseTest"), ran)
    }

    private fun introspection(dir: File, capture: List<String> = emptyList()) = selectedAfter(
        dir, "src/main/java/dev/sample/Point.java",
        { it.replace("private final int y;", "private final int y;\n    private int z;") },
        main(
            "Point",
            """
            public class Point {
                private final int x;
                private final int y;
                public Point(int x, int y) { this.x = x; this.y = y; }
                public int sum() { return x + y; }
            }
            """.trimIndent(),
        ),
        first("C"),
        // Runs before anything executes Point, and executes none of it.
        test(
            "C1PointShapeTest",
            "@Test void fields() { assertTrue(Arrays.stream(Point.class.getDeclaredFields()).count() > 0); }",
            imports = "import java.util.Arrays;",
        ),
        test("C2PointUseTest", "@Test void sums() { assertEquals(3, new Point(1, 2).sum()); }"),
        capture = capture,
    )

    @Test
    fun `a test that reads a class file is selected when the class it reads changes`(@TempDir dir: File) {
        val ran = classFileReader(dir)

        assertEquals(names("D1NoDateRuleTest", "D2CodecTest"), ran)
    }

    private fun classFileReader(dir: File, capture: List<String> = emptyList()) = selectedAfter(
        dir, "src/main/java/dev/sample/Codec.java", { it.replace("reverse()", "reverse().append(\"\")") },
        main(
            "Codec",
            "public class Codec { public String encode(String s) { return new StringBuilder(s).reverse().toString(); } }",
        ),
        first("D"),
        // An ArchUnit-style rule over the main classes: parses bytes, loads nothing.
        test(
            "D1NoDateRuleTest",
            """
            @Test void noMainClassUsesJavaUtilDate() throws Exception {
                try (InputStream in = getClass().getClassLoader().getResourceAsStream("dev/sample/Codec.class")) {
                    String bytes = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
                    assertFalse(bytes.contains("java/util/Date"));
                }
            }
            """.trimIndent(),
            imports = "import java.io.InputStream;\nimport java.nio.charset.StandardCharsets;",
        ),
        test("D2CodecTest", "@Test void reverses() { assertEquals(\"cba\", new Codec().encode(\"abc\")); }"),
        capture = capture,
    )

    @Test
    fun `a test that ran before the changed class was first loaded in its JVM stays skipped`(
        @TempDir dir: File,
    ) {
        val ran = firstLoad(dir)

        assertEquals(names("E1AdderTest", "E2LaterTest"), ran)
    }

    private fun firstLoad(
        dir: File,
        capture: List<String> = emptyList(),
        editMap: (File) -> Unit = {},
    ) = selectedAfter(
        dir, "src/main/java/dev/sample/Adder.java", { it.replace("a + b", "b + a") },
        main("Adder", "public class Adder { public int add(int a, int b) { return a + b; } }"),
        first("E"),
        test("E1AdderTest", "@Test void adds() { assertEquals(3, new Adder().add(1, 2)); }"),
        // Never touches Adder, but ran after it was loaded, so it cannot be ruled out.
        test("E2LaterTest", "@Test void later() { assertEquals(1, new Other().one()); }"),
        capture = capture,
        editMap = editMap,
    )

    // A test class nothing else names is instantiated by its engine alone, so loading it at
    // discovery opens no window. Its own first test does, since its code can hand its class to
    // anything after it, and so does a lookup by name, a read or another class's execution. Project
    // code that ran during discovery was handed every test class, so then discovery does.

    private fun unrelated(name: String) = test(name, "@Test void runs() { assertEquals(1, new Other().one()); }")

    private val editTest = { text: String -> text.replace("1, new", "1, 0 + new") }

    @Test
    fun `an edit to a test class nothing else names selects its own tests and the tests after them`(
        @TempDir dir: File,
    ) {
        val ran = selectedAfter(
        dir, "src/test/java/dev/sample/F2EditedTest.java", editTest,
            first("F"), unrelated("F1MiddleTest"), unrelated("F2EditedTest"), unrelated("F3LaterTest"),
        )

        // F1MiddleTest through the window it shares with F2EditedTest, which constructs F2 there.
        assertEquals(names("F1MiddleTest", "F2EditedTest", "F3LaterTest"), ran)
    }

    @Test
    fun `under editedTestClassStrict an edit to a test class nothing else names selects every test of its JVM`(
        @TempDir dir: File,
    ) {
        val ran = selectedAfter(
            dir, "src/test/java/dev/sample/F2EditedTest.java", editTest,
            first("F"), unrelated("F1MiddleTest"), unrelated("F2EditedTest"), unrelated("F3LaterTest"),
            buildScript = orderedBuild + "\nyoriwake { editedTestClassStrict = true }\n",
        )
        runner(dir, "yoriwakeExplainTest", "-Pyoriwake.base=HEAD").build()
        val explained = File(File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory), "explain.json").readText()

        assertEquals(names("F0UnrelatedTest", "F1MiddleTest", "F2EditedTest", "F3LaterTest"), ran)
        assertContains(explained, "\"selected\": 4", message = explained)
    }

    @Test
    fun `a test that reads an edited test class's annotation from shared state runs`(@TempDir dir: File) {
        val level = "src/test/java/dev/sample/Level.java" to """
            package dev.sample;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME) @Target(ElementType.TYPE)
            public @interface Level { int value(); }
        """.trimIndent()
        // Holds classes without naming one, so the edited class stays one nothing else names.
        val seen = "src/test/java/dev/sample/Seen.java" to """
            package dev.sample;
            import java.util.ArrayList;
            import java.util.List;
            public class Seen { public static final List<Class<?>> CLASSES = new ArrayList<>(); }
        """.trimIndent()
        val edited = "src/test/java/dev/sample/Q2EditedTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            @Level(3)
            class Q2EditedTest { @Test void registers() { Seen.CLASSES.add(getClass()); } }
        """.trimIndent()
        val ran = selectedAfter(
            dir, edited.first, { it.replace("@Level(3)", "@Level(4)") },
            level, seen, first("Q"), unrelated("Q1MiddleTest"), edited,
            // Reads the level without asserting its value, so the selecting build passes either way.
            test(
                "Q3AuditTest",
                """@Test void levels() {
                    assertFalse(Seen.CLASSES.isEmpty());
                    for (Class<?> c : Seen.CLASSES) assertTrue(c.getAnnotation(Level.class).value() > 0);
                }""",
            ),
            testCount = 4,
        )

        // Q1MiddleTest through the window it shares with Q2EditedTest, as F1MiddleTest above.
        assertEquals(names("Q1MiddleTest", "Q2EditedTest", "Q3AuditTest"), ran)
    }

    @Test
    fun `a test that depends on what a class orderer read from an edited test class at discovery runs`(
        @TempDir dir: File,
    ) {
        // Project code the engine hands every test class during discovery, with no lookup by name.
        val orderer = "src/test/java/dev/sample/CountingOrderer.java" to """
            package dev.sample;
            import java.lang.reflect.Method;
            import java.util.Comparator;
            import org.junit.jupiter.api.ClassDescriptor;
            import org.junit.jupiter.api.ClassOrderer;
            import org.junit.jupiter.api.ClassOrdererContext;
            public class CountingOrderer implements ClassOrderer {
                public static int declared;
                @Override public void orderClasses(ClassOrdererContext context) {
                    context.getClassDescriptors().sort(Comparator.comparing(d -> d.getTestClass().getName()));
                    int count = 0;
                    for (ClassDescriptor descriptor : context.getClassDescriptors()) {
                        for (Method method : descriptor.getTestClass().getDeclaredMethods()) {
                            if (!method.isSynthetic()) count++;
                        }
                    }
                    declared = count;
                }
            }
        """.trimIndent()
        val ran = selectedAfter(
            dir, "src/test/java/dev/sample/R2EditedTest.java",
            { it.replace("@Test void runs()", "int unused() { return 0; }\n    @Test void runs()") },
            orderer,
            // Runs before the edited class and the window beside it, so only what discovery did can
            // date it. Reads the count without asserting it, so the selecting build passes either way.
            test("R0TargetTest", "@Test void counts() { assertTrue(CountingOrderer.declared > 0); }"),
            unrelated("R1MiddleTest"), unrelated("R2EditedTest"), unrelated("R3LaterTest"),
            buildScript = orderedBuild.replace(
                Regex("\"org\\.junit\\.jupiter\\.api\\.ClassOrderer[^\"]*\""),
                "\"dev.sample.CountingOrderer\"",
            ),
            testCount = 4,
        )

        assertEquals(names("R0TargetTest", "R1MiddleTest", "R2EditedTest", "R3LaterTest"), ran)
    }

    @Test
    fun `a test class production code names is not exempt, so its edit selects every test in its JVM`(
        @TempDir dir: File,
    ) {
        val ran = selectedAfter(
        dir, "src/test/java/dev/sample/H2EditedTest.java", editTest,
            main(
                "Registry",
                """public class Registry { public static String find() throws Exception {
                    return Class.forName("dev.sample.H2EditedTest").getSimpleName(); } }""",
            ),
            first("H"),
            test("H1RegistryTest", "@Test void finds() throws Exception { assertEquals(\"H2EditedTest\", Registry.find()); }"),
            unrelated("H2EditedTest"), unrelated("H3LaterTest"),
        )

        assertEquals(names("H0UnrelatedTest", "H1RegistryTest", "H2EditedTest", "H3LaterTest"), ran)
    }

    @Test
    fun `a test class looked up by a name built at runtime is dated at that lookup`(@TempDir dir: File) {
        val ran = selectedAfter(
        dir, "src/test/java/dev/sample/I3EditedTest.java", editTest,
            first("I"),
            // No compiled class holds the name, so only the lookup hook can see this.
            test(
                "I1LookupTest",
                """@Test void counts() throws Exception {
                    String name = new StringBuilder("tseTdetidE3I.elpmas.ved").reverse().toString();
                    assertTrue(Class.forName(name).getDeclaredMethods().length > 0);
                }""",
            ),
            unrelated("I2MiddleTest"), unrelated("I3EditedTest"), unrelated("I4LaterTest"),
        )

        assertEquals(names("I1LookupTest", "I2MiddleTest", "I3EditedTest", "I4LaterTest"), ran)
    }

    @Test
    fun `a default-package test class whose name starts with L is dated at its lookup`(@TempDir dir: File) {
        val login = "src/test/java/LoginTest.java" to """
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.*;
            class LoginTest {
                @Test void runs() { assertEquals(1, new dev.sample.Other().one()); }
            }
        """.trimIndent()
        val ran = selectedAfter(
            dir, "src/test/java/LoginTest.java", editTest,
            // A main class in the default package widens the instrumentation scope to every class,
            // which is what puts a default-package test class in the map at all.
            "src/main/java/Legacy.java" to "public class Legacy { public int two() { return 2; } }",
            // Sorts before every dev.sample class, so it runs first; N1 looks it up afterwards.
            login,
            first("N"),
            test(
                "N1LookupTest",
                """@Test void finds() throws Exception {
                    String name = new StringBuilder("tseTnigoL").reverse().toString();
                    assertTrue(Class.forName(name).getDeclaredMethods().length > 0);
                }""",
            ),
            unrelated("N2LaterTest"),
        )

        assertTrue(ran.containsAll(setOf("LoginTest") + names("N1LookupTest", "N2LaterTest")), "$ran")
    }

    @Test
    fun `a JVM that also runs an engine not known to own its classes dates test classes as any class`(
        @TempDir dir: File,
    ) {
        val engine = test(
            "J9FixtureEngine",
            "",
            imports = "import org.junit.platform.engine.*;\nimport org.junit.platform.engine.support.descriptor.*;",
        ).let { (path, _) ->
            path to """
                package dev.sample;
                import org.junit.platform.engine.*;
                import org.junit.platform.engine.support.descriptor.*;
                /** An engine that builds its test from nothing it was asked about. */
                public class J9FixtureEngine implements TestEngine {
                    public String getId() { return "fixture-engine"; }
                    public TestDescriptor discover(EngineDiscoveryRequest request, UniqueId id) {
                        EngineDescriptor engine = new EngineDescriptor(id, "fixture");
                        engine.addChild(new AbstractTestDescriptor(id.append("test", "one"), "one") {
                            public Type getType() { return Type.TEST; }
                        });
                        return engine;
                    }
                    public void execute(ExecutionRequest request) {
                        TestDescriptor root = request.getRootTestDescriptor();
                        EngineExecutionListener listener = request.getEngineExecutionListener();
                        listener.executionStarted(root);
                        for (TestDescriptor child : root.getChildren()) {
                            listener.executionStarted(child);
                            new Other().one();
                            listener.executionFinished(child, TestExecutionResult.successful());
                        }
                        listener.executionFinished(root, TestExecutionResult.successful());
                    }
                }
            """.trimIndent()
        }
        val ran = selectedAfter(
        dir, "src/test/java/dev/sample/J2EditedTest.java", editTest,
            first("J"), unrelated("J1MiddleTest"), unrelated("J2EditedTest"), unrelated("J3LaterTest"),
            engine,
            "src/test/resources/META-INF/services/org.junit.platform.engine.TestEngine" to "dev.sample.J9FixtureEngine\n",
            buildScript = orderedBuild.replace(
                "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")",
                "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")\n    testImplementation(\"org.junit.platform:junit-platform-engine\")",
            ),
            testCount = null,
        )

        // J0UnrelatedTest ran before anything touched J2EditedTest: only the fallback selects it.
        assertTrue(ran.containsAll(names("J0UnrelatedTest", "J1MiddleTest", "J2EditedTest", "J3LaterTest")), "$ran")
    }

    // Channels the agent cannot follow into, or used to miss: each fixture's dependent test reaches
    // the changed class only through that channel, and a later test executes the class, so the map
    // knows it and a change narrows. The `*0` test before the channel is used must stay skipped.

    @Test
    fun `a test that starts a child process selects every later test in its JVM`(@TempDir dir: File) {
        val ran = selectedAfter(
            dir, "src/main/java/dev/sample/Tool.java", { it.replace("\"tool\"", "\"tool!\"") },
            main("Tool", "public class Tool { public static void main(String[] a) { System.out.print(\"tool\"); } }"),
            first("K"),
            // Runs Tool in a JVM of its own, which no agent observes.
            test(
                "K1ChildJvmTest",
                """
                @Test void runsTheTool() throws Exception {
                    String java = ProcessHandle.current().info().command().orElseThrow();
                    String main = new StringBuilder("looT.elpmas.ved").reverse().toString();
                    Process child = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), main).start();
                    String out = new String(child.getInputStream().readAllBytes());
                    assertEquals(0, child.waitFor());
                    assertTrue(out.startsWith("tool"), out);
                }
                """.trimIndent(),
            ),
            test("K2ToolTest", "@Test void runs() { Tool.main(new String[0]); }"),
            test("K3LaterTest", "@Test void later() { assertEquals(1, new Other().one()); }"),
        )

        assertEquals(names("K1ChildJvmTest", "K2ToolTest", "K3LaterTest"), ran)
    }

    @Test
    fun `a child JVM that alone runs the changed class, started in a class's setup, runs every test`(@TempDir dir: File) {
        build(
            dir, "build.gradle.kts" to orderedBuild, other,
            main("Tool", "public class Tool { public static void main(String[] a) { System.out.print(\"tool\"); } }"),
            first("B"),
            // Runs Tool only in a JVM of its own, from the class's setup: no test JVM loads Tool.
            test(
                "B1ChildJvmTest",
                """
                static String out;
                @BeforeAll static void runsTheTool() throws Exception {
                    String java = ProcessHandle.current().info().command().orElseThrow();
                    String main = new StringBuilder("looT.elpmas.ved").reverse().toString();
                    Process child = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), main).start();
                    out = new String(child.getInputStream().readAllBytes());
                    assertEquals(0, child.waitFor());
                }
                @Test void toolRan() { assertTrue(out.startsWith("tool"), out); }
                """.trimIndent(),
                imports = "import org.junit.jupiter.api.BeforeAll;",
            ),
            test("B2LaterTest", "@Test void later() { assertEquals(1, new Other().one()); }"),
        )
        committed(dir)
        runner(dir, "test").build()
        val tool = File(dir, "src/main/java/dev/sample/Tool.java")
        tool.writeText(tool.readText().replace("\"tool\"", "\"tool!\""))
        File(dir, "build/test-results").deleteRecursively()

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        // A JVM with a child in it cannot vouch for what it never loaded, so the class is unknown.
        assertEquals("no-coverage-for-changed", decisionNotes(dir)[AgentContract.FULL_RUN_KIND_NOTE], output)
        assertEquals(names("B0UnrelatedTest", "B1ChildJvmTest", "B2LaterTest"), ranTests(dir))
    }

    @Test
    fun `a test that mocks inline does not select every later test in its JVM`(@TempDir dir: File) {
        val ran = selectedAfter(
            dir, "src/main/java/dev/sample/Tool.java", { it.replace("\"tool\"", "\"tool!\"") },
            main("Tool", "public class Tool { public static String name() { return \"tool\"; } }"),
            main("Greeter", "public final class Greeter { public String greet() { return \"hi\"; } }"),
            first("M"),
            // Mockito's inline mock maker starts Byte Buddy's attacher in a child JVM, as the JDK
            // does not let a JVM attach to itself by default.
            test(
                "M1MockingTest",
                """
                @Test void mocksAFinalClass() {
                    Greeter greeter = org.mockito.Mockito.mock(Greeter.class);
                    org.mockito.Mockito.when(greeter.greet()).thenReturn("mocked");
                    assertEquals("mocked", greeter.greet());
                }
                """.trimIndent(),
            ),
            // Runs before Tool is loaded, so only the child could make it share the change.
            test("M2LaterTest", "@Test void later() { assertEquals(1, new Other().one()); }"),
            test("M3ToolTest", "@Test void runs() { assertNotNull(Tool.name()); }"),
            buildScript = orderedBuild.replace(
                "testRuntimeOnly(", "testImplementation(\"org.mockito:mockito-core:5.23.0\")\n    testRuntimeOnly(",
            ),
        )

        assertEquals(names("M3ToolTest"), ran)
    }

    @Test
    fun `a test that mocks inline inside a sandbox that defines Mockito with no code source does not select every later test`(
        @TempDir dir: File,
    ) {
        val ran = selectedAfter(
            dir, "src/main/java/dev/sample/Tool.java", { it.replace("\"tool\"", "\"tool!\"") },
            main("Tool", "public class Tool { public static String name() { return \"tool\"; } }"),
            main("Greeter", "public final class Greeter { public String greet() { return \"hi\"; } }"),
            first("S"),
            // Robolectric's sandbox defines the classes it takes over from bytes it reads itself, with
            // no code source, so Byte Buddy cannot find its own jar and starts its attacher from copies.
            test(
                "S1SandboxedMockingTest",
                """
                static final class Sandbox extends java.net.URLClassLoader {
                    Sandbox() throws Exception {
                        super(urls(), Sandbox.class.getClassLoader());
                    }

                    static java.net.URL[] urls() throws Exception {
                        java.util.List<java.net.URL> urls = new java.util.ArrayList<>();
                        for (String entry : System.getProperty("java.class.path").split(java.io.File.pathSeparator)) {
                            urls.add(new java.io.File(entry).toURI().toURL());
                        }
                        return urls.toArray(new java.net.URL[0]);
                    }

                    @Override
                    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                        synchronized (getClassLoadingLock(name)) {
                            Class<?> loaded = findLoadedClass(name);
                            if (loaded != null) {
                                return loaded;
                            }
                            if (!name.startsWith("org.mockito.") && !name.startsWith("net.bytebuddy.")
                                    && !name.startsWith("org.objenesis.")) {
                                return super.loadClass(name, resolve);
                            }
                            try (java.io.InputStream in = getResourceAsStream(name.replace('.', '/') + ".class")) {
                                if (in == null) {
                                    // Mockito's dispatcher, which it adds to the boot class path.
                                    return super.loadClass(name, resolve);
                                }
                                byte[] bytes = in.readAllBytes();
                                return defineClass(name, bytes, 0, bytes.length);
                            } catch (java.io.IOException e) {
                                throw new ClassNotFoundException(name, e);
                            }
                        }
                    }
                }

                @Test void mocksAFinalClassInTheSandbox() throws Exception {
                    Class<?> mockito = new Sandbox().loadClass("org.mockito.Mockito");
                    assertNull(mockito.getProtectionDomain().getCodeSource().getLocation());
                    Greeter greeter = (Greeter) mockito.getMethod("mock", Class.class).invoke(null, Greeter.class);
                    assertNull(greeter.greet());
                }
                """.trimIndent(),
            ),
            // Runs before Tool is loaded, so only the child could make it share the change.
            test("S2LaterTest", "@Test void later() { assertEquals(1, new Other().one()); }"),
            test("S3ToolTest", "@Test void runs() { assertNotNull(Tool.name()); }"),
            buildScript = orderedBuild.replace(
                "testRuntimeOnly(", "testImplementation(\"org.mockito:mockito-core:5.23.0\")\n    testRuntimeOnly(",
            ),
        )

        assertEquals(names("S3ToolTest"), ran)
    }

    @Test
    fun `a class loader that defines its own copy of a test class dates that class`(@TempDir dir: File) {
        val ran = selectedAfter(
            dir, "src/test/java/dev/sample/L3EditedTest.java", editTest,
            first("L"),
            // Child-first for one name built at runtime: the copy is defined by the JDK's own
            // URLClassLoader code, which reads the class file under a defineClass frame.
            test(
                "L1CopyLoaderTest",
                """
                @Test void copies() throws Exception {
                    String name = new StringBuilder("tseTdetidE3L.elpmas.ved").reverse().toString();
                    URL here = getClass().getProtectionDomain().getCodeSource().getLocation();
                    try (URLClassLoader copy = new URLClassLoader(new URL[] {here}, getClass().getClassLoader()) {
                        @Override public Class<?> loadClass(String n) throws ClassNotFoundException {
                            return n.equals(name) ? findClass(n) : super.loadClass(n);
                        }
                    }) {
                        Class<?> k = copy.loadClass(name);
                        assertNotSame(getClass().getClassLoader(), k.getClassLoader());
                        assertTrue(k.getDeclaredMethods().length > 0);
                    }
                }
                """.trimIndent(),
                imports = "import java.net.URL;\nimport java.net.URLClassLoader;",
            ),
            unrelated("L2MiddleTest"), unrelated("L3EditedTest"), unrelated("L4LaterTest"),
        )

        assertEquals(names("L1CopyLoaderTest", "L2MiddleTest", "L3EditedTest", "L4LaterTest"), ran)
    }

    @Test
    fun `a hidden copy of a class defined through Method invoke dates that class`(@TempDir dir: File) {
        val ran = hiddenCopy(
            dir, "W",
            """
            Method define = MethodHandles.Lookup.class.getMethod(
                    "defineHiddenClass", byte[].class, boolean.class, MethodHandles.Lookup.ClassOption[].class);
            MethodHandles.Lookup hidden = (MethodHandles.Lookup) define.invoke(
                    MethodHandles.lookup(), bytes, true, new MethodHandles.Lookup.ClassOption[0]);
            """.trimIndent(),
        )

        assertEquals(names("W1HiddenCopyTest", "W2CodecTest"), ran)
    }

    @Test
    fun `a hidden copy of a class defined through a method handle dates that class`(@TempDir dir: File) {
        val ran = hiddenCopy(
            dir, "X",
            """
            MethodHandle define = MethodHandles.lookup().findVirtual(MethodHandles.Lookup.class, "defineHiddenClass",
                    MethodType.methodType(MethodHandles.Lookup.class, byte[].class, boolean.class,
                            MethodHandles.Lookup.ClassOption[].class));
            MethodHandles.Lookup hidden = (MethodHandles.Lookup) define.invoke(
                    MethodHandles.lookup(), bytes, true, new MethodHandles.Lookup.ClassOption[0]);
            """.trimIndent(),
        )

        assertEquals(names("X1HiddenCopyTest", "X2CodecTest"), ran)
    }

    @Test
    fun `the foreign-function API reached through a method reference JDK code calls selects every later test in its JVM`(
        @TempDir dir: File,
    ) {
        // The test JVM is Java 21, where the foreign-function API is a preview. The method
        // reference's own class is hidden, so the class that wrote it, not the stream, is the caller.
        val previewBuild = orderedBuild.replace("useJUnitPlatform()", "useJUnitPlatform()\n    jvmArgs(\"--enable-preview\")") +
            "\ntasks.withType<JavaCompile>().configureEach { options.compilerArgs.add(\"--enable-preview\"); options.release = 21 }\n" +
            "java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }\n"
        val ran = selectedAfter(
            dir, "src/main/java/dev/sample/Tool.java", { it.replace("\"tool\"", "\"tool!\"") },
            main("Tool", "public class Tool { public static String name() { return \"tool\"; } }"),
            first("Y"),
            test(
                "Y1NativeTest",
                """
                @Test void links() {
                    Supplier<Linker> linker = Linker::nativeLinker;
                    assertNotNull(Stream.generate(linker).limit(1).findFirst().get());
                }
                """.trimIndent(),
                imports = "import java.lang.foreign.Linker;\nimport java.util.function.Supplier;\nimport java.util.stream.Stream;",
            ),
            test("Y2ToolTest", "@Test void runs() { assertTrue(Tool.name().startsWith(\"tool\")); }"),
            test("Y3LaterTest", "@Test void later() { assertEquals(1, new Other().one()); }"),
            buildScript = previewBuild,
        )

        assertEquals(names("Y1NativeTest", "Y2ToolTest", "Y3LaterTest"), ran)
    }

    /**
     * A test that defines a hidden copy of Codec with [define], which leaves the copy's lookup in
     * `hidden`, then runs it; then a test that runs Codec itself. The build copies Codec's class
     * file to a name that is not a class file, so reading the bytes dates nothing and only the
     * definition can: a copy runs Codec's code, and coverage records none of it.
     */
    private fun hiddenCopy(dir: File, prefix: String, define: String) = selectedAfter(
        dir, "src/main/java/dev/sample/Codec.java", { it.replace("reverse()", "reverse().append(\"\")") },
        main(
            "Codec",
            "public class Codec { public String encode(String s) { return new StringBuilder(s).reverse().toString(); } }",
        ),
        first(prefix),
        test(
            "${prefix}1HiddenCopyTest",
            """
            @Test void copiesCodec() throws Throwable {
                byte[] bytes = Files.readAllBytes(Paths.get(System.getProperty("codec.copy")));
            """.trimIndent() + "\n" + define.prependIndent("    ") + "\n" + """
                Class<?> copy = hidden.lookupClass();
                assertEquals("cba", copy.getMethod("encode", String.class).invoke(copy.getConstructor().newInstance(), "abc"));
            }
            """.trimIndent(),
            imports = listOf(
                "java.lang.invoke.MethodHandle", "java.lang.invoke.MethodHandles", "java.lang.invoke.MethodType",
                "java.lang.reflect.Method", "java.nio.file.Files", "java.nio.file.Paths",
            ).joinToString("\n") { "import $it;" },
        ),
        test("${prefix}2CodecTest", "@Test void reverses() { assertEquals(\"cba\", new Codec().encode(\"abc\")); }"),
        buildScript = copiedCodecBuild,
    )

    private val copiedCodecBuild = orderedBuild + "\n" + """
        val copyCodec = tasks.register<Copy>("copyCodec") {
            dependsOn(tasks.compileJava)
            from(layout.buildDirectory.file("classes/java/main/dev/sample/Codec.class"))
            rename { "Codec.bytes" }
            into(layout.buildDirectory.dir("copies"))
        }
        tasks.test {
            dependsOn(copyCodec)
            systemProperty("codec.copy", layout.buildDirectory.file("copies/Codec.bytes").get().asFile.absolutePath)
        }
    """.trimIndent()

    @Test
    fun `a test that reads a class file through the file-system provider is selected when it changes`(
        @TempDir dir: File,
    ) {
        val ran = selectedAfter(
            dir, "src/main/java/dev/sample/Codec.java", { it.replace("reverse()", "reverse().append(\"\")") },
            main(
                "Codec",
                "public class Codec { public String encode(String s) { return new StringBuilder(s).reverse().toString(); } }",
            ),
            first("M"),
            // The provider's own channel, which no method of Files is on the way to.
            test(
                "M1ProviderReadTest",
                """
                @Test void noMainClassUsesJavaUtilDate() throws Exception {
                    Path file = Paths.get(getClass().getClassLoader().getResource("dev/sample/Codec.class").toURI());
                    try (SeekableByteChannel channel = FileSystems.getDefault().provider()
                            .newByteChannel(file, EnumSet.of(StandardOpenOption.READ))) {
                        ByteBuffer bytes = ByteBuffer.allocate((int) channel.size());
                        while (bytes.hasRemaining() && channel.read(bytes) >= 0) { }
                        assertFalse(new String(bytes.array(), StandardCharsets.ISO_8859_1).contains("java/util/Date"));
                    }
                }
                """.trimIndent(),
                imports = listOf(
                    "java.nio.ByteBuffer", "java.nio.channels.SeekableByteChannel", "java.nio.charset.StandardCharsets",
                    "java.nio.file.FileSystems", "java.nio.file.Path", "java.nio.file.Paths",
                    "java.nio.file.StandardOpenOption", "java.util.EnumSet",
                ).joinToString("\n") { "import $it;" },
            ),
            test("M2CodecTest", "@Test void reverses() { assertEquals(\"cba\", new Codec().encode(\"abc\")); }"),
        )

        assertEquals(names("M1ProviderReadTest", "M2CodecTest"), ran)
    }

    @Test
    fun `a test that reads a class out of a zip with its own zip code is selected when the class changes`(
        @TempDir dir: File,
    ) {
        val ran = zipReader(
            dir, "Z",
            """
            val classesZip = tasks.register<Zip>("classesZip") {
                from(sourceSets.main.get().output.classesDirs)
                archiveFileName.set("classes.zip")
                destinationDirectory.set(layout.buildDirectory.dir("dist"))
            }
            """.trimIndent(),
            "classesZip", "classes.zip", nested = false,
        )

        assertEquals(names("Z1ZipScanTest", "Z2CodecTest"), ran)
    }

    @Test
    fun `a test that reads a class out of a jar nested in an archive with no extension is selected when it changes`(
        @TempDir dir: File,
    ) {
        val ran = zipReader(
            dir, "O",
            """
            val classesJar = tasks.register<Zip>("classesJar") {
                from(sourceSets.main.get().output.classesDirs)
                archiveFileName.set("classes.jar")
                destinationDirectory.set(layout.buildDirectory.dir("inner"))
            }
            val bundle = tasks.register<Zip>("bundle") {
                from(classesJar) { into("lib") }
                archiveFileName.set("bundle")
                destinationDirectory.set(layout.buildDirectory.dir("dist"))
            }
            """.trimIndent(),
            "bundle", "bundle", nested = true,
        )

        assertEquals(names("O1ZipScanTest", "O2CodecTest"), ran)
    }

    // A container image the test builds from the project's jar (Testcontainers' ImageFromDockerfile):
    // the test reads the jar and hands its bytes to a socket, as to a Docker daemon. No test JVM
    // loads Greeter; the read of the archive counts as a read of each class file in it, under
    // whatever directory the layout puts it.

    @Test
    fun `a test that hands the project's jar to a socket is selected when a class in it changes`(@TempDir dir: File) {
        val ran = jarHandedOver(
            dir, "J",
            """
            tasks.test {
                dependsOn(tasks.jar)
                systemProperty("app.jar", tasks.jar.get().archiveFile.get().asFile.absolutePath)
            }
            """.trimIndent(),
        )

        assertEquals(names("J1ImageTest", "J2LaterTest"), ran)
    }

    @Test
    fun `a test that hands a Spring Boot layout jar to a socket is selected when a class in it changes`(
        @TempDir dir: File,
    ) {
        val ran = jarHandedOver(
            dir, "Q",
            """
            val bootLayoutJar = tasks.register<Jar>("bootLayoutJar") {
                from(sourceSets.main.get().output) { into("BOOT-INF/classes") }
                archiveFileName.set("app-boot.jar")
                destinationDirectory.set(layout.buildDirectory.dir("boot"))
            }
            tasks.test {
                dependsOn(bootLayoutJar)
                systemProperty("app.jar", layout.buildDirectory.file("boot/app-boot.jar").get().asFile.absolutePath)
            }
            """.trimIndent(),
        )

        assertEquals(names("Q1ImageTest", "Q2LaterTest"), ran)
    }

    private fun jarHandedOver(dir: File, prefix: String, tasksScript: String): Set<String> = selectedAfter(
        dir, "src/main/java/dev/sample/Greeter.java", { it.replace("\"hello\"", "\"hello!\"") },
        main("Greeter", "public class Greeter { public static String greet() { return \"hello\"; } }"),
        first(prefix),
        test(
            "${prefix}1ImageTest",
            """
            @Test void handsTheJarOver() throws Exception {
                byte[] jar = Files.readAllBytes(Paths.get(System.getProperty("app.jar")));
                try (ServerSocket daemon = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                    long[] received = new long[1];
                    Thread sink = new Thread(() -> {
                        try (Socket s = daemon.accept()) { received[0] = s.getInputStream().readAllBytes().length; }
                        catch (IOException e) { throw new UncheckedIOException(e); }
                    });
                    sink.start();
                    try (Socket s = new Socket(InetAddress.getLoopbackAddress(), daemon.getLocalPort())) {
                        s.getOutputStream().write(jar);
                    }
                    sink.join();
                    assertEquals(jar.length, received[0]);
                }
            }
            """.trimIndent(),
            imports = listOf(
                "java.io.IOException", "java.io.UncheckedIOException", "java.net.InetAddress", "java.net.ServerSocket",
                "java.net.Socket", "java.nio.file.Files", "java.nio.file.Paths",
            ).joinToString("\n") { "import $it;" },
        ),
        test("${prefix}2LaterTest", "@Test void later() { assertEquals(1, new Other().one()); }"),
        buildScript = orderedBuild + "\n" + tasksScript,
    )

    /**
     * A test that reads Codec's class file out of the archive [task] builds as `dist/[archive]`, with
     * `ZipInputStream` over the file and, when [nested], over a jar inside it; then a test that runs
     * Codec. Neither opens the archive through the JDK's `ZipFile`, whose entry reads are hooked.
     */
    private fun zipReader(
        dir: File,
        prefix: String,
        tasksScript: String,
        task: String,
        archive: String,
        nested: Boolean,
    ): Set<String> {
        val find = if (nested) {
            """
            if (entry.getName().endsWith(".jar")) {
                ZipInputStream inner = new ZipInputStream(zip);
                for (ZipEntry e; (e = inner.getNextEntry()) != null; ) {
                    if (e.getName().equals("dev/sample/Codec.class")) codec = new String(inner.readAllBytes(), StandardCharsets.ISO_8859_1);
                }
            }
            """.trimIndent()
        } else {
            """
            if (entry.getName().equals("dev/sample/Codec.class")) codec = new String(zip.readAllBytes(), StandardCharsets.ISO_8859_1);
            """.trimIndent()
        }
        return selectedAfter(
            dir, "src/main/java/dev/sample/Codec.java", { it.replace("reverse()", "reverse().append(\"\")") },
            main(
                "Codec",
                "public class Codec { public String encode(String s) { return new StringBuilder(s).reverse().toString(); } }",
            ),
            first(prefix),
            test(
                "${prefix}1ZipScanTest",
                """
                @Test void noMainClassUsesJavaUtilDate() throws Exception {
                    String codec = null;
                    try (ZipInputStream zip = new ZipInputStream(new FileInputStream(System.getProperty("classes.archive")))) {
                        for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                            $find
                        }
                    }
                    assertNotNull(codec);
                    assertFalse(codec.contains("java/util/Date"));
                }
                """.trimIndent(),
                imports = listOf(
                    "java.io.FileInputStream", "java.nio.charset.StandardCharsets", "java.util.zip.ZipEntry",
                    "java.util.zip.ZipInputStream",
                ).joinToString("\n") { "import $it;" },
            ),
            test("${prefix}2CodecTest", "@Test void reverses() { assertEquals(\"cba\", new Codec().encode(\"abc\")); }"),
            buildScript = orderedBuild + "\n" + tasksScript + "\n" + """
                tasks.test {
                    dependsOn($task)
                    systemProperty("classes.archive", layout.buildDirectory.file("dist/$archive").get().asFile.absolutePath)
                }
            """.trimIndent(),
        )
    }

    /**
     * A test that asks [loader] to load a native library file named [file], then a test that runs
     * Tool, then one that does not. The file is a copy of a library every JDK ships, so the load
     * succeeds with no compiler; with [present] false it does not exist, and the attempt fails.
     */
    private fun nativeLoad(
        dir: File,
        prefix: String,
        loader: String,
        file: String,
        present: Boolean = true,
        buildScript: String = orderedBuild,
    ): Set<String> {
        val pkg = loader.substringBeforeLast('.')
        val simple = loader.substringAfterLast('.')
        return selectedAfter(
            dir, "src/main/java/dev/sample/Tool.java", { it.replace("\"tool\"", "\"tool!\"") },
            main("Tool", "public class Tool { public static String name() { return \"tool\"; } }"),
            "src/test/java/${pkg.replace('.', '/')}/$simple.java" to """
                package $pkg;
                public final class $simple {
                    public static boolean load(java.io.File file) {
                        try { System.load(file.getAbsolutePath()); return true; }
                        catch (UnsatisfiedLinkError absent) { return false; }
                    }
                }
            """.trimIndent(),
            first(prefix),
            test(
                "${prefix}1NativeTest",
                if (present) {
                    """@Test void loads() throws Exception {
                        java.io.File home = new java.io.File(System.getProperty("java.home"));
                        String mapped = System.mapLibraryName("prefs");
                        java.io.File source = new java.io.File(home, "lib/" + mapped);
                        if (!source.isFile()) source = new java.io.File(home, "bin/" + mapped);
                        java.io.File file = new java.io.File(
                            java.nio.file.Files.createTempDirectory("native").toFile(), "$file");
                        java.nio.file.Files.copy(source.toPath(), file.toPath());
                        assertTrue($loader.load(file));
                    }"""
                } else {
                    """@Test void tries() {
                        assertFalse($loader.load(new java.io.File(System.getProperty("java.io.tmpdir"), "$file")));
                    }"""
                },
            ),
            test("${prefix}2ToolTest", "@Test void runs() { assertTrue(Tool.name().startsWith(\"tool\")); }"),
            test("${prefix}3LaterTest", "@Test void later() { assertEquals(1, new Other().one()); }"),
            buildScript = buildScript,
            // The loader is not a test class.
            testCount = 4,
        )
    }

    @Test
    fun `a test that loads a native library not on the reviewed list selects every later test in its JVM`(
        @TempDir dir: File,
    ) {
        val ran = nativeLoad(dir, "P", "com.acme.nativecodec.Loader", "libacmecodec.so")

        assertEquals(names("P1NativeTest", "P2ToolTest", "P3LaterTest"), ran)
    }

    @Test
    fun `an attempt to load a native library that finds no file is not a load`(@TempDir dir: File) {
        val ran = nativeLoad(dir, "N", "com.acme.nativecodec.Loader", "libabsentcodec.so", present = false)

        assertEquals(names("N2ToolTest", "N3LaterTest"), ran)
    }

    @Test
    fun `a reviewed native library loaded by its own class narrows as before`(@TempDir dir: File) {
        val ran = nativeLoad(
            dir, "Q", "org.xerial.snappy.SnappyLoader",
            "snappy-1.1.10.8-2f9b1c3a-5d4e-4f60-9a7b-0c1d2e3f4a5b-libsnappyjava.so",
        )

        assertEquals(names("Q2ToolTest", "Q3LaterTest"), ran)
    }

    @Test
    fun `under nativeReviewedStrict a reviewed native library selects every later test in its JVM`(@TempDir dir: File) {
        val ran = nativeLoad(
            dir, "Q", "org.xerial.snappy.SnappyLoader",
            "snappy-1.1.10.8-2f9b1c3a-5d4e-4f60-9a7b-0c1d2e3f4a5b-libsnappyjava.so",
            buildScript = orderedBuild + "\nyoriwake { nativeReviewedStrict = true }\n",
        )

        assertEquals(names("Q1NativeTest", "Q2ToolTest", "Q3LaterTest"), ran)
    }

    /**
     * A test that finds a test class through the JDK's own table of loaded classes, by reflection, which no
     * hook sees; `java.lang` is open to it. Discovery loads every test class, so nothing else dates it.
     */
    private fun nativeLookup(dir: File, extra: String) = selectedAfter(
        dir, "src/test/java/dev/sample/V3TargetTest.java", { it.replace("int limit = 1", "int limit = 7") },
        first("V"),
        test(
            "V1InternalsTest",
            """@Test void reaches() throws Exception {
                java.lang.reflect.Method own = ClassLoader.class.getDeclaredMethod("findLoadedClass0", String.class);
                own.setAccessible(true);
                Object found = own.invoke(getClass().getClassLoader(), "dev.sample.V3Target".concat("Test"));
                assertTrue(((Class<?>) found).getDeclaredMethods().length > 0);
            }""",
        ),
        // The test before an edited class runs too, for what the class does as it is set up.
        test("V2BetweenTest", "@Test void passes() { assertTrue(1 > 0); }"),
        test("V3TargetTest", "@Test void passes() { int limit = 1; assertTrue(limit > 0); }"),
        buildScript = orderedBuild.replace("useJUnitPlatform()", "useJUnitPlatform()\n            jvmArgs(\"--add-opens=java.base/java.lang=ALL-UNNAMED\")") + extra,
    )

    @Test
    fun `a test class reached through the JDK's own lookup by reflection runs its test under jdkInternalsStrict alone, and the doctor offers it`(@TempDir dir: File) {
        val usual = File(dir, "default").apply { mkdirs() }
        assertEquals(names("V2BetweenTest", "V3TargetTest"), nativeLookup(usual, ""))
        val offered = runner(usual, "yoriwakeDoctor").build().output
        assertContains(offered, "jdkInternalsStrict = true")
        assertContains(offered, "java.lang.ClassLoader.findLoadedClass0 (in dev.sample.V1InternalsTest, or before it)")

        assertEquals(names("V1InternalsTest", "V2BetweenTest", "V3TargetTest"), nativeLookup(File(dir, "strict").apply { mkdirs() }, "\nyoriwake { jdkInternalsStrict = true }\n"))
    }

    @Test
    fun `code generators widen nothing under jdkInternalsStrict`(@TempDir dir: File) {
        val generators = orderedBuild
            .replace("useJUnitPlatform()", "useJUnitPlatform()\n            jvmArgs(\"--add-opens=java.base/java.lang=ALL-UNNAMED\")")
            .replace(
                "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")",
                "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")\n" +
                    "    testImplementation(\"org.mockito:mockito-core:5.23.0\")\n    testImplementation(\"org.apache.groovy:groovy:4.0.33\")",
            )
        val ran = selectedAfter(
            dir, "src/main/java/dev/sample/Other.java", { it.replace("return 1", "return 3") },
            main("Greeter", "public class Greeter { public String hi() { return \"hi\"; } }"),
            test(
                "G1GeneratorsTest",
                """@Test void generate() throws Exception {
                    Greeter mocked = org.mockito.Mockito.mock(Greeter.class);
                    org.mockito.Mockito.when(mocked.hi()).thenReturn("m");
                    assertEquals("m", mocked.hi());
                    var injected = new net.bytebuddy.ByteBuddy().subclass(Greeter.class).make().load(getClass().getClassLoader(),
                        net.bytebuddy.dynamic.loading.ClassLoadingStrategy.Default.INJECTION).getLoaded();
                    assertEquals("hi", ((Greeter) injected.getDeclaredConstructor().newInstance()).hi());
                    assertEquals(3, new groovy.lang.GroovyShell().evaluate("class A { def x = 2; def y() { x + 1 } }; new A().y()"));
                }""",
            ),
            test("G2LaterTest", "@Test void passes() { assertEquals(\"hi\", new Greeter().hi()); }"),
            test("G3OtherTest", "@Test void one() { assertTrue(new Other().one() > 0); }"),
            buildScript = generators + "\nyoriwake { jdkInternalsStrict = true }\n",
        )

        assertEquals(names("G3OtherTest"), ran)
    }

    @Test
    fun `Netty's macOS DNS resolver and Amazon Corretto Crypto Provider narrow as reviewed libraries`(@TempDir dir: File) {
        val dns = nativeLoad(
            File(dir, "dns").apply { mkdirs() }, "D", "io.netty.util.internal.NativeLibraryUtil",
            "libnetty_resolver_dns_native_macos_aarch_644281.dylib",
        )
        val accp = nativeLoad(File(dir, "accp").apply { mkdirs() }, "C", "com.amazon.corretto.crypto.provider.Loader", "libamazonCorrettoCryptoProvider.dylib")

        assertEquals(names("D2ToolTest", "D3LaterTest"), dns)
        assertEquals(names("C2ToolTest", "C3LaterTest"), accp)
    }

    /** The build with Netty's io_uring classes at [version] on the test classpath, nothing they depend on. */
    private fun withIoUringClasses(version: String) = orderedBuild.replace(
        "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")",
        "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")\n" +
            "    testImplementation(\"io.netty:netty-transport-classes-io_uring:$version\") { isTransitive = false }",
    )

    @Test
    fun `Netty's own io_uring transport at a reviewed version narrows, with its submission writer guarded`(
        @TempDir dir: File,
    ) {
        val ran = nativeLoad(
            dir, "U", "io.netty.util.internal.NativeLibraryUtil", "libnetty_transport_native_io_uring42_x86_64.so",
            buildScript = withIoUringClasses("4.2.19.Final"),
        )

        assertEquals(names("U2ToolTest", "U3LaterTest"), ran)
    }

    @Test
    fun `Netty's own io_uring transport at a version nobody reviewed selects every later test`(@TempDir dir: File) {
        val ran = nativeLoad(
            dir, "V", "io.netty.util.internal.NativeLibraryUtil", "libnetty_transport_native_io_uring42_x86_64.so",
            buildScript = withIoUringClasses("4.2.17.Final"),
        )

        assertEquals(names("V1NativeTest", "V2ToolTest", "V3LaterTest"), ran)
    }

    /**
     * The real SQLite driver at [version]: a test opens an in-memory database through [connect], then
     * a test that runs Tool, then one that does not. The driver's own library is copied out of its
     * jar and named by `org.sqlite.lib.path` first, so the driver loads it from there: without that
     * it finds its folder by asking `uname`, a child process that runs every later test on Linux.
     * Returns what ran, and why the capture's first `all` line says every class was touched.
     */
    private fun sqlite(dir: File, prefix: String, connect: String, version: String = "3.53.4.0"): Pair<Set<String>, String?> {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"), "only the Linux and macOS builds were reviewed")
        var why: String? = null
        val ran = selectedAfter(
            dir, "src/main/java/dev/sample/Tool.java", { it.replace("\"tool\"", "\"tool!\"") },
            main("Tool", "public class Tool { public static String name() { return \"tool\"; } }"),
            "src/test/java/dev/sample/SqliteLibrary.java" to """
                package dev.sample;
                import java.io.InputStream;
                import java.nio.file.*;
                final class SqliteLibrary {
                    static void useOwnCopy() throws Exception {
                        String os = System.getProperty("os.name").startsWith("Mac") ? "Mac" : "Linux";
                        String arch = System.getProperty("os.arch").matches("aarch64|arm64") ? "aarch64" : "x86_64";
                        String file = System.mapLibraryName("sqlitejdbc");
                        Path folder = Files.createTempDirectory("sqlite");
                        try (InputStream in = org.sqlite.SQLiteJDBCLoader.class
                                .getResourceAsStream("/org/sqlite/native/" + os + "/" + arch + "/" + file)) {
                            Files.copy(in, folder.resolve(file));
                        }
                        System.setProperty("org.sqlite.lib.path", folder.toString());
                    }
                }
            """.trimIndent(),
            first(prefix),
            test(
                "${prefix}1SqliteTest",
                """@Test void queries() throws Exception {
                    SqliteLibrary.useOwnCopy();
                    try (java.sql.Connection connection = $connect) {
                        assertTrue(connection.createStatement().execute("select 1"));
                    }
                }""",
            ),
            test("${prefix}2ToolTest", "@Test void runs() { assertTrue(Tool.name().startsWith(\"tool\")); }"),
            test("${prefix}3LaterTest", "@Test void later() { assertEquals(1, new Other().one()); }"),
            buildScript = orderedBuild.replace(
                "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")",
                "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")\n" +
                    "    testImplementation(\"org.xerial:sqlite-jdbc:$version\")",
            ),
            // The library copier is not a test class.
            testCount = 4,
            editMap = { map ->
                why = CoverageDecoder.recordsDir(map).walk().filter { it.name == AgentContract.TOUCHES_FILE }
                    .flatMap { it.readLines().asSequence() }
                    .map { it.split("\t") }
                    .firstOrNull { AgentContract.TOUCH_ALL in it }
                    ?.last()
            },
        )
        return ran to why
    }

    private val sqliteMemory = "java.sql.DriverManager.getConnection(\"jdbc:sqlite::memory:\")"
    private val sqliteExtensions = "SQLite extension loading was enabled on a connection"

    @Test
    fun `a test that uses SQLite without extensions narrows as on any reviewed library`(@TempDir dir: File) {
        val (ran, why) = sqlite(dir, "S", sqliteMemory)

        assertEquals(names("S2ToolTest", "S3LaterTest"), ran, "every class touched because: $why")
    }

    @Test
    fun `a SQLite connection that enables extension loading selects every later test in its JVM`(@TempDir dir: File) {
        val connections = listOf(
            "java.sql.DriverManager.getConnection(\"jdbc:sqlite::memory:?enable_load_extension=true\")",
            "((java.util.concurrent.Callable<java.sql.Connection>) () -> { org.sqlite.SQLiteConfig config = " +
                "new org.sqlite.SQLiteConfig(); config.enableLoadExtension(true); " +
                "return config.createConnection(\"jdbc:sqlite::memory:\"); }).call()",
            // Straight to the native, by reflection, past every setting.
            "((java.util.concurrent.Callable<java.sql.Connection>) () -> { java.sql.Connection c = $sqliteMemory; " +
                "Object db = ((org.sqlite.SQLiteConnection) c).getDatabase(); " +
                "db.getClass().getMethod(\"enable_load_extension\", boolean.class).invoke(db, true); return c; }).call()",
        )
        for ((i, connect) in connections.withIndex()) {
            val (ran, why) = sqlite(File(dir, "$i").apply { mkdirs() }, "S", connect)

            assertEquals(names("S1SqliteTest", "S2ToolTest", "S3LaterTest"), ran, connect)
            assertEquals(sqliteExtensions, why, connect)
        }
    }

    @Test
    fun `SQLite at a version nobody reviewed selects every later test in its JVM`(@TempDir dir: File) {
        val (ran, why) = sqlite(dir, "S", sqliteMemory, version = "3.53.2.1")

        assertEquals(names("S1SqliteTest", "S2ToolTest", "S3LaterTest"), ran)
        assertEquals("a reviewed native library was loaded without its condition: " + System.mapLibraryName("sqlitejdbc") +
            ", since its version 3.53.2.1 is not one reviewed", why)
    }

    /**
     * Gradle's real native-platform and file-events libraries: a test initialises both and then runs
     * [use], then a test that runs Tool, then one that does not. Returns what ran, and why the
     * capture's first `all` line says every class was touched.
     */
    private fun nativePlatform(dir: File, use: String): Pair<Set<String>, String?> {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"), "only the Linux and macOS builds were reviewed")
        var why: String? = null
        val ran = selectedAfter(
            dir, "src/main/java/dev/sample/Tool.java", { it.replace("\"tool\"", "\"tool!\"") },
            main("Tool", "public class Tool { public static String name() { return \"tool\"; } }"),
            first("G"),
            test(
                "G1NativeTest",
                """@Test void initialises() throws Exception {
                    java.io.File extract = java.nio.file.Files.createTempDirectory("native").toFile();
                    net.rubygrapefruit.platform.Native platform = net.rubygrapefruit.platform.Native.init(extract);
                    org.gradle.fileevents.FileEvents.init(extract);
                    java.io.File here = new java.io.File(".").getCanonicalFile();
                    assertTrue(platform.get(net.rubygrapefruit.platform.file.PosixFiles.class).stat(here).getType()
                        == net.rubygrapefruit.platform.file.FileInfo.Type.Directory);
                    $use
                }""",
            ),
            test("G2ToolTest", "@Test void runs() { assertTrue(Tool.name().startsWith(\"tool\")); }"),
            test("G3LaterTest", "@Test void later() { assertEquals(1, new Other().one()); }"),
            buildScript = orderedBuild.replace(
                "repositories { mavenCentral() }",
                "repositories {\n    mavenCentral()\n" +
                    "    maven(\"https://repo.gradle.org/gradle/libs-releases\") {\n" +
                    "        content { includeGroup(\"net.rubygrapefruit\"); includeGroup(\"org.gradle.fileevents\") }\n" +
                    "    }\n}",
            ).replace(
                "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")",
                "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")\n" +
                    "    testImplementation(\"net.rubygrapefruit:native-platform:0.22-milestone-30\")\n" +
                    "    testImplementation(\"org.gradle.fileevents:gradle-fileevents:0.2.8\")",
            ),
            editMap = { map ->
                why = CoverageDecoder.recordsDir(map).walk().filter { it.name == AgentContract.TOUCHES_FILE }
                    .flatMap { it.readLines().asSequence() }
                    .map { it.split("\t") }
                    .firstOrNull { AgentContract.TOUCH_ALL in it }
                    ?.last()
            },
        )
        return ran to why
    }

    @Test
    fun `a test that uses Gradle's native-platform and file events narrows as on any reviewed library`(
        @TempDir dir: File,
    ) {
        val (ran, why) = nativePlatform(dir, "")

        assertEquals(names("G2ToolTest", "G3LaterTest"), ran, "every class touched because: $why")
    }

    @Test
    fun `a link native-platform makes or a working directory it changes selects every later test in its JVM`(
        @TempDir dir: File,
    ) {
        val uses = mapOf(
            "native-platform created a symbolic link" to
                "platform.get(net.rubygrapefruit.platform.file.PosixFiles.class).symlink(" +
                "new java.io.File(extract, \"link\"), \"build.gradle.kts\");",
            "native-platform changed the working directory" to
                "platform.get(net.rubygrapefruit.platform.Process.class).setWorkingDirectory(here);",
        )
        for ((i, use) in uses.entries.withIndex()) {
            val (ran, why) = nativePlatform(File(dir, "$i").apply { mkdirs() }, use.value)

            assertEquals(names("G1NativeTest", "G2ToolTest", "G3LaterTest"), ran, use.value)
            assertEquals(use.key, why, use.value)
        }
    }

    /**
     * The real netty-tcnative BoringSSL build at [version], every platform's jar on the classpath:
     * a test opens a client SslContext on the OpenSSL provider, which loads it, then a test that
     * runs Tool, then one that does not.
     */
    private fun tcnative(dir: File, prefix: String, version: String): Set<String> {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"), "only the Linux and macOS builds were reviewed")
        return selectedAfter(
            dir, "src/main/java/dev/sample/Tool.java", { it.replace("\"tool\"", "\"tool!\"") },
            main("Tool", "public class Tool { public static String name() { return \"tool\"; } }"),
            first(prefix),
            test(
                "${prefix}1TlsTest",
                """@Test void opens() throws Exception {
                    io.netty.handler.ssl.SslContextBuilder.forClient()
                        .sslProvider(io.netty.handler.ssl.SslProvider.OPENSSL).build();
                    assertTrue(io.netty.handler.ssl.OpenSsl.isAvailable());
                }""",
            ),
            test("${prefix}2ToolTest", "@Test void runs() { assertTrue(Tool.name().startsWith(\"tool\")); }"),
            test("${prefix}3LaterTest", "@Test void later() { assertEquals(1, new Other().one()); }"),
            buildScript = orderedBuild.replace(
                "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")",
                "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")\n" +
                    "    testImplementation(\"io.netty:netty-handler:4.2.19.Final\")\n" +
                    "    testRuntimeOnly(\"io.netty:netty-tcnative-boringssl-static:$version\")\n" +
                    // The platform's jar, which holds the library: Gradle does not read the profiles
                    // that would add it.
                    "    testRuntimeOnly(\"io.netty:netty-tcnative-boringssl-static:$version:\" + " +
                    "(if (System.getProperty(\"os.name\").startsWith(\"Mac\")) \"osx\" else \"linux\") + \"-\" + " +
                    "(if (System.getProperty(\"os.arch\") in setOf(\"aarch64\", \"arm64\")) \"aarch_64\" else \"x86_64\"))",
            ),
        )
    }

    @Test
    fun `netty-tcnative's BoringSSL build at the reviewed version, told by its bytes, narrows`(@TempDir dir: File) {
        assertEquals(names("T2ToolTest", "T3LaterTest"), tcnative(dir, "T", "2.0.84.Final"))
    }

    @Test
    fun `netty-tcnative's BoringSSL build at a version nobody reviewed selects every later test`(@TempDir dir: File) {
        assertEquals(names("W1TlsTest", "W2ToolTest", "W3LaterTest"), tcnative(dir, "W", "2.0.83.Final"))
    }

    @Test
    fun `a native library a JDK module on the platform loader loads narrows as before`(@TempDir dir: File) {
        val ran = selectedAfter(
            dir, "src/main/java/dev/sample/Tool.java", { it.replace("\"tool\"", "\"tool!\"") },
            main("Tool", "public class Tool { public static String name() { return \"tool\"; } }"),
            first("R"),
            // jdk.security.auth is defined by the platform loader, and its class loads libjaas.
            test(
                "R1JdkLibraryTest",
                """@Test void loadsJaas() throws Exception {
                    String name = System.getProperty("os.name").startsWith("Windows")
                        ? "com.sun.security.auth.module.NTSystem" : "com.sun.security.auth.module.UnixSystem";
                    Class<?> system = Class.forName(name);
                    assertSame(ClassLoader.getPlatformClassLoader(), system.getClassLoader());
                    assertNotNull(system.getConstructor().newInstance());
                }""",
            ),
            test("R2ToolTest", "@Test void runs() { assertTrue(Tool.name().startsWith(\"tool\")); }"),
            test("R3LaterTest", "@Test void later() { assertEquals(1, new Other().one()); }"),
        )

        assertEquals(names("R2ToolTest", "R3LaterTest"), ran)
    }

    // Fallbacks for an edit to a test class: something that can reach any class by name dates every
    // test class from that point. `F` above is the same fixture with neither.

    private fun editedTestClassWith(dir: File, prefix: String, buildScript: String, vararg extra: Pair<String, String>) =
        selectedAfter(
            dir, "src/test/java/dev/sample/${prefix}3EditedTest.java", editTest,
            first(prefix), *extra, unrelated("${prefix}2MiddleTest"), unrelated("${prefix}3EditedTest"),
            unrelated("${prefix}4LaterTest"),
            buildScript = buildScript,
        )

    /** A JDK debugger agent, the one native agent every JDK ships. */
    private val jdwpOptions = "transport=dt_socket,server=y,suspend=n,address=127.0.0.1:0"

    @Test
    fun `a native agent given with -agentlib dates every test class from the start`(@TempDir dir: File) {
        val ran = editedTestClassWith(
            dir, "S",
            orderedBuild.replace("useJUnitPlatform()", "useJUnitPlatform()\n    jvmArgs(\"-agentlib:jdwp=$jdwpOptions\")"),
            unrelated("S1FirstTest"),
        )

        assertEquals(names("S0UnrelatedTest", "S1FirstTest", "S2MiddleTest", "S3EditedTest", "S4LaterTest"), ran)
    }

    @Test
    fun `a native agent given with -agentpath dates every test class from the start`(@TempDir dir: File) {
        val ran = editedTestClassWith(
            dir, "T",
            orderedBuild.replace(
                "useJUnitPlatform()",
                """useJUnitPlatform()
                val jdwp = listOf("lib", "bin").map { File(System.getProperty("java.home"), it + "/" + System.mapLibraryName("jdwp")) }
                    .first { it.isFile }
                jvmArgs("-agentpath:" + jdwp.absolutePath + "=$jdwpOptions")""",
            ),
            unrelated("T1FirstTest"),
        )

        assertEquals(names("T0UnrelatedTest", "T1FirstTest", "T2MiddleTest", "T3EditedTest", "T4LaterTest"), ran)
    }

    @Test
    fun `a native agent's options are written to no file of the map directory`(@TempDir dir: File) {
        build(
            dir,
            "build.gradle.kts" to
                orderedBuild.replace("useJUnitPlatform()", "useJUnitPlatform()\n    jvmArgs(\"-agentlib:jdwp=$jdwpOptions\")"),
            other, unrelated("V1FirstTest"),
        )
        committed(dir)
        runner(dir, "test").build()

        val written = File(dir, ".gradle/yoriwake").walkTopDown().filter(File::isFile)
            .associateWith { it.readText(Charsets.ISO_8859_1) }
        assertTrue(written.values.any { "-agentlib:jdwp" in it }, "no file names the agent, so this looked in the wrong place: ${written.keys}")
        assertEquals(emptyList(), written.filterValues { "dt_socket" in it }.keys.map { it.relativeTo(dir).path })
    }

    @Test
    fun `a test that asks for every loaded class dates every test class from that point`(@TempDir dir: File) {
        // A Java agent of the build's own hands its Instrumentation to the tests.
        val probe = "src/probe/java/probe/Probe.java" to """
            package probe;
            public final class Probe {
                public static volatile java.lang.instrument.Instrumentation INSTRUMENTATION;
                public static void premain(String args, java.lang.instrument.Instrumentation inst) { INSTRUMENTATION = inst; }
            }
        """.trimIndent()
        val ran = editedTestClassWith(
            dir, "U",
            orderedBuild.replace(
                "tasks.test {",
                """
                val probe by sourceSets.creating
                val probeJar by tasks.registering(Jar::class) {
                    from(probe.output)
                    archiveFileName.set("probe-agent.jar")
                    manifest { attributes("Premain-Class" to "probe.Probe") }
                }
                tasks.test {
                    dependsOn(probeJar)
                    val jar = probeJar.flatMap { it.archiveFile }
                    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-javaagent:" + jar.get().asFile.absolutePath) })
                """.trimIndent(),
            ),
            probe,
            test(
                "U1AllClassesTest",
                """@Test void scans() throws Exception {
                    Object inst = ClassLoader.getSystemClassLoader().loadClass("probe.Probe").getField("INSTRUMENTATION").get(null);
                    assertTrue(((java.lang.instrument.Instrumentation) inst).getAllLoadedClasses().length > 0);
                }""",
            ),
        )

        assertEquals(names("U1AllClassesTest", "U2MiddleTest", "U3EditedTest", "U4LaterTest"), ran)
    }

    @Test
    fun `a child JVM started with Runtime exec that reads a class file selects every later test in its JVM`(
        @TempDir dir: File,
    ) {
        val ran = selectedAfter(
            dir, "src/main/java/dev/sample/Codec.java", { it.replace("reverse()", "reverse().append(\"\")") },
            main(
                "Codec",
                "public class Codec { public String encode(String s) { return new StringBuilder(s).reverse().toString(); } }",
            ),
            // Run only in the child: reads Codec's class file and prints its size.
            "src/test/java/dev/sample/ClassFileSize.java" to """
                package dev.sample;
                public final class ClassFileSize {
                    public static void main(String[] a) throws Exception {
                        try (java.io.InputStream in = ClassFileSize.class.getClassLoader().getResourceAsStream(a[0])) {
                            System.out.print(in.readAllBytes().length);
                        }
                    }
                }
            """.trimIndent(),
            first("V"),
            test(
                "V1ChildReadsTest",
                """
                @Test void sizesTheClassFile() throws Exception {
                    String java = ProcessHandle.current().info().command().orElseThrow();
                    String main = new StringBuilder("eziSeliFssalC.elpmas.ved").reverse().toString();
                    Process child = Runtime.getRuntime().exec(new String[] {
                        java, "-cp", System.getProperty("java.class.path"), main, "dev/sample/Codec.class"});
                    String out = new String(child.getInputStream().readAllBytes());
                    assertEquals(0, child.waitFor());
                    assertTrue(Integer.parseInt(out) > 0, out);
                }
                """.trimIndent(),
            ),
            test("V2CodecTest", "@Test void reverses() { assertEquals(\"cba\", new Codec().encode(\"abc\")); }"),
            test("V3LaterTest", "@Test void later() { assertEquals(1, new Other().one()); }"),
            // The child's main class is not a test class.
            testCount = 4,
        )

        assertEquals(names("V1ChildReadsTest", "V2CodecTest", "V3LaterTest"), ran)
    }

    // Recorded with -Pyoriwake.isolatedCapture, each test class runs in a JVM of its own, so every
    // static initialiser, cached context and class read it depends on it triggers itself. The same
    // rule then stays inside one class, and the selecting run still shares one JVM.

    private val isolated = listOf("-Pyoriwake.isolatedCapture")

    private fun mapDir(dir: File) = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)

    /** The JVMs of the map's positions that ran tests of more than one class, with those classes. */
    private fun jvmsHoldingSeveralClasses(dir: File): Map<String, Set<String>> =
        File(mapDir(dir), "positions.tsv").readLines().filter(String::isNotBlank)
            .map { it.split("\t") }
            .groupBy({ it[0] }, { Regex("""\[class:([^\]]+)]""").find(it[2])?.groupValues?.get(1) ?: it[2] })
            .mapValues { it.value.toSet() }
            .filterValues { it.size > 1 }

    /** Each JVM of the map's positions, by the mode `jvm-mode.tsv` records for it. */
    private fun jvmModes(dir: File): Map<String, String> {
        val file = File(mapDir(dir), "jvm-mode.tsv")
        if (!file.isFile) return emptyMap()
        return file.readLines().filter(String::isNotBlank).map { it.split("\t") }.associate { it[0] to it[1] }
    }

    @Test
    fun `an isolated map still selects the later test that reads what a static initialiser built`(
        @TempDir dir: File,
    ) {
        assertEquals(names("A1RatesFirstTest", "A2RatesLaterTest"), staticInitialiser(dir, isolated))
    }

    @Test
    fun `an isolated map still selects every test that used a context built once`(@TempDir dir: File) {
        assertEquals(names("B1ContextFirstTest", "B2ContextLaterTest"), contextBuiltOnce(dir, isolated))
    }

    @Test
    fun `an isolated map still selects a test that only introspects the changed class`(@TempDir dir: File) {
        assertEquals(names("C1PointShapeTest", "C2PointUseTest"), introspection(dir, isolated))
    }

    @Test
    fun `an isolated map still selects a test that reads the changed class file`(@TempDir dir: File) {
        assertEquals(names("D1NoDateRuleTest", "D2CodecTest"), classFileReader(dir, isolated))
    }

    @Test
    fun `with an isolated map a change reached from one test class selects it and not the classes after it`(
        @TempDir dir: File,
    ) {
        assertEquals(names("E1AdderTest"), firstLoad(dir, isolated))
    }

    @Test
    fun `an isolated map narrows an interface that the teardown of a class with only a disabled test loads`(@TempDir dir: File) {
        val ran = selectedAfter(
            dir, "src/main/java/dev/sample/Port.java", { it.replace("send(int n);", "send(int n); int sendTwice(int n);") },
            main("Port", "public interface Port { int send(int n); }"),
            first("T"),
            test("T1PortTest", "@Test void isAnInterface() { assertTrue(Port.class.isInterface()); }"),
            // Its teardown runs though its test does not, after the last test of its JVM.
            test(
                "T2DisabledTest",
                """
                @AfterAll static void stop() { assertTrue(Port.class.isInterface()); }
                @Test @Disabled void off() { }
                """.trimIndent(),
                imports = "import org.junit.jupiter.api.AfterAll;\nimport org.junit.jupiter.api.Disabled;",
            ),
            capture = isolated,
        )

        // The disabled test is not known to pass, so its class runs, teardown and all.
        assertEquals(names("T1PortTest", "T2DisabledTest"), ran)
    }

    @Test
    fun `a shared capture labels its JVM shared and a map with no label selects as a shared one`(
        @TempDir dir: File,
    ) {
        val ran = firstLoad(dir) { mapDir ->
            val modes = File(mapDir, "jvm-mode.tsv")
            assertEquals(setOf("shared"), jvmModes(dir).values.toSet(), "a shared capture is not labelled shared")
            assertTrue(modes.delete())
        }

        assertEquals(names("E1AdderTest", "E2LaterTest"), ran)
    }

    @Test
    fun `a shared JVM labelled isolated still selects every test after the first touch`(@TempDir dir: File) {
        // The label is a report, never a licence: what narrows is which classes shared a JVM.
        val ran = firstLoad(dir) { mapDir ->
            val modes = File(mapDir, "jvm-mode.tsv")
            modes.writeText(modes.readText().replace("\tshared", "\tisolated"))
        }

        assertEquals(names("E1AdderTest", "E2LaterTest"), ran)
    }

    /** One test that calls Rates, and sixty after it, in two classes of the same JVM, that never do. */
    private val sixtyAfter = arrayOf(
        main("Rates", "public class Rates { public int rate() { return 1; } }"),
        test("L0RatesTest", "@Test void rates() { assertTrue(new Rates().rate() > 0); }"),
        *listOf("L1ManyTest", "L2ManyTest").map { name ->
            test(name, (1..30).joinToString("\n") { "@Test void t$it() { assertEquals(1, 1); }" })
        }.toTypedArray(),
    )

    private fun advice(output: String) = output.lines().filter { "were not seen to use the code you changed" in it }

    /** Changes Rates and commits, then runs [tasks] against the commit before. */
    private fun afterChange(dir: File, answer: Int, vararg tasks: String): String {
        val rates = File(dir, "src/main/java/dev/sample/Rates.java")
        rates.writeText(rates.readText().replace(Regex("return \\d+"), "return $answer"))
        commit(dir, "rates $answer")
        return runner(dir, *tasks, "-Pyoriwake.base=HEAD~1").build().output
    }

    @Test
    fun `most tests running for their shared JVM is said once, until the map is recorded with the setting`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to orderedBuild, *sixtyAfter)
        committed(dir)
        runner(dir, "test").build()

        val selected = afterChange(dir, 2, "test", "-Pyoriwake.select")
        assertContains(selected, "[yoriwake] :test of 61 tests discovered: reaches-change=1 shares-jvm-with-change=60")
        assertEquals(1, advice(selected).size, selected)
        assertContains(advice(selected).single(), "[yoriwake] :test: 60 of the 61 tests that ran were")
        assertContains(advice(selected).single(), "add -Pyoriwake.isolatedCaptureBudget=2x to the test run that records")

        // A second build of the same configuration says it again; the setting on a selecting run changes nothing.
        val again = runner(dir, "test", "--rerun", "-Pyoriwake.select", "-Pyoriwake.base=HEAD~1").build().output
        assertEquals(1, advice(again).size, again)
        val flagged = runner(dir, "test", "--rerun", "-Pyoriwake.select", "-Pyoriwake.base=HEAD~1", "-Pyoriwake.isolatedCaptureBudget=2x")
            .build().output
        assertEquals(1, advice(flagged).size, flagged)

        val explained = runner(dir, "yoriwakeExplainTest", "-Pyoriwake.base=HEAD~1").build().output
        assertContains(advice(explained).single(), "[yoriwake] :test: 60 of the 61 tests that would run were")

        val optimistic = runner(dir, "test", "--rerun", "-Pyoriwake.select", "-Pyoriwake.mode=optimistic", "-Pyoriwake.base=HEAD~1").build().output
        assertContains(optimistic, "optimistic mode: 60 tests the safe rule runs were left out")
        assertEquals(emptyList(), advice(optimistic), optimistic)

        val queried = runner(dir, "yoriwakeQuery", "-Pyoriwake.base=HEAD~1").build().output
        assertEquals(emptyList(), advice(queried), queried)

        val observed = runner(dir, "test", "--rerun", "-Pyoriwake.observe", "-Pyoriwake.base=HEAD~1").build().output
        // It runs every test itself, and says why a selecting run would too.
        assertContains(advice(observed).single(), "[yoriwake] :test: 60 of the 61 tests that would run were")

        runner(dir, "test", "--rerun", "-Pyoriwake.isolatedCaptureBudget=100x").build()
        val narrowed = afterChange(dir, 3, "test", "-Pyoriwake.select")
        assertEquals("narrowed", decisionNotes(dir)["outcome"], narrowed)
        assertEquals(emptyList(), advice(narrowed), narrowed)
    }

    @Test
    fun `two modules whose tests share a JVM with the change say it once in a build`(@TempDir dir: File) {
        val modules = listOf("one", "two")
        val sources = arrayOf("build.gradle.kts" to orderedBuild, *sixtyAfter)
        build(dir, *modules.flatMap { module -> sources.map { (path, text) -> "$module/$path" to text } }.toTypedArray())
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"sample\"\ninclude(${modules.joinToString { "\"$it\"" }})\n")
        committed(dir)
        runner(dir, "test", "--parallel").build()
        modules.forEach { module ->
            File(dir, "$module/src/main/java/dev/sample/Rates.java").let { it.writeText(it.readText().replace("return 1", "return 2")) }
        }

        val selected = runner(dir, "test", "--parallel", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output
        assertEquals(2, selected.lines().count { "shares-jvm-with-change=60" in it }, selected)
        assertEquals(1, advice(selected).size, selected)

        val explained = runner(dir, "yoriwakeExplainTest", "--parallel", "-Pyoriwake.base=HEAD").build().output
        assertEquals(1, advice(explained).size, explained)
    }
}
