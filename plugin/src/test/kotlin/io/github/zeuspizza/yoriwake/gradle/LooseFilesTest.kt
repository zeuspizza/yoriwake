package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.gradle.change.LooseFiles
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * What keeps a changed file of a module the task does not reach, outside that module's `src`: each
 * check is failed alone, over a build in which `beta/data/x.json` clears them all.
 */
class LooseFilesTest {

    private val path = "beta/data/x.json"

    private fun build(dir: File) {
        mapOf(
            "settings.gradle" to "include ':alpha', ':beta', ':beta:nested'\n",
            "alpha/build.gradle" to "", "beta/build.gradle" to "", path to "{}",
        ).forEach { (name, text) -> File(dir, name).apply { parentFile.mkdirs() }.writeText(text) }
    }

    private fun refusal(
        dir: File,
        path: String = this.path,
        present: Set<String> = setOf(":alpha"),
        reads: List<String>? = emptyList(),
        sourceRead: Boolean? = false,
        protectedPaths: Set<String> = emptySet(),
        outsideRoot: Set<String> = emptySet(),
        declared: Boolean = true,
        gone: Boolean = false,
        letterCase: LetterCase = LetterCase.TOLD_APART,
    ): String? {
        if (!gone) File(dir, path).apply { parentFile.mkdirs() }.let { if (!it.exists()) it.writeText("text") }
        val declaration = PathIgnore.Declaration(emptyList(), dir, emptyList(), listOf("beta/logic"), outsideRoot)
        return LooseFiles(view(dir), present, declaration.takeIf { declared }, protectedPaths, { reads }, { sourceRead }, letterCase = letterCase).refusal(path, ":beta", "beta")
    }

    @Test
    fun `a file every check clears drops, a new one no map has seen too`(@TempDir dir: File) {
        build(dir)

        assertNull(refusal(dir))
        assertNull(refusal(dir, path = "beta/data/new.json"))
        assertNull(refusal(dir, reads = listOf("beta/data/y.json", "alpha/src/test/resources/x.json")))
    }

    @Test
    fun `where the file system ignores case, a file read under another letter case stays`(@TempDir dir: File) {
        build(dir)

        listOf("Beta/data/X.json", "beta/DATA", "$path/Below".uppercase()).forEach { row ->
            assertNull(refusal(dir, reads = listOf(row)), row)
            assertNotNull(refusal(dir, reads = listOf(row), letterCase = LetterCase.IGNORED), row)
        }
    }

    @Test
    fun `a file a test JVM read stays, and so does every file when the map cannot say`(@TempDir dir: File) {
        build(dir)

        assertNotNull(refusal(dir, reads = null))
        listOf(path, "beta/data", "*", "$path!/entry", "$path/below").forEach { row -> assertNotNull(refusal(dir, reads = listOf(row)), row) }
    }

    @Test
    fun `a class source outside src stays unless the map shows that no test JVM opened it, and a class file always`(@TempDir dir: File) {
        build(dir)

        assertNull(refusal(dir, path = "beta/gen/A.java"))
        assertNotNull(refusal(dir, path = "beta/gen/A.java", sourceRead = true))
        assertNotNull(refusal(dir, path = "beta/gen/A.java", sourceRead = null))
        assertNotNull(refusal(dir, path = "beta/gen/A.class"))
    }

    /** Whether a file exists, and what a directory lists, leaves no read in the map. */
    @Test
    fun `a file that is gone stays`(@TempDir dir: File) {
        build(dir)

        assertNotNull(refusal(dir, path = "beta/data/deleted.json", gone = true))
    }

    /** A class loader opens an archive with the JDK's own code, which leaves no read of it in the map. */
    @Test
    fun `an archive outside src stays, by its name or by its content`(@TempDir dir: File) {
        build(dir)
        File(dir, "beta/data/plugin.bin").writeBytes(byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4) + ByteArray(30))
        File(dir, "beta/data/plain.bin").writeText("Plain")

        assertNotNull(refusal(dir, path = "beta/data/plugin.jar"))
        assertNotNull(refusal(dir, path = "beta/data/plugin.bin"))
        assertNull(refusal(dir, path = "beta/data/plain.bin"))
    }

    @Test
    fun `build logic stays`(@TempDir dir: File) {
        build(dir)

        listOf(
            "beta/common.gradle", "beta/scripts/common.gradle.kts", "beta/gradle.properties", "beta/libs.versions.toml",
            "beta/gradle/x.txt", "beta/buildSrc/x.txt",
        ).forEach { assertNotNull(refusal(dir, path = it), it) }
    }

    @Test
    fun `a file of an included build stays, and every file when the included builds are not known`(@TempDir dir: File) {
        build(dir)

        assertNotNull(refusal(dir, path = "beta/logic/x.txt"))
        assertNotNull(refusal(dir, declared = false))
    }

    @Test
    fun `a file of a module with no build script stays`(@TempDir dir: File) {
        build(dir)
        File(dir, "beta/build.gradle").delete()

        assertNotNull(refusal(dir))
    }

    @Test
    fun `a file of a module whose directory holds one the task reaches stays`(@TempDir dir: File) {
        build(dir)

        assertNotNull(refusal(dir, present = setOf(":alpha", ":beta:nested")))
    }

    @Test
    fun `a file a script of a reached module names stays`(@TempDir dir: File) {
        build(dir)
        File(dir, "alpha/build.gradle").writeText("ext.data = file('../beta/data')\n")

        assertNotNull(refusal(dir))
    }

    @Test
    fun `a path a pathIgnore protection kept stays`(@TempDir dir: File) {
        build(dir)

        assertNotNull(refusal(dir, protectedPaths = setOf(path)))
    }

    @Test
    fun `a path outside the root stays`(@TempDir dir: File) {
        build(dir)

        assertNotNull(refusal(dir, outsideRoot = setOf(path)))
    }

    @Test
    fun `a submodule stays`(@TempDir dir: File) {
        build(dir)

        assertNotNull(refusal(dir, path = "beta/data"))
    }

    private fun view(dir: File) = object : ClasspathView {
        override val rootDir = dir
        override val moduleDirs = mapOf("" to ":", "alpha" to ":alpha", "beta" to ":beta", "beta/nested" to ":beta:nested")
        override val buildDirs = emptyMap<String, String>()
        override val buildFiles = moduleDirs.entries.associate { (moduleDir, module) -> module to "$moduleDir/build.gradle".removePrefix("/") }
        override val dependencyHomes = emptyMap<String, File>()
        override val ownPath = ":alpha"
        override fun classpathFiles() = emptySet<File>()
        override fun testOutputFiles() = emptySet<File>()
        override fun compileTimeFiles() = emptySet<File>()
        override fun declaredModules() = emptySet<String>()
        override fun jacocoVersion(): String? = null
        override fun jacocoSetting() = ""
        override fun testJvm(): Int? = null
        override fun agentCeiling(): String? = null
    }
}
