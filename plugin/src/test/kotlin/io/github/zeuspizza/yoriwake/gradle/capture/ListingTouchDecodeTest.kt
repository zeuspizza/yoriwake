package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import org.jacoco.core.data.ExecutionData
import org.jacoco.core.data.ExecutionDataWriter
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.assertEquals

/** What the decode makes of what each JVM listed, and that none of it dates a class today. */
class ListingTouchDecodeTest {

    private fun execData(name: String): ByteArray {
        val out = ByteArrayOutputStream()
        ExecutionDataWriter(out).visitClassExecution(ExecutionData(1, name.replace('.', '/'), booleanArrayOf(true)))
        return out.toByteArray()
    }

    private fun worker(mapDir: File, worker: String, tests: Int, vararg touches: String) {
        val dir = File(CoverageDecoder.recordsDir(mapDir), "worker-$worker").apply { mkdirs() }
        val index = StringBuilder()
        for (seq in 1..tests) {
            val blob = execData("com.acme.C$seq")
            File(dir, "%06d.exec".format(seq)).writeBytes(blob)
            index.append("$seq\t1000000\t${blob.size}\tSUCCESSFUL\t[class:T$worker$seq]/[method:t()]\n")
        }
        File(dir, "index.tsv").writeText(index.toString())
        File(dir, AgentContract.RAW_SCHEMA_VERSION_FILE).writeText("${AgentContract.RAW_SCHEMA_VERSION}\n")
        File(dir, AgentContract.TOUCHES_FILE).writeText((touches.toList() + AgentContract.TOUCHES_COMPLETE).joinToString("") { "$it\n" })
    }

    private val started = arrayOf(
        Tsv.join("1", AgentContract.TOUCH_PLAN_STARTED, ""),
        Tsv.join("1", AgentContract.TOUCH_LISTINGS_RECORDED, ""),
    )
    private val recorded = listOf("0", AgentContract.LISTINGS_RECORDED, "")
    private fun everything(sequence: Int) =
        listOf(AgentContract.LISTING_ARCHIVE, AgentContract.LISTING_DIRECTORY, AgentContract.LISTING_NAME)
            .map { listOf("$sequence", it, AgentContract.FIRST_TOUCH_ANY) }

    private fun lines(mapDir: File, file: String = AgentContract.LISTING_TOUCH_FILE) =
        File(mapDir, file).readLines().filter(String::isNotBlank).map { Tsv.split(it).toList() }

    private fun rows(mapDir: File) = lines(mapDir).map { it.drop(1) }.sortedBy { it.toString() }

    @Test
    fun `a reach into the JDK's internals is kept under the next test class and dates nothing`(@TempDir mapDir: File, @TempDir root: File) {
        worker(mapDir, "1", 2, *started, Tsv.join("2", AgentContract.TOUCH_JDK_INTERNALS, "java.lang.Class.forName0"), Tsv.join("3", AgentContract.TOUCH_JDK_INTERNALS, "x"))

        CoverageDecoder.decode(mapDir, listOf("com.acme"), rootDir = root)

        assertEquals(
            setOf(listOf("T12", "java.lang.Class.forName0"), listOf("", "x")),
            lines(mapDir, CoverageDecoder.JDK_INTERNALS_FILE).map { it.drop(1) }.toSet(),
        )
        assertEquals(emptyList(), lines(mapDir, AgentContract.FIRST_TOUCH_FILE).filter { it.last() == AgentContract.FIRST_TOUCH_ANY })
    }

