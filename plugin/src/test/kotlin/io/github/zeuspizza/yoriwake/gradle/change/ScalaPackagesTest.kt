package io.github.zeuspizza.yoriwake.gradle.change

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A Scala file's classes are looked for in each package it declares something in, so a package read
 * wrongly must answer "unknown", which runs everything, and never a shorter list.
 */
class ScalaPackagesTest {

    private fun of(text: String) = ScalaPackages.of(text.trimIndent())

    @Test
    fun `one clause names one package`() {
        assertEquals(setOf("kafka.server"), of("// a header\npackage kafka.server\n\nimport java.util.{List,\n  Map}\n\nclass Foo { def x = 1 }"))
        assertEquals(setOf("a.b"), of("package a . b;\nobject X"))
        assertEquals(setOf(""), of("object X"))
        assertEquals(setOf("a"), of("\uFEFFpackage a\nclass X"))
    }

    @Test
    fun `consecutive clauses join and a package holding none of the declarations is not one of them`() {
        assertEquals(setOf("a.b"), of("package a\npackage b\nimport c._\n@deprecated class X"))
    }

    @Test
    fun `a clause with a body nests`() {
        assertEquals(setOf("a.b", "a.c"), of("package a {\n  package b { class X { val m = Map(1 -> 2) } }\n  package c\n  { trait Y }\n}"))
        assertEquals(setOf("a", "a.b"), of("package a\nclass X\npackage b { class Y }"))
    }

    @Test
    fun `a package object compiles into the package it names`() {
        assertEquals(setOf("a.b"), of("package a\npackage object b extends Base with Other[Int] {\n  type T = Int\n}"))
        assertEquals(setOf("a"), of("package object a { def f = 1 }"))
        assertEquals(setOf("a", "a.b"), of("package a\npackage object b extends Base\nclass Y"))
        assertEquals(setOf("a", "a.b"), of("package a\npackage object b { def f = 1 }\ncase class Y(n: Int)"))
    }

    @Test
    fun `a file declaring nothing has no package`() {
        assertEquals(emptySet(), of("package a\n// class X\n/* class Y /* nested */ */"))
    }

    @Test
    fun `a clause or a brace in a literal or comment is none`() {
        assertEquals(
            setOf("a"),
            of(
                """
                package a
                /* package b { */
                object X {
                  val brace = "{"; val char = '{'; val quote = '"'; val escaped = '\''; val symbol = 'sym
                  val nested = s"${'$'}{ Map("k" -> "}").size } then package c {"
                  val raw = "${""}"${""}" { say "hi" package d ""${""}""
                  def `odd {name` = 1
                }
                """,
            ),
        )
    }

    @Test
    fun `what cannot be read for certain is unknown`() {
        val unknown = mapOf(
            "a quoted package" to "package `type`\nclass X",
            "a quoted segment" to "package a.`type`\nclass X",
            "a body by indentation" to "package a:\n  class X",
            "a missing brace" to "package a {\n  class X",
            "a spare brace" to "package a\nclass X }",
            "an open string" to "package a\nclass X { val s = \"open\n }",
            "an open comment" to "package a\n/* class X",
            "what may be a clause after a brace in a string" to "package a\nclass X { val s = \"} package b {\" }",
            "a clause at a line's start in a string" to "package a\nclass X { val s = \"\"\"\npackage b\n\"\"\" }",
        )
        unknown.forEach { (why, text) -> assertEquals(null, ScalaPackages.of(text), why) }
    }
}
