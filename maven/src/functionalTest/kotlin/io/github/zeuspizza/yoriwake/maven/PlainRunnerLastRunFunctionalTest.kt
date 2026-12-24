package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.report.Json
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `raw/last-run.json` of Surefire executions on its JUnit 4 and TestNG providers. */
class PlainRunnerLastRunFunctionalTest : SelectionFunctionalFixture() {

    enum class Runner(val engine: String, val dependency: String, val imports: String, val skip: String, val rows: String) {
        JUNIT4(
            "junit4", "<groupId>junit</groupId><artifactId>junit</artifactId><version>4.13.2</version>",
            "import org.junit.*; import static org.junit.Assert.assertEquals;", "Assume.assumeTrue(false);",
            """
            @org.junit.runner.RunWith(org.junit.runners.Parameterized.class)
            public class RowsTest {
                @org.junit.runners.Parameterized.Parameters public static Object[] data() { return new Object[] {1, 2}; }
                private final int n;
                public RowsTest(int n) { this.n = n; }
                @Test public void row() { if (n == 1 && Script.on("row")) throw new IllegalStateException("no"); }
            }
            """.trimIndent(),
        ),
        TESTNG(
            "testng", "<groupId>org.testng</groupId><artifactId>testng</artifactId><version>7.10.2</version>",
            "import org.testng.annotations.*; import static org.testng.Assert.assertEquals;", "throw new org.testng.SkipException(\"no\");",
            """
            public class RowsTest {
                @DataProvider public Object[][] data() { return new Object[][] {{1}, {2}}; }
                @Test(dataProvider = "data") public void row(int n) { if (n == 1 && Script.on("row")) throw new IllegalStateException("no"); }
            }
            """.trimIndent(),
        );

        fun id(type: String, method: String? = null) = "[engine:$engine]/[class:acme.$type]" + method?.let { "/[method:$it]" }.orEmpty()
    }

    private fun write(project: File, path: String, text: String) =
        File(project, path).apply { parentFile.mkdirs() }.writeText(text)

    private fun thing(project: File, value: String) =
        write(project, "src/main/java/acme/Thing.java", "package acme;\npublic class Thing {\n    public int one() { return $value; }\n}\n")

    /** One module on [on]; a file under `script/`, outside the checkout, arms what a test does. */
    private fun recorded(dir: File, on: Runner): File = File(dir, "module").also { project ->
        write(
            project, "pom.xml",
            """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion><groupId>acme</groupId><artifactId>module</artifactId><version>1</version>
              <properties><maven.compiler.release>17</maven.compiler.release><project.build.sourceEncoding>UTF-8</project.build.sourceEncoding></properties>
              <dependencies><dependency>${on.dependency}<scope>test</scope></dependency></dependencies>
              <build><plugins>
                <plugin><artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version><configuration><runOrder>alphabetical</runOrder></configuration></plugin>
                <plugin><groupId>org.jacoco</groupId><artifactId>jacoco-maven-plugin</artifactId><version>0.8.13</version>
                  <executions><execution><goals><goal>prepare-agent</goal></goals></execution></executions></plugin>
                <plugin><groupId>io.github.zeuspizza</groupId><artifactId>yoriwake-maven-plugin</artifactId>
                  <version>${'$'}{yoriwake.version}</version><extensions>true</extensions></plugin>
              </plugins></build>
            </project>
            """.trimIndent(),
        )
        write(project, ".gitignore", "target/\n")
        thing(project, "1")
        val scripts = File(dir, "script").apply { mkdirs() }.invariantSeparatorsPath
        write(
            project, "src/test/java/acme/Script.java",
            """
            package acme;
            import java.nio.file.*;
            final class Script {
                private Script() {}
                static boolean on(String name) { return Files.exists(Path.of("$scripts", name)); }
                static boolean once(String name) throws Exception { return Files.deleteIfExists(Path.of("$scripts", name)); }
            }
            """.trimIndent(),
        )
        write(project, "src/test/java/acme/RowsTest.java", "package acme;\n${on.imports}\n${on.rows}\n")
        write(
            project, "src/test/java/acme/ThingTest.java",
            """
            package acme;
            ${on.imports}
            public class ThingTest {
                @BeforeClass public static void setUp() { if (Script.on("setup")) throw new IllegalStateException("password hunter2"); }
                @Test public void reaches() throws Exception {
                    assertEquals(new Thing().one(), 1);
                    if (Script.on("halt")) Runtime.getRuntime().halt(1);
                    if (Script.once("once")) throw new IllegalStateException("password hunter2");
                }
                @Test public void skips() { if (true) { ${on.skip} } }
            }
            """.trimIndent(),
        )
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a module")
        // What the settings would change is said of a plain runner's first recording too.
        FunctionalMaven.run(maven, project, "test").succeeded().output.let { assertTrue("First recording done: " in it, it) }
    }

