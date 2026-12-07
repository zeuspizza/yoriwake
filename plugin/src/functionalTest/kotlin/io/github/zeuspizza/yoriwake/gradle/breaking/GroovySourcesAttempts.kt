package io.github.zeuspizza.yoriwake.gradle.breaking

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Attempts on Groovy sources. A changed file under a Groovy source directory maps to the classes
 * it compiles to, from its path and the types it declares, so its edits narrow as Java's do; a
 * Groovy file anywhere else names no class and forces.
 */
class GroovySourcesAttempts : BreakAttempt() {

    private fun source(path: String, body: String) = path to body.trimIndent()

    private fun testClass(name: String, body: String) = source(
        "src/test/java/dev/sample/$name.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.*;
        class $name { $body }
        """,
    )

    /** Groovy compiles the main sources, jointly with Java; each test class runs in its own JVM. */
    private val groovyBuild = minimalBuild
        .replace("java\n", "groovy\n")
        .replace("dependencies {", "dependencies {\n    implementation(\"org.apache.groovy:groovy:4.0.22\")")
        .replace("tasks.test { useJUnitPlatform() }", "tasks.test { useJUnitPlatform(); forkEvery = 1 }")

    private val first = testClass("A0AlphaTest", "@Test void twice() { assertEquals(2, new Alpha().twice(1)); }")

    // Track: code reading. Boundary: a Groovy source directory maps a `.java` file as well as a
    // `.groovy` one, since groovyc compiles both jointly; before, only `java/` and `kotlin/` mapped.
    // A Java helper in the Groovy directory, edited, must narrow to the test that ran it, not lose it.
    @Test
    fun `a Java file in a Groovy source directory edited runs the test that ran it`(@TempDir dir: File) {
        val helper = source(
            "src/main/groovy/dev/sample/Helper.java",
            "package dev.sample;\npublic class Helper { public static int bump(int n) { return n + 1; } }",
        )
        val counter = source(
            "src/main/groovy/dev/sample/Counter.groovy",
            """
            package dev.sample
            class Counter { int next(int n) { Helper.bump(n) } }
            """,
        )
        val target = testClass("A1CounterTest", "@Test void next() { assertEquals(2, new Counter().next(1)); }")
        val result = attempt(
            dir, "dev.sample.A1CounterTest", Aim.Row("reaches-change"),
            listOf(oneClass, first, helper, counter, target),
            buildScript = groovyBuild,
        ) { File(it, helper.first).writeText(helper.second.replace("n + 1", "n + 2")) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: groovyc writes a ConstantValue for a class's `static final`
    // String, so javac copies it into a Java test. A recorded constant whose value moved passes the
    // holder rule once the compiled classes were compared, and the copy's own moved bytes must then
    // select the test that ran from it.
    @Test
    fun `a Groovy constant a Java test copied selects that test through its moved bytes`(@TempDir dir: File) {
        val words = source(
            "src/main/groovy/dev/sample/Words.groovy",
            """
            package dev.sample
            class Words {
                public static final String WORD = 'hello'
                int size() { WORD.length() }
            }
            """,
        )
        val target = testClass("A1BakedTest", "@Test void word() { assertEquals(\"hello\", Words.WORD); }")
        val wordsTest = testClass("A2WordsTest", "@Test void size() { assertTrue(new Words().size() > 0); }")
        val result = attempt(
            dir, "dev.sample.A1BakedTest", Aim.Row("changed-bytes"),
            listOf(oneClass, first, words, target, wordsTest),
            buildScript = groovyBuild,
        ) { File(it, words.first).writeText(words.second.replace("'hello'", "'howdy'")) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a changed file's prefixes come from its path as well as from the
    // types it declares. A Groovy file whose package statement differs from its directory compiles
    // fine, so the path names a class that does not exist; the declared type, in another package,
    // must still select the test that executes it.
    @Test
    fun `a Groovy file whose package differs from its directory selects the test that runs its class`(@TempDir dir: File) {
        val tool = source(
            "src/main/groovy/dev/sample/Tool.groovy",
            """
            package dev.tools
            class Tool { int five() { 5 } }
            """,
        )
        val target = testClass("A1ToolTest", "@Test void five() { assertEquals(5, new dev.tools.Tool().five()); }")
        val result = attempt(
            dir, "dev.sample.A1ToolTest", Aim.Row("reaches-change"),
            listOf(oneClass, first, tool, target),
            buildScript = groovyBuild,
        ) { File(it, tool.first).writeText(tool.second.replace("{ 5 }", "{ 6 }")) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: `.groovy` maps to classes only under a Groovy source directory.
    // A Groovy script among the test resources compiles to nothing; the test evaluates it at run
    // time, so its change must stay unmappable and force.
    @Test
    fun `a Groovy script a test evaluates from its resources forces when it changes`(@TempDir dir: File) {
        val script = source("src/test/resources/rules/limit.groovy", "return 10")
        val target = testClass(
            "A1ScriptTest",
            """
            @Test void limit() throws Exception {
                try (java.io.Reader in = new java.io.InputStreamReader(getClass().getResourceAsStream("/rules/limit.groovy"))) {
                    assertEquals(10, new groovy.lang.GroovyShell().evaluate(in));
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1ScriptTest", Aim.Forced("unmappable-paths"),
            listOf(oneClass, first, script, target),
            buildScript = groovyBuild,
        ) { File(it, script.first).writeText("return 11") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a class the annotation table lacks forces only when it carries
    // an annotation someone wrote, and the annotations taken as compiler-written are a closed list
    // of kotlinc's. A method body given a new closure compiles to a new class carrying what groovyc
    // writes on its generated methods, which that list does not hold: the new class must force.
    @Test
    fun `a Groovy method body given a new closure forces as a new annotated class`(@TempDir dir: File) {
        val calc = source(
            "src/main/groovy/dev/sample/Calc.groovy",
            """
            package dev.sample
            class Calc {
                int total(List<Integer> xs) { int t = 0; for (x in xs) { t += x }; t }
            }
            """,
        )
        val target = testClass("A1CalcTest", "@Test void total() { assertEquals(3, new Calc().total(java.util.List.of(1, 2))); }")
        val result = attempt(
            dir, "dev.sample.A1CalcTest", Aim.Forced("annotations-unrecorded"),
            listOf(oneClass, first, calc, target),
            buildScript = groovyBuild,
        ) {
            File(it, calc.first).writeText(
                calc.second.replace("int t = 0; for (x in xs) { t += x }; t", "xs.inject(0) { a, b -> a + b * 2 }"),
            )
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a changed class no test loaded forces unless its absence can be
    // proved, and a class that runs only in the compiler is loaded by no test JVM. A local AST
    // transform in another module, applied through an annotation the class under test carries,
    // writes a method into that class at compile time: the transform's edit changes what the test
    // runs, and nothing a test JVM records names the transform.
    @Test
    fun `a local AST transform edited in another module forces`(@TempDir dir: File) {
        val settings = source("settings.gradle.kts", "rootProject.name = \"sample\"\ninclude(\"transform\")")
        val transformBuild = source(
            "transform/build.gradle.kts",
            """
            plugins { groovy }
            repositories { mavenCentral() }
            dependencies { implementation("org.apache.groovy:groovy:4.0.22") }
            """,
        )
        val tagged = source(
            "transform/src/main/groovy/dev/transform/Tagged.groovy",
            """
            package dev.transform
            import java.lang.annotation.ElementType
            import java.lang.annotation.Retention
            import java.lang.annotation.RetentionPolicy
            import java.lang.annotation.Target
            import org.codehaus.groovy.transform.GroovyASTTransformationClass

            @Retention(RetentionPolicy.SOURCE)
            @Target(ElementType.TYPE)
            @GroovyASTTransformationClass('dev.transform.TagTransform')
            @interface Tagged {}
            """,
        )
        val transform = source(
            "transform/src/main/groovy/dev/transform/TagTransform.groovy",
            """
            package dev.transform
            import java.lang.reflect.Modifier
            import org.codehaus.groovy.ast.ASTNode
            import org.codehaus.groovy.ast.ClassHelper
            import org.codehaus.groovy.ast.ClassNode
            import org.codehaus.groovy.ast.Parameter
            import org.codehaus.groovy.ast.expr.ConstantExpression
            import org.codehaus.groovy.ast.stmt.ReturnStatement
            import org.codehaus.groovy.control.CompilePhase
            import org.codehaus.groovy.control.SourceUnit
            import org.codehaus.groovy.transform.ASTTransformation
            import org.codehaus.groovy.transform.GroovyASTTransformation

            @GroovyASTTransformation(phase = CompilePhase.SEMANTIC_ANALYSIS)
            class TagTransform implements ASTTransformation {
                void visit(ASTNode[] nodes, SourceUnit source) {
                    ((ClassNode) nodes[1]).addMethod('tag', Modifier.PUBLIC, ClassHelper.STRING_TYPE, Parameter.EMPTY_ARRAY,
                        ClassNode.EMPTY_ARRAY, new ReturnStatement(new ConstantExpression('v1')))
                }
            }
            """,
        )
        val badge = source(
            "src/main/groovy/dev/sample/Badge.groovy",
            """
            package dev.sample
            @dev.transform.Tagged
            class Badge { }
            """,
        )
        val target = testClass("A1BadgeTest", "@Test void tagged() throws Exception { assertEquals(\"v1\", Badge.class.getMethod(\"tag\").invoke(new Badge())); }")
        val result = attempt(
            dir, "dev.sample.A1BadgeTest", Aim.Forced("no-coverage-for-changed"),
            listOf(settings, transformBuild, tagged, transform, oneClass, first, badge, target),
            buildScript = groovyBuild.replace("dependencies {", "dependencies {\n    compileOnly(project(\":transform\"))"),
        ) { File(it, transform.first).writeText(transform.second.replace("'v1'", "'v2'")) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }
}
