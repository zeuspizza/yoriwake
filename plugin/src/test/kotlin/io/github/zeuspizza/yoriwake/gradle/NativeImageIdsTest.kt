package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.report.NativeImageIds
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What the build says when a test JVM could not list the tests it left out for the native image. */
class NativeImageIdsTest {

    private fun part(dir: File, name: String, vararg notes: String) =
        File(dir, "${AgentContract.DECISIONS_FILE}.$name${AgentContract.DECISIONS_PART_SUFFIX}")
            .writeText(notes.joinToString("") { "${AgentContract.NOTE_PREFIX}$it\n" } + "a\texcluded\tSKIPPED\n")

    @Test
    fun `one test JVM's failure is said, naming the directory`(@TempDir dir: File) {
        part(dir, "1-1", "outcome\tnarrowed")
        part(dir, "2-1", "outcome\tnarrowed", "${AgentContract.NATIVE_TEST_IDS_NOTE}\t/build/ids\tjava.io.IOException: full")

        assertEquals(
            "[yoriwake] :test: could not list the tests this run left out in /build/ids (java.io.IOException: full), " +
                "so a GraalVM native test image made from there lacks them. Run every test before making that image.",
            NativeImageIds.line(":test", dir),
        )
    }

    @Test
    fun `nothing is said when every list was written, or no test JVM left a record`(@TempDir dir: File) {
        assertNull(NativeImageIds.line(":test", dir))
        part(dir, "1-1", "outcome\tnarrowed")
        assertNull(NativeImageIds.line(":test", dir))
    }
}