    private fun arm(dir: File, vararg names: String) {
        File(dir, "script").listFiles()!!.forEach(File::delete)
        names.forEach { File(dir, "script/$it").writeText("") }
    }

    private fun file(project: File) = File(File(project, ".yoriwake/yoriwake").listFiles()!!.single { "maven-surefire-plugin" in it.name }, "raw/last-run.json")

    @Suppress("UNCHECKED_CAST")
    private fun lastRun(project: File) = Json.parse(file(project).readText()) as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.failures() = get("failures") as List<Map<String, Any?>>

    private fun Map<String, Any?>.marks() = failures().associate { it["id"] to it["passedOnRetry"] }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.incomplete() = (get("incomplete") as List<Map<String, Any?>>).map { it["kind"] }

    private val select = arrayOf("-Dyoriwake.select", "-Dyoriwake.base=HEAD")

    @ParameterizedTest(name = "{0}")
    @EnumSource(Runner::class)
    fun `a failing test, a failing set-up and a halted test are linked to the change, and only a sure repeat passes one`(on: Runner, @TempDir dir: File) {
        val project = recorded(dir, on)
        assertEquals(listOf(true, emptyList<Any>()), listOf("complete", "failures").map(lastRun(project)::get), file(project).readText())
        fun fails(vararg arguments: String): Map<String, Any?> {
            val run = FunctionalMaven.run(maven, project, "test", *arguments)
            assertTrue(run.exitCode != 0, run.output)
            return lastRun(project)
        }

        thing(project, "2")
        val changed = fails(*select)
        assertEquals(
            listOf(listOf(on.id("ThingTest", "reaches"), "test", "coverage", null, "SUCCESSFUL", listOf(mapOf("name" to "acme.Thing", "file" to "src/main/java/acme/Thing.java")))),
            changed.failures().map { listOf(it["id"], it["type"], it["link"], it["linkUnjudged"], it["outcomeAtCapture"], it["changedClasses"]) },
        )
        assertEquals(emptyList<Any?>(), changed.incomplete())

        thing(project, "2 - 1")
        arm(dir, "setup")
        val setUp = fails(*select)
        assertEquals(listOf(listOf(on.id("ThingTest"), "container", "coverage")), setUp.failures().map { listOf(it["id"], it["type"], it["link"]) })
        assertEquals(emptyList<Any?>(), setUp.incomplete())
        assertTrue("hunter" !in file(project).readText())

        arm(dir, "halt")
        val halted = fails(*select)
        assertEquals(listOf(on.id("ThingTest", "reaches") to "DID_NOT_FINISH"), halted.failures().map { it["id"] to it["outcome"] })
        assertEquals(listOf("jvm-did-not-finish"), halted.incomplete())

        // Surefire repeats JUnit 4's failures only: TestNG's next row is no repeat of the one before.
        arm(dir, "row", "once")
        val repeated = fails("-Dsurefire.rerunFailingTestsCount=1")
        val row = on.id("RowsTest", if (on == Runner.JUNIT4) "row[0]" else "row")
        assertEquals(mapOf<Any?, Any?>(row to false, on.id("ThingTest", "reaches") to (on == Runner.JUNIT4)), repeated.marks())
        assertEquals(emptyList<Any?>(), repeated.incomplete())
    }
}
