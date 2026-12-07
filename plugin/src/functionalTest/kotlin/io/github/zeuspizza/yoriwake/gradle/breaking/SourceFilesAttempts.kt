package io.github.zeuspizza.yoriwake.gradle.breaking

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Attempts on how a changed source file is mapped to the classes it compiles to: by its path, by
 * the types its text declares, and by the classes the compiler wrote for it. A class the mapping
 * misses is one a test that reaches it would be skipped for.
 */
class SourceFilesAttempts : BreakAttempt() {

    private fun source(path: String, body: String) = path to body.trimIndent()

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

    private fun javaTest(name: String, body: String, imports: String = "") = source(
        "src/test/java/dev/sample/$name.java",
        """
        package dev.sample;
        $imports
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.*;
        class $name { @Test void runs() throws Exception { $body } }
        """,
    )

    private fun edit(dir: File, path: String, from: String, to: String) {
        val file = File(dir, path)
        check(from in file.readText()) { "$path holds no $from" }
        file.writeText(file.readText().replace(from, to))
    }

    /** `Shapes.java`: the public class its name gives, and a second top-level class no file is named after. */
    private val shapes = source(
        "src/main/java/dev/sample/Shapes.java",
        """
        package dev.sample;
        public class Shapes { public static int sides() { return 4; } }
        class Corner { int angle() { return 90; } }
        """,
    )

