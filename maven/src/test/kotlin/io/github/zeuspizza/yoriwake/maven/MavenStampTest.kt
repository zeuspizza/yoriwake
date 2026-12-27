package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.TrackedText
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** What a Maven execution's stamp reads from the invocation. */
class MavenStampTest {

    @Test
    fun `the tail repositories are read from a comma-separated list, blanks left out`() {
        assertEquals(
            listOf(File("/ro/one"), File("/ro/two")).map { it.absoluteFile.normalize() },
            MavenStamp.tails(" /ro/one ,, /ro/two/../two"),
        )
        assertEquals(emptyList(), MavenStamp.tails(null))
    }

    @Test
    fun `a jar from a tail repository at another place stamps alike, and other content does not`(@TempDir root: File) {
        val path = "org/slf4j/slf4j-api/2.0.13/slf4j-api-2.0.13.jar"
        val build = File(root, "build").apply { mkdirs() }
        // A clean tree at one commit, so the stamp carries the classpath digest.
        val git = ChangeDetection.Runner { arguments ->
            when (arguments.first()) {
                "status", "ls-files" -> emptyList()
                else -> listOf(if (arguments == listOf("rev-parse", "HEAD")) "c0ffee" else build.path)
            }
        }
        fun stamp(tail: File, content: String): String {
            File(tail, path).apply { parentFile.mkdirs(); writeText(content) }
            return MavenStamp.observe(
                git, build, "test", "dev.sample:app:1.0", listOf(File(tail, path)), File(root, "m2"), listOf(tail),
                emptyMap(), emptyList(), emptyList(), TrackedText(build) { null },
            ).forStart().classpath
        }

        assertEquals(stamp(File(root, "tail-a"), "a"), stamp(File(root, "tail-b"), "a"))
        assertNotEquals(stamp(File(root, "tail-a"), "a"), stamp(File(root, "tail-c"), "b"))
    }
}
