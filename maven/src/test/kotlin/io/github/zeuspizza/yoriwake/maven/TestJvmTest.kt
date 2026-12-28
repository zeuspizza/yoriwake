package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals

class TestJvmTest {

    @Test
    fun `the Java of a launcher is told by its JDK`(@TempDir dir: File) {
        fun file(path: String, text: String = "") = File(dir, path).apply { parentFile.mkdirs() }.also { it.writeText(text) }
        file("new/release", "IMPLEMENTOR=\"x\"\nJAVA_VERSION=\"17.0.9\"\n")
        file("old/release", "JAVA_VERSION=\"1.8.0_402\"\n")
        // As Corretto's for macOS.
        file("bare/jre/lib/rt.jar")
        val told = listOf("new/bin/java", "old/bin/java", "old/jre/bin/java", "bare/bin/java", "bare/jre/bin/java", "shim/java")
            .associateWith { TestJvm.versionOf(file(it)) }

        assertEquals(
            mapOf("new/bin/java" to 17, "old/bin/java" to 8, "old/jre/bin/java" to 8, "bare/bin/java" to 8, "bare/jre/bin/java" to 8, "shim/java" to null),
            told,
        )
    }
}
