package io.github.zeuspizza.yoriwake.gradle.change

import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The `{pattern,...}` part of a `dependsOn` entry, read alike by both builds. */
class ScopedEntryTest {

    @Test
    fun `a trailing brace part is split from the glob, and an entry without one names no tests`() {
        assertEquals("db/**" to "*MigrationTest, a.B", ScopedEntry.split("db/**{*MigrationTest, a.B}"))
        assertEquals("db/**" to null, ScopedEntry.split("db/**"))
        assertEquals("db/**" to "", ScopedEntry.split("db/**{}"))
        assertEquals(listOf("*MigrationTest", "a.B"), ScopedEntry.patterns("*MigrationTest, a.B"))
    }

    @Test
    fun `full names and wildcards are test patterns`() {
        assertNull(ScopedEntry.problem("*MigrationTest, dev.sample.SchemaTest", "task=glob"))
    }

    @Test
    fun `an empty pattern, one that names every test, an annotation or no name is refused with the build's plain form`() {
        for ((inside, why) in listOf(
            "" to "has an empty test pattern",
            "a.B,,c.D" to "has an empty test pattern",
            "a.B, " to "has an empty test pattern",
            "*" to "would run every test of the task: use `id=glob` for that",
            "@dev.sample.Slow" to "names an annotation",
            "a.B;c.D" to "that is not a name",
            "a.B=c" to "that is not a name",
            "yml,yaml" to "no full test name",
        )) {
            assertContains(ScopedEntry.problem(inside, "id=glob").orEmpty(), why, message = inside)
        }
    }
}
