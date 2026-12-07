package io.github.zeuspizza.yoriwake.gradle.breaking

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Attempts on `narrowLineOnlyChanges`: a source edit that moves only line information leaves the
 * change set, and runs the tests whose JVM could have seen a line of the class from then on.
 */
class LineOnlyAttempts : BreakAttempt() {

    private fun source(path: String, body: String) = path to body.trimIndent()

    private val flagged = minimalBuild + "\nyoriwake { narrowLineOnlyChanges.set(true) }\n"

    private val other = source(
        "src/main/java/dev/sample/Other.java",
        "package dev.sample;\npublic class Other { public int one() { return 1; } }",
    )

    /** Runs first and sees no line of anything changed: a selection that keeps the target must still leave it out. */
    private val first = source(
        "src/test/java/dev/sample/A0UnrelatedTest.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A0UnrelatedTest { @Test void runsFirst() { assertEquals(1, new Other().one()); } }
        """,
    )

    /** Inserts a comment line at the top of [path]'s class body, which moves every line below it. */
    private fun commentAbove(dir: File, path: String, marker: String) {
        val file = File(dir, path)
        file.writeText(file.readText().replace(marker, "$marker\n    // Moved down by one line.\n"))
    }

    // Track: code reading. Boundary: a line number reaches Java code only through a stack trace
    // element, and the hooks take every way the JDK hands one out; a stack walker's frame gives
    // its line through the element it builds. The class reads its own line from a stack walker,
    // never from a throwable, and a comment above it moves that line.
    @Test
    fun `a line number a class reads from a stack walker's frame runs the test that asserts it`(@TempDir dir: File) {
        val beta = source(
            "src/main/java/dev/sample/Beta.java",
            """
            package dev.sample;
            public class Beta {
                public int where() {
                    return StackWalker.getInstance().walk(frames -> frames.findFirst().get().getLineNumber());
                }
                public int twice(int n) { return 2 * n; }
            }
            """,
        )
        val lineTest = source(
            "src/test/java/dev/sample/A1LineTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1LineTest { @Test void line() { assertEquals(4, new Beta().where()); } }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1LineTest", Aim.Row("shares-jvm-lines-observed"),
            listOf(other, first, beta, lineTest, classOrderByName),
            buildScript = flagged,
        ) { commentAbove(it, beta.first, "public class Beta {") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a path is line-only only when every class it compiles to
    // matches its recorded line digest; one class that differs in more keeps the whole path, and
    // its prefixes, changed. The file declares a second top-level class whose value changes while
    // a comment moves the first class's lines.
    @Test
    fun `a second class of the same file that changed beyond its lines is held by its reach`(@TempDir dir: File) {
        val beta = source(
            "src/main/java/dev/sample/Beta.java",
            """
            package dev.sample;
            public class Beta {
                public int twice(int n) { return 2 * n; }
            }
            class BetaRules {
                static int limit() { return 3; }
            }
            """,
        )
        val rulesTest = source(
            "src/test/java/dev/sample/A1RulesTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1RulesTest { @Test void limit() { assertEquals(3, BetaRules.limit()); } }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1RulesTest", Aim.Row("reaches-change"),
            listOf(other, first, beta, rulesTest, classOrderByName),
            buildScript = flagged,
        ) {
            commentAbove(it, beta.first, "public class Beta {")
            val file = File(it, beta.first)
            file.writeText(file.readText().replace("return 3;", "return 4;"))
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }
}
