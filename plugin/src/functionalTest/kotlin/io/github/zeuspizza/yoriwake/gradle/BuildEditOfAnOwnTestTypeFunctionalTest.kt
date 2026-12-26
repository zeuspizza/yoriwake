package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * A test task type of the build's own hands its tests what its inputs hold as it runs, which the text a
 * build edit is compared by need not say: a build edit runs every test of such a task.
 */
class BuildEditOfAnOwnTestTypeFunctionalTest : FunctionalTestSupport() {

    private val ownType = arrayOf(
        "buildSrc/build.gradle.kts" to "plugins { java }\ndependencies { implementation(gradleApi()) }\nrepositories { mavenCentral() }\n",
        "buildSrc/src/main/java/own/Bare.java" to """
            package own;
            public class Bare implements java.io.Serializable {
                public final String v;
                public Bare(String v) { this.v = v; }
            }
        """.trimIndent(),
        "buildSrc/src/main/java/own/Half.java" to """
            package own;
            public class Half extends Bare {
                public Half(String v) { super(v); }
                @Override public String toString() { return "Half"; }
            }
        """.trimIndent(),
        "buildSrc/src/main/java/own/Held.java" to """
            package own;
            import org.gradle.api.tasks.Input;
            public class Held {
                private final Object held;
                public Held(Object held) { this.held = held; }
                @Input public Object getHeld() { return held; }
                public String text() { return OwnTest.text(held); }
            }
        """.trimIndent(),
        "buildSrc/src/main/java/own/First.java" to "package own;\npublic class First { public String text() { return \"one\"; } }\n",
        "buildSrc/src/main/java/own/Second.java" to "package own;\npublic class Second extends First { @Override public String text() { return \"two\"; } }\n",
        "buildSrc/src/main/java/own/Args.java" to """
            package own;
            import java.util.List;
            import org.gradle.api.tasks.Input;
            public class Args implements org.gradle.process.CommandLineArgumentProvider {
                private final Bare held;
                public Args(Bare held) { this.held = held; }
                @Input public Bare getHeld() { return held; }
                @Override public Iterable<String> asArguments() { return List.of("-Dvalue=" + held.v); }
            }
        """.trimIndent(),
        "buildSrc/src/main/java/own/OwnTest.java" to """
            package own;
            import java.util.*;
            import org.gradle.api.provider.Provider;
            import org.gradle.api.tasks.*;
            public abstract class OwnTest extends org.gradle.api.tasks.testing.Test {
                private Object given = "none";
                private Object bean;
                @Input public Object getGiven() { return given; }
                public void setGiven(Object given) { this.given = given; }
                @Nested @org.gradle.api.tasks.Optional public Object getBean() { return bean; }
                public void setBean(Object bean) { this.bean = bean; }
                static String text(Object it) {
                    if (it instanceof Bare) return ((Bare) it).v;
                    if (it instanceof Held) return ((Held) it).text();
                    if (it instanceof First) return ((First) it).text();
                    if (it instanceof Provider) return text(((Provider<?>) it).get());
                    if (it instanceof Object[]) return text(Arrays.asList((Object[]) it));
                    if (it instanceof Map) return text(((Map<?, ?>) it).values());
                    StringBuilder all = new StringBuilder();
                    if (it instanceof Collection) { for (Object each : (Collection<?>) it) all.append(text(each)); return all.toString(); }
                    return String.valueOf(it);
                }
                @Override public void executeTests() {
                    String value = text(given) + "|" + text(bean) + "|" + text(getEnvironment().get("HANDED")) + "|" + text(getSystemProperties().get("handed"));
                    environment("VALUE", value);
                    super.executeTests();
                }
            }
        """.trimIndent(),
        "src/test/java/dev/sample/ValueTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertFalse;
            class ValueTest {
                @Test void one() { assertFalse((System.getenv("VALUE") + System.getProperty("value")).contains("two")); }
            }
        """.trimIndent(),
    )

    private fun registered(settings: Map<String, String>, type: String = "OwnTest") = settings.entries.joinToString("") { (name, setting) ->
        """

        tasks.register<$type>("$name") {
            useJUnitPlatform()
            testClassesDirs = sourceSets.test.get().output.classesDirs
            classpath = sourceSets.test.get().runtimeClasspath
            $setting
        }
        """.trimIndent() + "\n"
    }

    /** A type with no input of its own, declared in the build script. */
    private val inScript = """

        abstract class ScriptTest : Test() {
            override fun executeTests() { environment("VALUE", "one"); super.executeTests() }
        }
    """.trimIndent() + "\n"

    private val head = "import own.*\n$minimalBuild\n"

    private fun ran(dir: File, task: String) =
        File(dir, "build/test-results/$task").listFiles { f: File -> f.name.endsWith(".xml") }.orEmpty().isNotEmpty()

    private fun recorded(dir: File, script: String, tasks: Collection<String>) {
        build(dir, "build.gradle.kts" to script, oneClass, oneTest, *ownType)
        committed(dir)
        runner(dir, *tasks.toTypedArray()).build()
        assertEquals(emptyList(), tasks.filterNot { ran(dir, it) })
        File(dir, "build/test-results").deleteRecursively()
    }

    private val selecting = arrayOf("-Pyoriwake.select", "-Pyoriwake.base=HEAD", "--continue")

    @Test
    fun `a build edit to what a test task type of the build's own hands its tests runs every test, and the test it breaks fails`(@TempDir dir: File) {
        val settings = mapOf(
            "object" to "given = Bare(\"one\")",
            "listed" to "given = listOf(Bare(\"one\"))",
            "mapped" to "given = mapOf(\"k\" to Bare(\"one\"))",
            "arrayed" to "given = arrayOf(Bare(\"one\"))",
            "provided" to "given = provider { Bare(\"one\") }",
            "providedInList" to "given = listOf(provider { \"one\" })",
            "halfPrinted" to "given = Half(\"one\")",
            "halfInMap" to "given = mapOf(\"k\" to Half(\"one\"))",
            "text" to "given = \"one by own.Bare@1a2b3c\"",
            "beanHeld" to "bean = Held(Bare(\"one\"))",
            "beanType" to "bean = First()",
            "inEnvironment" to "environment(\"HANDED\", Half(\"one\"))",
            "providedVariable" to "environment(\"HANDED\", provider { \"one\" })",
            "inProperties" to "systemProperty(\"handed\", Half(\"one\"))",
            "inArguments" to "jvmArgumentProviders.add(Args(Bare(\"one\")))",
        )
        val all = settings.keys + "scripted"
        recorded(dir, head + registered(settings) + inScript + registered(mapOf("scripted" to ""), "ScriptTest"), all)
        val build = File(dir, "build.gradle.kts")
        build.writeText(build.readText().replace("First()", "Second()").replace("\"one", "\"two"))

        val output = runner(dir, *all.toTypedArray(), *selecting).run().output

        assertEquals(emptyList(), all.filterNot { ran(dir, it) }, output)
        assertEquals(emptyList(), all.filterNot { "Execution failed for task ':$it'" in output }, output)
        assertContains(output, "(Execute executeTests of the task type own.OwnTest, which overrides executeTests)")
        assertContains(output, "(Execute executeTests of the task type Build_gradle\$ScriptTest, which overrides executeTests)")
    }

    @Test
    fun `a build edit that takes the task's own type away runs every test`(@TempDir dir: File) {
        recorded(dir, head + inScript + registered(mapOf("own" to ""), "ScriptTest"), listOf("own"))
        val build = File(dir, "build.gradle.kts")
        build.writeText(build.readText().replace("tasks.register<ScriptTest>", "tasks.register<Test>"))

        val output = runner(dir, "own", *selecting).run().output

        assertEquals(true, ran(dir, "own"), output)
    }

    @Test
    fun `under doFirstEnvironmentStrict a selecting run runs every test of a type that sets something as it runs them`(@TempDir dir: File) {
        val strict = "-Pyoriwake.doFirstEnvironmentStrict"
        // No input, so neither Gradle nor a comparison of the inputs sees it.
        val passedOn = inScript.replace("override fun", "@get:Internal var mode = \"\"\n    override fun").replace("\"one\"", "mode")
        val script = head + passedOn + registered(mapOf("own" to "mode = providers.gradleProperty(\"mode\").get()"), "ScriptTest")
        fun run(vararg arguments: String) = runner(dir, "own", *arguments)
        build(dir, "build.gradle.kts" to script, oneClass, oneTest, *ownType)
        committed(dir)
        run(strict, "-Pmode=one").build()
        File(dir, "src/main/java/dev/sample/Alpha.java").appendText("// a comment\n")

        val unset = run("-Pmode=one", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output
        assertContains(unset, "narrowing")
        val same = run(strict, "-Pmode=one", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build()
        assertContains(same.output, "code of its own (Execute executeTests of the task type Build_gradle\$ScriptTest, which overrides executeTests)")
        assertContains(same.output, "Set that on the task or in a jvmArgumentProviders entry")
        assertFalse("Add such an action with doFirst" in same.output, same.output)
        assertContains(same.output, "The whole suite runs")

        val other = run(strict, "-Pmode=two", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").buildAndFail().output

        assertContains(other, "ValueTest > one() FAILED")
    }

    @Test
    fun `explain, query and doctor say what a run does of such a type`(@TempDir dir: File) {
        recorded(dir, head + registered(mapOf("own" to "given = Bare(\"one\")")), listOf("own"))
        val build = File(dir, "build.gradle.kts")
        build.writeText(build.readText().replace("\"one\"", "\"two\""))
        git(dir, "-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-am", "edit")
        val answers = File(dir.parentFile, "query-${dir.name}")
        val refused = "\"refusalKind\": \"build-edit-task-actions\""

        repeat(2) {
            runner(dir, "yoriwakeExplainOwn", "-Pyoriwake.base=HEAD~1").build()
            runner(dir, "yoriwakeQuery", "--output-dir=${answers.absolutePath}", "-Pyoriwake.base=HEAD~1").build()

            assertContains(File(dir, ".gradle/yoriwake").listFiles()!!.single { it.name.startsWith("own-") }.resolve("explain.json").readText(), refused)
            assertContains(answers.listFiles()!!.single { it.name.startsWith("own-") }.readText(), refused)
        }
        assertContains(
            runner(dir, "yoriwakeDoctorOwn").build().output,
            "(`Execute executeTests of the task type own.OwnTest, which overrides executeTests`)",
        )
    }

    @Test
    fun `a build edit still runs nothing extra for a type that overrides nothing, and for a plain test task given an object`(@TempDir dir: File) {
        val named = "\nabstract class NamedTest : Test() { @get:Input var label = Bare(\"one\") }\n" + registered(mapOf("named" to ""), "NamedTest")
        val plain = "\ntasks.test { inputs.property(\"extra\", Bare(\"one\")); inputs.property(\"many\", listOf(Half(\"one\"))) }\n"
        val all = listOf("named", "test")
        recorded(dir, head + named + plain, all)
        val build = File(dir, "build.gradle.kts")
        build.writeText(build.readText().replace("\"one\"", "\"two\""))

        val output = runner(dir, *all.toTypedArray(), *selecting).build().output

        assertEquals(emptyList(), all.filter { ran(dir, it) }, output)
        assertContains(output, "leave what the test task runs its tests with as the map recorded it")
    }
}