    @Test
    fun `each listing is kept by its kind at its first record, relative to the root`(@TempDir mapDir: File, @TempDir root: File, @TempDir elsewhere: File) {
        worker(
            mapDir, "1", 3, *started,
            Tsv.join("2", AgentContract.TOUCH_LISTED, File(root, "build/classes/a").path),
            Tsv.join("3", AgentContract.TOUCH_LISTED, File(root, "build/classes/a").path),
            Tsv.join("2", AgentContract.TOUCH_LISTED, root.path),
            Tsv.join("2", AgentContract.TOUCH_LISTED_ARCHIVE, File(root, "build/libs/own.jar").path),
            Tsv.join("3", AgentContract.TOUCH_LISTED_ARCHIVE, File(elsewhere, "fat.jar").path),
            Tsv.join("3", AgentContract.TOUCH_RESOURCE_NAME, "com/acme/Absent.class"),
            Tsv.join("3", AgentContract.TOUCH_RESOURCE_NAME, "org/other/Absent.class"),
        )

        CoverageDecoder.decode(mapDir, listOf("com.acme"), rootDir = root)

        assertEquals(
            listOf(
                recorded,
                listOf("2", AgentContract.LISTING_DIRECTORY, "build/classes/a"),
                listOf("2", AgentContract.LISTING_DIRECTORY, "."),
                listOf("2", AgentContract.LISTING_ARCHIVE, "build/libs/own.jar"),
                listOf("3", AgentContract.LISTING_ARCHIVE, File(elsewhere, "fat.jar").path.replace(File.separatorChar, '/')),
                listOf("3", AgentContract.LISTING_NAME, "com/acme/Absent.class"),
            ).sortedBy { it.toString() },
            rows(mapDir),
        )
    }

    @Test
    fun `no listing touches a class or a file, so selection reads the map as before`(@TempDir plain: File, @TempDir listing: File, @TempDir root: File) {
        val touched = Tsv.join("2", AgentContract.TOUCH_LOADED, "com.acme.C2")
        worker(plain, "1", 3, started[0], touched)
        worker(
            listing, "1", 3, *started, touched,
            Tsv.join("2", AgentContract.TOUCH_LISTED, File(root, "a").path),
            Tsv.join("2", AgentContract.TOUCH_LISTED, AgentContract.FIRST_TOUCH_ANY),
            Tsv.join("2", AgentContract.TOUCH_LISTED_ARCHIVE, File(root, "own.jar").path),
            Tsv.join("2", AgentContract.TOUCH_RESOURCE_NAME, "com/acme/Absent.class"),
            Tsv.join("3", AgentContract.TOUCH_LISTINGS_LOST, "a listing could not be recorded"),
        )
        for (mapDir in listOf(plain, listing)) CoverageDecoder.decode(mapDir, listOf("com.acme"), rootDir = root, jarModules = emptyMap())

        for (file in MapProvenance.DIGESTED - AgentContract.LISTING_TOUCH_FILE) {
            val without = File(plain, file).takeIf(File::isFile)?.readText()?.replace(Regex("(?m)^[0-9a-f]{8}/"), "run/")
            val with = File(listing, file).takeIf(File::isFile)?.readText()?.replace(Regex("(?m)^[0-9a-f]{8}/"), "run/")
            assertEquals(without, with, file)
        }
    }

    @Test
    fun `an unplaced directory is every directory, and what went unobserved is every listing`(@TempDir mapDir: File, @TempDir root: File) {
        worker(
            mapDir, "1", 3, *started,
            Tsv.join("1", AgentContract.TOUCH_LISTED, AgentContract.FIRST_TOUCH_ANY),
            Tsv.join("2", AgentContract.TOUCH_LISTINGS_LOST, "a listing could not be recorded"),
        )
        CoverageDecoder.decode(mapDir, listOf("com.acme"), rootDir = root)

        val first = listOf("1", AgentContract.LISTING_DIRECTORY, AgentContract.FIRST_TOUCH_ANY)
        val lost = everything(2).filterNot { it[1] == AgentContract.LISTING_DIRECTORY }
        assertEquals((lost + listOf(first, recorded)).sortedBy { it.toString() }, rows(mapDir))
    }

    @Test
    fun `whatever touches every class lists everything from there`(@TempDir mapDir: File, @TempDir root: File) {
        worker(mapDir, "1", 3, *started, Tsv.join("3", AgentContract.TOUCH_ALL, "a child process was started"))
        CoverageDecoder.decode(mapDir, listOf("com.acme"), rootDir = root)

        assertEquals((everything(3) + listOf(recorded)).sortedBy { it.toString() }, rows(mapDir))
    }

