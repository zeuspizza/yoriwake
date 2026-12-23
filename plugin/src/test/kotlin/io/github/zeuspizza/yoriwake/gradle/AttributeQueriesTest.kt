package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.bytecode.AttributeQueries
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which compiled classes look like they ask after a class or source file unopened. */
class AttributeQueriesTest {

    @Suppress("unused")
    class ByFiles { fun size() = Files.size(Path.of("build/classes/java/main/dev/Big.class")) }

    @Suppress("unused")
    class ByReference { fun there(name: String) = listOf(File("src/main/java/$name")).map(File::exists) }

    @Suppress("unused")
    class Temporary { fun size() = Files.size(Path.of("build/tmp/report.txt")) }

    @Suppress("unused")
    class Opening { fun bytes() = Files.readAllBytes(Path.of("build/classes/java/main/dev/Big.class")) }

    private fun bytes(type: Class<*>) = type.getResourceAsStream("/${type.name.replace('.', '/')}.class")!!.readBytes()

    @Test
    fun `a class that queries and names a class or source file is one, and one that does only either is not`() {
        assertEquals(ByFiles::class.java.name, AttributeQueries.asking(bytes(ByFiles::class.java)))
        assertEquals(ByReference::class.java.name, AttributeQueries.asking(bytes(ByReference::class.java)))
        assertNull(AttributeQueries.asking(bytes(Temporary::class.java)))
        assertNull(AttributeQueries.asking(bytes(Opening::class.java)))
    }

    @Test
    fun `a directory's classes are named, and one that cannot be read leaves them unknown`(@TempDir dir: File) {
        File(dir, "dev").mkdirs()
        File(dir, "dev/ByFiles.class").writeBytes(bytes(ByFiles::class.java))
        assertEquals(listOf(ByFiles::class.java.name), AttributeQueries.inClasses(listOf(dir, File(dir, "missing"))))
        File(dir, "dev/Torn.class").writeText("no class")
        assertNull(AttributeQueries.inClasses(listOf(dir)))
    }
}
