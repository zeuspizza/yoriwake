package io.github.zeuspizza.yoriwake.agent

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.writeSoloOrder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The agent attached to a JVM through its premain, as a host attaches it: what premain installs
 * from the command line, and what that does to the JVM's records and to plain JUnit 4 selection.
 *
 * Each scenario runs in a JVM of its own, with no JUnit Platform on its class path. The build's
 * coverage agent, when it passes one, starts first, so a capture takes its execution data as a
 * host's capture takes JaCoCo's; those records are copied where the build's coverage reads them.
 */
class PremainCaptureTest {

    @TempDir
    lateinit var dir: File

    private var runs = 0

    /** One JVM's working directory, and where its records and loaded file go when it is told to write them. */
    private class Run(val home: File) {
        val records = File(home, "records")
        val loaded = File(home, "loaded")
        var output = ""
    }

    private fun nextRun() = Run(File(dir, "run-${runs++}").apply { mkdirs() })

    /** Runs one scenario of the premain script, the agent attached, with these system properties. */
    private fun premain(
        vararg args: String,
        run: Run = nextRun(),
        properties: List<String> = emptyList(),
        coverage: Boolean = true,
        jvmArgs: List<String> = emptyList(),
        /** The coverage agent starts after ours, as it does under Gradle. */
        coverageLast: Boolean = false,
    ): Run {
        val coverageAgent = System.getProperty("yoriwake.script.coverageAgent")?.takeIf { coverage }
        val command = listOf(File(System.getProperty("java.home"), "bin/java").path) + listOfNotNull(coverageAgent.takeUnless { coverageLast }) + jvmArgs +
            listOf(
                "-javaagent:" + System.getProperty("yoriwake.script.premainAgent"),
            ) + listOfNotNull(coverageAgent.takeIf { coverageLast }) +
            listOf(
                "-cp", System.getProperty("yoriwake.script.classpath.plain"),
                "-Dorg.gradle.test.worker=7",
            ) + properties.map { "-D$it" } +
            listOf("io.github.zeuspizza.yoriwake.capturescript.PremainScript") + args
        val process = ProcessBuilder(command).directory(run.home).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS)) { "the premain JVM did not exit:\n$output" }
        check(process.exitValue() == 0) { "the premain JVM failed:\n$output" }
        run.output = output
        val copyTo = System.getProperty("yoriwake.script.premainRecords")
        if (coverageAgent != null && copyTo != null) {
            for (blob in run.records.walk().filter { it.name.endsWith(".exec") }) {
                blob.copyTo(File(copyTo, "${process.pid()}-${blob.parentFile.name}-${blob.name}"))
            }
        }
        return run
    }

    private fun capturing(run: Run, root: File) = listOf(
        "${AgentContract.RECORDS_DIR_PROPERTY}=${run.records}",
        "${AgentContract.CAPTURE_ROOT_PROPERTY}=$root",
    )

    /**
     * A capturing run that reads [file] inside its one test, with or without the coverage agent. No
     * loaded file: it is written by a shutdown hook beside the one that takes the last record, and
     * its read of every loaded class lands in that record or not, as the two hooks race.
     */
    private fun reading(file: File, root: File, coverage: Boolean, vararg properties: String): Run {
        val run = nextRun()
        return premain("read", file.path, run = run, properties = capturing(run, root) + properties, coverage = coverage)
    }

    /**
     * Each record's outcome and id, the touches filed under it that say what the tests read or that
     * not everything was seen, and whether the plan completed: what the coverage agent's presence
     * must not change.
     */
    private fun observed(run: Run): List<String> {
        val worker = File(run.records, "${AgentContract.WORKER_DIR_PREFIX}7")
        val touches = File(worker, AgentContract.TOUCHES_FILE).readLines()
            .map { it.split('\t', limit = 3) }
            .filter { it.size == 3 }
            .filter {
                it[1] == AgentContract.TOUCH_RESOURCE || it[1] == AgentContract.TOUCH_ALL ||
                    it[1] == AgentContract.TOUCH_LOOKUP && it[2] == AgentContract.FIRST_TOUCH_ANY
            }
            // Fields are escaped, so a Windows path's backslashes read doubled until unescaped.
            .groupBy({ it[0] }, { "    ${it[1]} ${Tsv.unescape(it[2])}" })
        val out = mutableListOf<String>()
        for (row in File(worker, AgentContract.INDEX_FILE).readLines().filter { it.isNotEmpty() }) {
            val columns = row.split('\t', limit = 5)
            out += "${columns[3]} ${columns[4]}"
            out += touches[columns[0]].orEmpty()
        }
        if (File(worker, AgentContract.PLAN_COMPLETE_FILE).isFile) out += AgentContract.PLAN_COMPLETE_FILE
        return out
    }

    private fun root(): File = File(dir, "root").apply { mkdirs() }

    @Test
    fun `a capturing JVM writes every class it loaded, sorted`() {
        val run = nextRun()
        premain("idle", run = run, properties = capturing(run, root()) + "${AgentContract.LOADED_DIR_PROPERTY}=${run.loaded}")

        val names = File(run.loaded, "${AgentContract.LOADED_WORKER_PREFIX}7${AgentContract.LOADED_WORKER_SUFFIX}")
            .readLines()
        assertEquals(names.sorted(), names)
        assertContains(names, "io.github.zeuspizza.yoriwake.capturescript.PremainScript")
        // Defined by the read hooks into java.lang, so they were installed.
        assertContains(names, "java.lang.YoriwakeReadSink")
    }

    @Test
    fun `a JVM handed no test that ends by itself is told from one that dies before its first`() {
        fun journal(script: String): List<String> {
            val run = nextRun()
            premain(script, run = run, properties = listOf("${AgentContract.MAP_DIR_PROPERTY}=${run.home}"))
            // One that ended by itself takes its empty list of failures with it.
            val lists = File(run.home, "${AgentContract.FAILURES_DIR}-").listFiles()!!.toList()
            assertEquals(if (script == "halt") listOf(0L) else emptyList(), lists.map(File::length), "$lists")
            val file = File(run.home, "${AgentContract.RAW_DIR}/${AgentContract.OUTCOMES_DIR}").listFiles()!!.single()
            assertTrue(file.name.endsWith(AgentContract.JOURNAL_SUFFIX), file.name)
            return file.readLines().map { it.substringBefore('\t') }
        }

        assertEquals(listOf(AgentContract.JOURNAL_JVM, AgentContract.JOURNAL_EXIT), journal("idle"))
        assertEquals(listOf(AgentContract.JOURNAL_JVM), journal("halt"))
    }

    @Test
    fun `a JVM given no loaded directory writes no loaded file`() {
        val root = root()
        val run = reading(File(root, "fixture.txt").apply { writeText("x") }, root, coverage = true)

        // It captured, and wrote no loaded file anywhere beneath its working directory.
        assertTrue(File(run.records, "${AgentContract.WORKER_DIR_PREFIX}7").isDirectory)
        val loadedFiles = run.home.walk().filter { it.name.startsWith(AgentContract.LOADED_WORKER_PREFIX) }.toList()
        assertEquals(emptyList(), loadedFiles)
    }

    @Test
    fun `a JVM whose list of inner directories is missing says it did not see everything`() {
        val root = root()
        val file = File(root, "fixture.txt").apply { writeText("x") }
        val seen = observed(reading(file, root, coverage = true, "${AgentContract.INNER_DIRECTORIES_PROPERTY}=${File(dir, "missing.tsv")}"))
        assertTrue(seen.any { "aliasReadsStrict" in it && it.trim().startsWith(AgentContract.TOUCH_ALL) }, seen.joinToString("\n"))
    }

    @Test
    fun `every hook installs on this JDK, and a file the test reads is recorded`() {
        val root = root()
        val file = File(root, "fixture.txt").apply { writeText("x") }

        val measured = observed(reading(file, root, coverage = true))
        val bare = observed(reading(file, root, coverage = false))

        assertEquals(bare, measured)
        val test = measured.indexOf("SUCCESSFUL [engine:junit4]/[class:com.acme.ReadTest]/[method:reads]")
        assertTrue(test >= 0, measured.joinToString("\n"))
        val filedUnderTest = measured.drop(test + 1).takeWhile { it.startsWith("    ") }
        assertTrue(
            filedUnderTest.any { it == "    resource ${file.absolutePath}" || it == "    resource ${file.canonicalPath}" },
            measured.joinToString("\n"),
        )
        assertFalse(measured.any { it.startsWith("    ${AgentContract.TOUCH_ALL} ") }, measured.joinToString("\n"))
        assertFalse(measured.any { it.startsWith("    ${AgentContract.TOUCH_LOOKUP} ") }, measured.joinToString("\n"))
    }

    @Test
    fun `each way of listing a directory or a jar, or asking for a class file, is recorded under its test`() {
        val root = root()
        val directories = listOf(
            "file-list", "file-listFiles", "files-list", "files-walk", "directory-stream", "file-url",
        )
        directories.forEach { File(root, it).mkdirs() }
        val jars = listOf("jar-entries", "jar-size")
        for (way in jars) {
            java.util.zip.ZipOutputStream(File(root, "$way.jar").outputStream()).use {
                it.putNextEntry(java.util.zip.ZipEntry("a/A.class"))
                it.closeEntry()
            }
        }
        val names = mapOf(
            "get-resource" to "a/GetResource.class", "get-resources" to "a/GetResources.class",
            "find-in-module" to "a/FindInModule.class",
            "child-first" to "a/ChildFirst.class", "child-first-all" to "a/ChildFirstAll.class",
            "module-resource" to "a/ModuleResource.class", "module-stream" to "a/ModuleStream.class",
            "reader-find" to "a/ReaderFind.class", "reader-open" to "a/ReaderOpen.class", "reader-read" to "a/ReaderRead.class",
        )
        File(root, "exploded").mkdirs()
        File(root, "exploded/module-info.class").writeBytes(
            ClassWriter(0).apply {
                visit(Opcodes.V11, Opcodes.ACC_MODULE, "module-info", null, null, null)
                visitModule("exploded", 0, null).run {
                    visitRequire("java.base", Opcodes.ACC_MANDATED, null)
                    visitEnd()
                }
                visitEnd()
            }.toByteArray(),
        )
        val run = nextRun()
        premain("list", root.path, run = run, properties = capturing(run, root), coverage = false)

        val worker = File(run.records, "${AgentContract.WORKER_DIR_PREFIX}7")
        val touches = File(worker, AgentContract.TOUCHES_FILE).readLines().map(Tsv::split).filter { it.size == 3 }
        val sequences = File(worker, AgentContract.INDEX_FILE).readLines().filter { it.isNotEmpty() }.map(Tsv::split)
            .associate { it[4].substringAfterLast("[method:").removeSuffix("]") to it[0] }
        val under = { way: String, kind: String -> touches.filter { it[0] == sequences[way] && it[1] == kind }.map { it[2] } }

        assertEquals(1, touches.count { it[1] == AgentContract.TOUCH_LISTINGS_RECORDED }, "every listing hook is in place")
        for (way in directories) {
            assertTrue(under(way, AgentContract.TOUCH_LISTED).any { File(it).name == way }, "$way: $touches")
        }
        for (way in jars) {
            assertTrue(under(way, AgentContract.TOUCH_LISTED_ARCHIVE).any { File(it).name == "$way.jar" }, "$way: $touches")
        }
        for ((way, name) in names) assertContains(under(way, AgentContract.TOUCH_RESOURCE_NAME), name)
        assertEquals(
            if ("listed through a handle" in run.output) listOf(AgentContract.FIRST_TOUCH_ANY) else emptyList(),
            under("through-handle", AgentContract.TOUCH_LISTED).filter { it == AgentContract.FIRST_TOUCH_ANY },
            "the platforms whose directory streams are secure list relative to a handle",
        )
        assertEquals(
            if ("listed through a handle" in run.output) listOf("a file was opened by its name in a directory held open") else emptyList(),
            under("open-through-handle", AgentContract.TOUCH_ALL),
        )
        assertFalse(touches.any { it[1] == AgentContract.TOUCH_LISTINGS_LOST }, touches.toString())
    }

    /** The ways the script asks after a file, written out so that a hook gone from the agent's table fails here. */
    private val queryWays = listOf(
        "File.exists", "File.length", "File.lastModified", "File.isFile", "File.isDirectory", "File.isHidden",
        "File.canRead", "File.canWrite", "File.canExecute", "Files.size", "Files.exists", "Files.notExists",
        "Files.isRegularFile", "Files.isDirectory", "Files.isSymbolicLink", "Files.isHidden",
        "Files.isReadable", "Files.isWritable", "Files.isExecutable", "Files.getLastModifiedTime",
        "Files.getOwner", "Files.getPosixFilePermissions", "Files.getAttribute", "Files.readAttributes",
        "Files.getFileAttributeView", "Files.readAttributes-class", "provider", "reflected",
    )

    /** What each way of [PremainScript]'s queries touched, by the way's name, with the strict property set or not. */
    private fun queried(root: File, strict: Boolean): Map<String, List<String>> {
        val run = nextRun()
        val asked = capturing(run, root) + listOf("${AgentContract.ATTRIBUTE_READS_STRICT_PROPERTY}=true").filter { strict }
        premain("query", root.path, run = run, properties = asked, coverage = false)
        val worker = File(run.records, "${AgentContract.WORKER_DIR_PREFIX}7")
        val touches = File(worker, AgentContract.TOUCHES_FILE).readLines().map(Tsv::split).filter { it.size == 3 }
        assertFalse(touches.any { it[1] == AgentContract.TOUCH_ALL }, touches.toString())
        return File(worker, AgentContract.INDEX_FILE).readLines().filter { it.isNotEmpty() }.map(Tsv::split)
            .filter { "[method:" in it[4] }.associate { row ->
                row[4].substringAfterLast("[method:").removeSuffix("]") to
                    touches.filter { it[0] == row[0] && it[1] == AgentContract.TOUCH_RESOURCE }.map { File(it[2]).name }
            }
    }

    @Test
    fun `each query of a file's attributes is a read under its test when asked for, and none the JDK makes itself`() {
        val root = root()
        val ways = queryWays
        ways.forEach { File(root, it).writeText("x") }
        File(root, "classes/a").mkdirs()
        File(root, "classes/a/there.txt").writeText("x")

        val strict = queried(root, strict = true)
        for (way in ways) assertContains(strict.getValue(way), way)
        assertFalse("there.txt" in strict.getValue("jdk"), strict.toString())

        assertEquals(emptyList(), queried(root, strict = false).values.flatten())
    }

    /** What each way of the internals script was recorded as, by the way's name: {kind, value} pairs. */
    private fun intoTheJdk(strict: Boolean): Map<String, List<Pair<String, String>>> {
        val run = nextRun()
        val asked = capturing(run, root()) + listOf("${AgentContract.JDK_INTERNALS_STRICT_PROPERTY}=true").filter { strict }
        val open = listOf("java.lang", "java.lang.invoke", "java.security", "jdk.internal.loader").flatMap { listOf("--add-opens", "java.base/$it=ALL-UNNAMED") }
        premain("internals", run = run, properties = asked, coverage = false, jvmArgs = open)
        val worker = File(run.records, "${AgentContract.WORKER_DIR_PREFIX}7")
        val touches = File(worker, AgentContract.TOUCHES_FILE).readLines().map(Tsv::split).filter { it.size == 3 }
            .filter { it[1] == AgentContract.TOUCH_JDK_INTERNALS || it[1] == AgentContract.TOUCH_ALL }
        val ways = File(worker, AgentContract.INDEX_FILE).readLines().filter { it.isNotEmpty() }.map(Tsv::split)
            .associate { it[0] to it[4].substringAfterLast("[method:").removeSuffix("]") }
        return touches.groupBy({ ways[it[0]] ?: it[0] }, { it[1] to it[2] })
    }

    @Test
    fun `the coverage agent's own class in the JDK is no reach, started before the agent or after it`() {
        for (last in listOf(false, true)) {
            val run = nextRun()
            premain(
                "read", File(root(), "fixture.txt").apply { writeText("x") }.path, run = run, coverageLast = last,
                properties = capturing(run, root()) + "${AgentContract.JDK_INTERNALS_STRICT_PROPERTY}=true",
            )
            val touches = File(run.records, "${AgentContract.WORKER_DIR_PREFIX}7/${AgentContract.TOUCHES_FILE}")
            assertContains(touches.readText(), "fixture.txt")
            assertFalse(AgentContract.TOUCH_JDK_INTERNALS in touches.readText(), "last: $last")
        }
    }

    @Test
    fun `being let into the JDK's loading internals is recorded under its test, and touches every class when asked to`() {
        val reached = mapOf(
            "native-lookup" to "java.lang.Class.forName0",
            "protected-load" to "java.lang.ClassLoader.loadClass",
            "array" to "java.lang.ClassLoader.findClass",
            "library" to "java.lang.Runtime.loadLibrary0",
            "loader-package" to "jdk.internal.loader.BootLoader.loadClassOrNull",
            "trusted-lookup" to "java.lang.invoke.MethodHandles\$Lookup.IMPL_LOOKUP",
            "private-lookup" to "a private lookup in java.lang.ClassLoader",
            "package-lookup" to "a private lookup in java.lang.Object",
            "defined-by-lookup" to "a class defined into the JDK, java.lang.YoriwakeByLookup",
            "defined-by-proxy" to "a class defined into the JDK, java.lang.YoriwakeByProxy",
            "defined-by-platform" to "a class defined into the JDK, jdk.internal.util.YoriwakeByLoader",
            "defined-by-platform-proxy" to "a class defined into the JDK, jdk.internal.util.YoriwakeByBoth",
            "defined-by-secure" to "a class defined into the JDK, jdk.internal.util.YoriwakeBySecure",
        )
        val evidence = reached.mapValues { listOf(AgentContract.TOUCH_JDK_INTERNALS to it.value) }
        assertEquals(evidence, intoTheJdk(strict = false), "and nothing for what the script names none-*")
        assertEquals(
            evidence.mapValues { (_, touches) ->
                touches + (AgentContract.TOUCH_ALL to "the JDK's class-loading internals were reached under jdkInternalsStrict: ${touches.single().second}")
            },
            intoTheJdk(strict = true),
        )
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `a directory listed again once a link into the root has its name is recorded, however the link got there`() {
        val root = root()
        for (way in listOf("linked", "copied", "moved", "renamed")) {
            File(root, way).mkdirs()
            val run = nextRun()
            premain("relist", root.path, way, run = run, properties = capturing(run, root), coverage = false)

            val touches = File(run.records, "${AgentContract.WORKER_DIR_PREFIX}7/${AgentContract.TOUCHES_FILE}").readLines()
                .map(Tsv::split).filter { it.size == 3 && it[1] == AgentContract.TOUCH_LISTED }.map { it[2] }
            assertEquals(listOf(File(root, way).absolutePath), touches, way)
        }
    }

    @Test
    fun `the system properties a test reads are recorded by name, and none the JDK reads for itself`() {
        val run = nextRun()
        premain("properties", run = run, properties = capturing(run, root()))

        val names = File(run.records, "${AgentContract.WORKER_DIR_PREFIX}7/${AgentContract.PROPERTY_READS_FILE}")
            .readLines().map(Tsv::unescape)
        // Integer.getInteger, Long.getLong and Boolean.getBoolean reach getProperty from a JDK class.
        for (name in listOf("a.b", "c.d", "n", "l", "f", AgentContract.PROPERTY_READ_WHOLE)) {
            assertContains(names, name)
        }
        assertFalse("javax.xml.parsers.DocumentBuilderFactory" in names, names.toString())
        assertFalse("before.plan" in names, names.toString())
        // Read by the JDK while the JVM started, and by the agent for its own settings.
        assertFalse("java.home" in names, names.toString())
        assertFalse(names.any { it.startsWith("yoriwake.") }, names.toString())
        assertEquals(names.sorted(), names)
    }

    @Test
    fun `a default file-system provider that is not the JDK's makes every class touched`() {
        val root = root()
        val file = File(root, "fixture.txt").apply { writeText("x") }
        val provider = "java.nio.file.spi.DefaultFileSystemProvider=io.github.zeuspizza.yoriwake.capturescript.ForeignProvider"

        val measured = observed(reading(file, root, coverage = true, provider))
        val bare = observed(reading(file, root, coverage = false, provider))

        assertEquals(bare, measured)
        // Filed under the first record: from the JVM's start on, every class counts as touched.
        assertEquals(
            "    ${AgentContract.TOUCH_ALL} the default file-system provider is not the JDK's own: " +
                "io.github.zeuspizza.yoriwake.capturescript.ForeignProvider",
            measured[1],
            measured.joinToString("\n"),
        )
    }

    @Test
    fun `reading a class's annotations records no read or lookup of its class files`() {
        val fixture = "io/github/zeuspizza/yoriwake/capturescript/AnnotatedFixture.class"
        // The capture root is the directory the fixture's class files are read from, so a read of
        // one would be recorded.
        val classes = System.getProperty("yoriwake.script.classpath.plain").split(File.pathSeparator)
            .map(::File).first { File(it, fixture).isFile }
        val run = nextRun()
        premain("annotations", run = run, properties = capturing(run, classes))

        assertContains(run.output, "AnnotatedFixture\$" + "Container")
        val touches = File(run.records, "${AgentContract.WORKER_DIR_PREFIX}7/${AgentContract.TOUCHES_FILE}").readLines()
            .filter { "capturescript/Annotated" in Tsv.unescape(it).replace('.', '/') }
        assertEquals(emptyList(), touches)
    }

    private val judged = "io.github.zeuspizza.yoriwake.capturescript.JudgedClasses"
    private val alpha = "$judged\$AlphaTest"
    private val beta = "$judged\$BetaTest"
    private val parameterized = "$judged\$ParameterizedAlphaTest"

    /** A map in which Alpha's test covers Alpha and Beta's covers Beta, and a run selecting against Beta's change. */
    private fun selecting(vararg extra: String): Pair<File, List<String>> {
        val map = File(dir, "map").apply { mkdirs() }
        File(map, AgentContract.COVERAGE_FILE).writeText(
            "SUCCESSFUL\t1000000\tcom.acme.Alpha\t[engine:junit4]/[class:$alpha]/[method:a]\n" +
                "SUCCESSFUL\t1000000\tcom.acme.Beta\t[engine:junit4]/[class:$beta]/[method:b]\n",
        )
        writeSoloOrder(map)
        File(map, "schema-version").writeText("${AgentContract.MAP_SCHEMA_VERSION}\n")
        return map to listOf(
            "${AgentContract.MAP_DIR_PROPERTY}=$map",
            "${AgentContract.CHANGED_CLASSES_PROPERTY}=com.acme.Beta",
            "${AgentContract.SELECT_PROPERTY}=true",
            "${AgentContract.NARROW_PLAIN_RUNNERS_PROPERTY}=${AgentContract.NARROW_PLAIN_JUNIT4}",
        ) + extra
    }

    private fun ran(run: Run) = run.output.lines().filter { it.startsWith("ran ") }.map { it.removePrefix("ran ") }.toSet()

    private fun decisions(map: File) = File(map, AgentContract.DECISIONS_FILE).readLines()

    @Test
    fun `a selecting run leaves out what misses the change and keeps the rest`() {
        val (map, properties) = selecting()

        val run = premain("execute", alpha, beta, parameterized, properties = properties)

        assertEquals(setOf(beta, parameterized), ran(run), run.output)
        val lines = decisions(map)
        assertContains(lines, "#!${AgentContract.PLAIN_FILTER_NOTE}\t${AgentContract.PLAIN_FILTER_HOOKED}")
        assertContains(lines, "#!${AgentContract.CLASS_RUNS_WHOLE_NOTE}\t${AgentContract.CLASS_RUNS_WHOLE_JUNIT4_RUNNER}=1")
        val rows = lines.filter { !it.startsWith("#") }
            .associate { it.split("\t").let { cells -> cells[0] to cells[2] } }
        assertEquals("SKIPPED", rows["[engine:junit4]/[class:$alpha]/[method:a]"], lines.joinToString("\n"))
        assertEquals("REACHES_CHANGE", rows["[engine:junit4]/[class:$beta]/[method:b]"])
        assertEquals("CLASS_RUNS_WHOLE", rows["[engine:junit4]/[class:$parameterized]/[method:p[0]]"])
        // An ignored test never runs and is never recorded, so it is not judged.
        assertFalse("[engine:junit4]/[class:$alpha]/[method:ignored]" in rows)
        assertContains(run.output, "[yoriwake] plain JUnit 4 selects whole classes: 1 left out; " +
            "1 ran whole (${AgentContract.CLASS_RUNS_WHOLE_JUNIT4_RUNNER}, first $parameterized)")
    }

    @Test
    fun `a runner that fails to describe itself runs, and the note says unsupported`() {
        val (map, properties) = selecting()
        val undescribable = "$judged\$UndescribableTest"

        val run = premain("execute", undescribable, properties = properties)

        assertEquals(setOf(undescribable), ran(run), run.output)
        assertContains(run.output, "[yoriwake] plain JUnit 4 selection failed, so the class runs: ")
        assertContains(decisions(map), "#!${AgentContract.PLAIN_FILTER_NOTE}\t${AgentContract.PLAIN_FILTER_UNSUPPORTED}")
    }

    @Test
    fun `an observing run leaves nothing out but records what it would have`() {
        val (map, properties) = selecting("${AgentContract.OBSERVE_PROPERTY}=true")

        val run = premain("execute", alpha, beta, properties = properties)

        assertEquals(setOf(alpha, beta), ran(run), run.output)
        val lines = decisions(map)
        assertContains(lines, "#!${AgentContract.PLAIN_FILTER_NOTE}\t${AgentContract.PLAIN_FILTER_HOOKED}")
        assertTrue(
            lines.any {
                it.startsWith("${AgentContract.OBSERVATION_LINE_PREFIX}[engine:junit4]/[class:$alpha]/[method:a]\t") &&
                    it.endsWith("\tSKIPPED")
            },
            lines.joinToString("\n"),
        )
        assertFalse("selects whole classes" in run.output, run.output)
    }

    @Test
    fun `with no executor rewritten the note says unhooked`() {
        val (map, properties) = selecting()

        premain("idle", properties = properties)

        assertContains(decisions(map), "#!${AgentContract.PLAIN_FILTER_NOTE}\t${AgentContract.PLAIN_FILTER_UNHOOKED}")
    }
}
