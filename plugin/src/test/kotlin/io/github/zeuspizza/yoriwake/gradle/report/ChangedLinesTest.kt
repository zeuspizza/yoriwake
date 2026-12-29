package io.github.zeuspizza.yoriwake.gradle.report

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import org.junit.jupiter.api.Test

class ChangedLinesTest {

    @Test
    fun `the new side of each hunk is what changed`() {
        val patch = """
            diff --git a/A.java b/A.java
            index 1..2 100644
            --- a/A.java
            +++ b/A.java
            @@ -3 +3,2 @@ class A {
            -old
            +new
            +++ b/not-a-header
            @@ -9,2 +10,0 @@
            -gone
            --- a/not-a-header
            @@ -20,0 +20 @@
            +last
            \ No newline at end of file
            diff --git a/Gone.java b/Gone.java
            --- a/Gone.java
            +++ /dev/null
            @@ -1 +0,0 @@
            -x
        """.trimIndent() + "\n"
        assertEquals(mapOf<String, Set<Int>?>("A.java" to setOf(3, 4, 20)), ChangedLines.parse(patch))
    }

    @Test
    fun `a path with a space or a quote is read as git writes it`() {
        val patch = "+++ b/a b/C.java\t\n@@ -0,0 +1 @@\n+x\n+++ \"b/q\\\"\\t.java\"\n@@ -0,0 +1 @@\n+x\n"
        assertEquals(setOf("a b/C.java", "q\"\t.java"), ChangedLines.parse(patch).keys)
    }

    @Test
    fun `a base that git would read as an option is refused`() {
        assertFailsWith<IllegalArgumentException> { ChangedLines.since(File("."), "--output=x", emptyList()) }
    }

    @Test
    fun `a carriage return in a line does not end the hunk early`() {
        assertEquals(mapOf<String, Set<Int>?>("A.java" to setOf(1, 2)), ChangedLines.parse("+++ b/A.java\n@@ -0,0 +1,2 @@\n+a\rb\r\n+@@ -1 +9 @@\r\n"))
    }

    @Test
    fun `a file git calls binary changed as a whole`() {
        assertNull(ChangedLines.parse("Binary files a/A.java and b/A.java differ\n").getValue("A.java"))
    }
}