    @Test
    fun `a jar opened by other zip code is an archive listed`(@TempDir mapDir: File, @TempDir root: File) {
        val jar = File(root, "own.jar").apply {
            java.util.zip.ZipOutputStream(outputStream()).use { it.putNextEntry(java.util.zip.ZipEntry("a/A.class")); it.closeEntry() }
        }
        worker(mapDir, "1", 3, *started, Tsv.join("2", AgentContract.TOUCH_JAR, jar.path))
        CoverageDecoder.decode(mapDir, listOf("com.acme"), rootDir = root)

        assertEquals(listOf(recorded, listOf("2", AgentContract.LISTING_ARCHIVE, "own.jar")).sortedBy { it.toString() }, rows(mapDir))
    }

    @Test
    fun `a library jar from outside the root opened by other zip code is no archive listed`(@TempDir mapDir: File, @TempDir root: File, @TempDir elsewhere: File) {
        val (library, named) = listOf(File(elsewhere, "library.jar"), File(root, "sibling.jar")).onEach { jar ->
            java.util.zip.ZipOutputStream(jar.outputStream()).use { it.putNextEntry(java.util.zip.ZipEntry("a/A.class")); it.closeEntry() }
        }
        worker(mapDir, "1", 3, *started, Tsv.join("2", AgentContract.TOUCH_JAR, library.path), Tsv.join("2", AgentContract.TOUCH_JAR, named.path))
        CoverageDecoder.decode(mapDir, listOf("com.acme"), rootDir = root, jarModules = listOf(library, named).associate { it.path to it.name })

        assertEquals(listOf(recorded, listOf("2", AgentContract.LISTING_ARCHIVE, "sibling.jar")).sortedBy { it.toString() }, rows(mapDir))
    }

    @Test
    fun `without a root, or in a later plan of the same JVM, everything was listed from the start`(@TempDir rootless: File, @TempDir later: File, @TempDir root: File) {
        worker(rootless, "1", 2, *started, Tsv.join("2", AgentContract.TOUCH_LISTED, "/a"))
        CoverageDecoder.decode(rootless, listOf("com.acme"))
        assertEquals(everything(0), rows(rootless))

        worker(later, "1${AgentContract.PLAN_DIR_SUFFIX}2", 2, Tsv.join("1", AgentContract.TOUCH_PLAN_STARTED, ""))
        CoverageDecoder.decode(later, listOf("com.acme"), rootDir = root)
        assertEquals(everything(0), rows(later))
    }

    @Test
    fun `a JVM that did not record its listings has no recorded row`(@TempDir mapDir: File, @TempDir root: File) {
        worker(mapDir, "1", 2, started[0])
        CoverageDecoder.decode(mapDir, listOf("com.acme"), rootDir = root)

        assertEquals(emptyList(), rows(mapDir))
    }

    @Test
    fun `a retained JVM's listings survive a capture that does not date the map, and one that does drops them`(@TempDir mapDir: File, @TempDir root: File) {
        worker(mapDir, "1", 2, *started, Tsv.join("2", AgentContract.TOUCH_LISTED, File(root, "a").path))
        CoverageDecoder.decode(mapDir, listOf("com.acme"), rootDir = root, datesTheMap = true)
        val first = lines(mapDir)

        CoverageDecoder.recordsDir(mapDir).deleteRecursively()
        worker(mapDir, "9", 1, *started)
        CoverageDecoder.decode(mapDir, listOf("com.acme"), selecting = true, rootDir = root)
        assertEquals(first.toSet(), lines(mapDir).filterNot { it[0].endsWith("worker-9") }.toSet())
        assertEquals(1, lines(mapDir).count { it[0].endsWith("worker-9") })

        CoverageDecoder.decode(mapDir, listOf("com.acme"), rootDir = root, datesTheMap = true)
        assertEquals(1, lines(mapDir).size)
    }
}
