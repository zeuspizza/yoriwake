package io.github.zeuspizza.yoriwake.gradle.breaking

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Attempts on a changed Scala source, which is judged by the classes it compiled to and by nothing
 * its text says: a caller compiled again, a class named after no file, a class only another process
 * runs, and a file whose classes cannot be told from another's.
 */
class ScalaSourcesAttempts : BreakAttempt() {

    private val script = """
        plugins {
            scala
            jacoco
            id("io.github.zeuspizza.yoriwake")
        }
        repositories { mavenCentral() }
        dependencies {
            implementation("org.scala-lang:scala-library:2.13.18")
            testImplementation(platform("org.junit:junit-bom:5.11.4"))
            testImplementation("org.junit.jupiter:junit-jupiter")
            testRuntimeOnly("org.junit.platform:junit-platform-launcher")
        }
        tasks.test {
            useJUnitPlatform()
            systemProperty("main.path", sourceSets.main.get().runtimeClasspath.asPath)
        }
    """.trimIndent()

    private fun main(name: String, body: String) = "src/main/scala/dev/sample/$name.scala" to "package dev.sample\n\n${body.trimIndent()}\n"

    private fun test(name: String, body: String) = "src/test/scala/dev/sample/$name.scala" to
        "package dev.sample\n\nimport org.junit.jupiter.api.Test\nimport org.junit.jupiter.api.Assertions._\n\n" +
        "class $name {\n  @Test def holds(): Unit = {\n${body.trimIndent()}\n  }\n}\n"

    private val other = main("Other", "class Other { def one: Int = 1 }")
    private val first = test("A0UnrelatedTest", "assertEquals(1, new Other().one)")

    private fun edit(dir: File, path: String, from: String, to: String) {
        val file = File(dir, path)
        check(from in file.readText()) { "$path does not hold $from" }
        file.writeText(file.readText().replace(from, to))
    }

    private fun held(dir: File, target: String, aim: Aim, outcome: Outcome, vararg sources: Pair<String, String>, change: (File) -> Unit) =
        assertOutcome(outcome, attempt(dir, "dev.sample.$target", aim, listOf(other, first, *sources, classOrderByName), script, change))

    // Track: code reading. Boundary: no test runs the changed file; the class that uses it is compiled to another call.
    @Test
    fun `an implicit that wins over the one a caller was compiled with`(@TempDir dir: File) = held(
        dir, "A1ImplicitTest", Aim.Row("changed-bytes"), Outcome.HELD_BY_RULE,
        main("Low", "trait Low { implicit val low: Label = new Label(\"low\") }"),
        main("Label", "class Label(val text: String)"),
        main("Labels", "object Labels extends Low {\n  def unused: Int = 1\n}"),
        main("Caller", "class Caller {\n  import Labels._\n  def text: String = implicitly[Label].text\n}"),
        test("A1ImplicitTest", "assertEquals(\"low\", new Caller().text)"),
    ) { edit(it, "src/main/scala/dev/sample/Labels.scala", "def unused: Int = 1", "implicit val high: Label = new Label(\"high\") { }") }

    // Track: code reading. Boundary: the classes are named after no part of the file, in a package of a nested clause.
    @Test
    fun `a class of a second package clause in a file named after neither`(@TempDir dir: File) = held(
        dir, "A1NestedTest", Aim.Row("reaches-change"), Outcome.HELD_BY_RULE,
        main("Stuff", "class Plain { def one: Int = 1 }\n\npackage inner {\n  class Deep { def two: Int = 2 }\n}"),
        test("A1NestedTest", "assertEquals(2, new inner.Deep().two)"),
        test("A2PlainTest", "assertEquals(1, new Plain().one)"),
    ) { edit(it, "src/main/scala/dev/sample/Stuff.scala", "def two: Int = 2", "def two: Int = 3") }

    // Track: code reading. Boundary: no test JVM loads the class, a process the test starts does.
    @Test
    fun `a Scala object only a child process of a test runs`(@TempDir dir: File) = held(
        dir, "A1ChildTest", Aim.Forced("no-coverage-for-changed"), Outcome.HELD_BY_FORCE,
        main("Tool", "object Tool { def main(args: Array[String]): Unit = print(1) }"),
        test(
            "A1ChildTest",
            """
            val launcher = java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString
            val process = new ProcessBuilder(launcher, "-cp", System.getProperty("main.path"), "dev.sample.Tool").start()
            assertEquals("1", new String(process.getInputStream.readAllBytes()))
            """,
        ),
    ) { edit(it, "src/main/scala/dev/sample/Tool.scala", "print(1)", "print(2)") }

    // Track: code reading. Boundary: the operator's class name reads as the outer class of another file's.
    @Test
    fun `a type named with an operator in a file of its own`(@TempDir dir: File) = held(
        dir, "A1OperatorTest", Aim.Forced("unmappable-paths"), Outcome.HELD_BY_FORCE,
        main("Plus", "class + { def sign: Int = 1 }"),
        main("PlusPlus", "class ++ { def sign: Int = 2 }"),
        test("A1OperatorTest", "assertEquals(1, new +().sign)"),
    ) { edit(it, "src/main/scala/dev/sample/Plus.scala", "sign: Int = 1", "sign: Int = 3") }

    // Track: code reading. Boundary: a macro-free inline of the compiler's own: a default argument lies with the callee.
    @Test
    fun `a default argument of a trait's method another file implements`(@TempDir dir: File) = held(
        dir, "A1DefaultTest", Aim.Row("reaches-change"), Outcome.HELD_BY_RULE,
        main("Scale", "trait Scale { def by(n: Int, factor: Int = 2): Int }"),
        main("Doubler", "class Doubler extends Scale { def by(n: Int, factor: Int): Int = n * factor }"),
        test("A1DefaultTest", "assertEquals(6, new Doubler().by(3))"),
    ) { edit(it, "src/main/scala/dev/sample/Scale.scala", "factor: Int = 2", "factor: Int = 5") }

    // Track: code reading. Boundary: a structural type calls the method by reflection.
    @Test
    fun `a Scala class a test calls through a structural type`(@TempDir dir: File) = held(
        dir, "A1StructuralTest", Aim.Row("reaches-change"), Outcome.HELD_BY_RULE,
        main("Holder", "class Holder { def value: Int = 7 }"),
        test("A1StructuralTest", "import scala.language.reflectiveCalls\nval any: { def value: Int } = new Holder\nassertEquals(7, any.value)"),
    ) { edit(it, "src/main/scala/dev/sample/Holder.scala", "= 7", "= 8") }

    // Track: code reading. Boundary: the new class is nested in a new object, whose file compiles to three class files of one name.
    @Test
    fun `a class nested in a new Scala object runs the test that lists the classes`(@TempDir dir: File) = held(
        dir, "A1ListTest", Aim.Forced("no-coverage-for-changed"), Outcome.HELD_BY_FORCE,
        main("Plain", "class Plain { def one: Int = 1 }"),
        test("A1ListTest", "assertFalse(new java.io.File(\"build/classes/scala/main/dev/sample\").list().exists(_.contains(\"Wrong\")))"),
    ) {
        File(it, "src/main/scala/dev/sample/Fresh.scala").writeText("package dev.sample\nobject Fresh { class Wrong { def one: Int = 1 } }\n")
        edit(it, "src/main/scala/dev/sample/Plain.scala", "Int = 1", "Int = new Fresh.Wrong().one")
    }
}