    // Track: code reading. Boundary: a changed file maps to its path's class and to every type its
    // text declares. A second top-level class in a Java file is named by no path; an edit to it
    // alone must still select the test that executes it, and leave out the one that only runs the
    // file's public class.
    @Test
    fun `an edit to a second top-level class of a Java file selects the test that executes it`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1CornerTest", Aim.Row("reaches-change"),
            listOf(
                other, shapes, first,
                javaTest("A1CornerTest", "assertEquals(90, new Corner().angle());"),
                javaTest("A2SidesTest", "assertEquals(4, Shapes.sides());"),
                classOrderByName,
            ),
        ) { edit(it, shapes.first, "return 90;", "return 91;") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a test that reads a changed source file is dated by the class
    // its path names, which the read is filed under, even where no compiled class carries that name.
    // `Helpers.java` holds only a class of another name; the test reads the file's text by path, and a
    // later test executes the class, so the map knows it.
    @Test
    fun `a test that reads a source file named after no class it holds is held by the read`(@TempDir dir: File) {
        val helpers = source(
            "src/main/java/dev/sample/Helpers.java",
            """
            package dev.sample;
            class Util { static int twice(int n) { return n * 2; } }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1SourceTest", Aim.Row("shares-jvm-changed-class"),
            listOf(
                other, helpers, first,
                javaTest(
                    "A1SourceTest",
                    "assertTrue(Files.readString(Paths.get(\"src/main/java/dev/sample/Helpers.java\")).contains(\"n * 2\"));",
                    imports = "import java.nio.file.Files;\nimport java.nio.file.Paths;",
                ),
                javaTest("A9UtilTest", "assertEquals(4, Util.twice(2));"),
                classOrderByName,
            ),
        ) { edit(it, helpers.first, "n * 2", "n * 3") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a changed path's classes are the ones the compiler wrote for
    // it, not a phantom its name gives. A class held by a file named after no class moves into
    // another such file, so different that git pairs no rename: neither path names a compiled
    // class, and the class the new one holds must still select the test that executes it.
    @Test
    fun `a class moved into a new file git pairs with no deleted one selects the test that runs it`(@TempDir dir: File) {
        val codec = source(
            "src/main/java/dev/sample/Helpers.java",
            """
            package dev.sample;
            class Codec { public String encode(String s) { return new StringBuilder(s).reverse().toString(); } }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1CodecTest", Aim.Row("reaches-change"),
            listOf(other, codec, first, javaTest("A1CodecTest", "assertEquals(\"cba\", new Codec().encode(\"abc\"));"), classOrderByName),
        ) {
            File(it, codec.first).delete()
            File(it, "src/main/java/dev/sample/Encoding.java").writeText(
                """
                package dev.sample;
                /** Encodings the sample offers, kept together. */
                class Codec {
                    public String encode(String s) {
                        StringBuilder out = new StringBuilder();
                        for (int i = s.length() - 1; i >= 0; i--) out.append(s.charAt(i));
                        return out.append('!').toString();
                    }
                }
                """.trimIndent(),
            )
            git(it, "add", "-A")
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    private val kotlinOther = source("src/main/kotlin/dev/sample/Other.kt", "package dev.sample\n\nclass Other { fun one() = 1 }")

    private val kotlinFirst = source(
        "src/test/kotlin/dev/sample/A0UnrelatedTest.kt",
        """
        package dev.sample
        import kotlin.test.Test
        import kotlin.test.assertEquals
        class A0UnrelatedTest { @Test fun runsFirst() { assertEquals(1, Other().one()) } }
        """,
    )

    private fun kotlinTest(name: String, body: String) = source(
        "src/test/kotlin/dev/sample/$name.kt",
        """
        package dev.sample
        import kotlin.test.Test
        import kotlin.test.assertEquals
        import kotlin.test.assertTrue
        class $name { @Test fun runs() { $body } }
        """,
    )

    /** Moves [from] to [to] beneath the Kotlin sources, its text changed by [edit], staged so git sees the rename. */
    private fun moveKotlin(dir: File, from: String, to: String, edit: (String) -> String) {
        val old = File(dir, "src/main/kotlin/dev/sample/$from")
        val text = old.readText()
        old.delete()
        File(dir, "src/main/kotlin/dev/sample/$to").writeText(edit(text))
        git(dir, "add", "-A")
    }

    // Track: code reading. Boundary: a Kotlin file of top-level functions compiles to a file class
    // named after the file. Moved to a file of another name and edited, its functions now live in a
    // class the map never saw, which no test JVM loaded: a Kotlin caller, which names no file class,
    // still compiles and runs the new code.
    @Test
    fun `a Kotlin file of top-level functions moved and edited forces`(@TempDir dir: File) {
        val text = source(
            "src/main/kotlin/dev/sample/Text.kt",
            """
            package dev.sample

            fun shout(s: String) = s.uppercase()
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1ShoutTest", Aim.Forced("no-coverage-for-changed"),
            listOf(text, kotlinOther, kotlinFirst, kotlinTest("A1ShoutTest", "assertEquals(\"A\", shout(\"a\"))"), classOrderByName),
            buildScript = kotlinBuild,
        ) { moveKotlin(it, "Text.kt", "Strings.kt") { s -> s.replace("s.uppercase()", "s.uppercase() + \"!\"") } }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a changed file's constants are read from every class it
    // compiles to, not only the one its path names; a moved value is let through only when the
    // compiled classes can be compared with the map's digests. The constant sits in the second
    // top-level class of a Java file, a Java test has its old value copied into its own bytes, and
    // the map lost its digest table, as a partial cache restore leaves it.
    @Test
    fun `a constant of a second top-level class of a Java file refuses as a changed constant`(@TempDir dir: File) {
        val limits = source(
            "src/main/java/dev/sample/Shapes.java",
            """
            package dev.sample;
            public class Shapes { public static int sides() { return 4; } }
            class Limits {
                static final int LIMIT = 5;
                static int limit() { return LIMIT; }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1LimitTest", Aim.Forced("constant-changed"),
            listOf(
                other, limits, first,
                javaTest("A1LimitTest", "assertEquals(5, Limits.LIMIT);"),
                javaTest("A9LimitTest", "assertTrue(Limits.limit() > 0);"),
                classOrderByName,
            ),
        ) {
            val map = File(it, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
            check(File(map, "class-digests").delete()) { "the capture recorded no class digests" }
            edit(it, limits.first, "= 5", "= 6")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }
}
