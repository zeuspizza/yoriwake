package io.github.zeuspizza.yoriwake.gradle.capture

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AtomicWriteTest {

    @Test
    fun `a write that breaks off leaves the file as it was and nothing beside it`(@TempDir dir: File) {
        val target = File(dir, "table").apply { writeText("whole") }

        assertFailsWith<IllegalStateException> {
            writeAtomically(target) { out ->
                out.write("half")
                error("broke off")
            }
        }

        assertEquals("whole", target.readText())
        assertEquals(listOf("table"), dir.list()!!.toList())
    }
}
