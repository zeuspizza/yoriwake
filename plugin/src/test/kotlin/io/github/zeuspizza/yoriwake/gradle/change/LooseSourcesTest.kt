package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore.Protection
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What `looseSourcesUnread` leaves out: a tracked class source in no source set that no class or build
 * script names, judged in a real repository.
 */
class LooseSourcesTest {

    private val script = ".jbang/Launcher.java"

    private fun git(root: File, vararg arguments: String): String {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(root).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
        return output.trim()
    }

    private fun write(root: File, path: String, text: String = "x") = File(root, path).apply { parentFile.mkdirs() }.writeText(text)

    /** A build of the root and `app`, whose scripts name neither [script] nor its directory, with [paths] tracked. */
    private fun repository(root: File, vararg paths: String = arrayOf(script)): File = root.also {
        write(it, "settings.gradle.kts", "include(\"app\")\n")
        write(it, "build.gradle.kts", "group = \"dev.jbang\"\n")
        write(it, "app/build.gradle.kts", "spotless { java { target(\"**/*.java\") } }\n")
        paths.forEach { path -> write(it, path) }
        git(it, "init", "-q")
        commit(it)
    }

    private fun commit(root: File): String {
        git(root, "add", "-f", ".")
        git(root, "commit", "-q", "--allow-empty", "-m", "c")
        return git(root, "rev-parse", "HEAD")
    }

    /** A map whose one test JVM read [reads]; null for one whose reads went unrecorded. */
    private fun map(root: File, reads: List<String>?, listed: List<String>? = emptyList()): File =
        File(root, ".gradle/map").apply {
            deleteRecursively()
            mkdirs()
            File(this, AgentContract.COVERAGE_FILE).writeText("SUCCESSFUL\t1\tdev.T\tdev.T#t\n")
            File(this, AgentContract.POSITIONS_FILE).writeText("run/w1\t1\tdev.T#t\n")
            File(this, AgentContract.FIRST_TOUCH_FILE).writeText("")
            File(this, AgentContract.NAMED_TOUCH_FILE).writeText("")
            File(this, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("${AgentContract.MAP_SCHEMA_VERSION}")
            File(this, AgentContract.RESOURCE_TOUCH_FILE).writeText(
                if (reads == null) "" else "run/w1\t0\trecorded\tsources\n" + reads.joinToString("") { "run/w1\t1\tread\t$it\n" },
            )
            File(this, AgentContract.LISTING_TOUCH_FILE).writeText(
                if (listed == null) "" else "run/w1\t0\t${AgentContract.LISTINGS_RECORDED}\t\n" +
                    listed.joinToString("") { "run/w1\t1\t${AgentContract.LISTING_DIRECTORY}\t$it\n" },
            )
        }

    private val projects = mapOf("" to ":", "app" to ":app")

    private fun sources(
        root: File,
        dirs: List<File> = listOf(File(root, "app/src/main/java")),
        unreported: Set<String> = emptySet(),
        included: List<String>? = emptyList(),
        poms: List<File>? = null,
        notReadByTests: List<String> = emptyList(),
        projects: Map<String, String> = this.projects,
        buildFiles: Map<String, String> = mapOf(":" to "build.gradle.kts", ":app" to "app/build.gradle.kts"),
    ) = LooseSources(dirs, projects, buildFiles, unreported, included, poms, notReadByTests)

    private fun applied(
        root: File,
        changed: List<String> = listOf(script),
        sources: LooseSources? = sources(root),
        reads: List<String>? = emptyList(),
        entries: List<String> = emptyList(),
        defaults: List<String> = emptyList(),
        bases: List<String> = listOf("HEAD"),
        named: Set<String> = emptySet(),
        taskInputs: List<String> = emptyList(),
        outside: Set<String> = emptySet(),
        unobserved: Boolean = false,
        listed: List<String>? = emptyList(),
        letterCase: LetterCase = LetterCase.TOLD_APART,
        git: (List<String>) -> String? = { ChangeDetection.rawGit(root, it) },
    ): PathIgnore.Applied {
        val mapDir = map(root, reads, listed)
        val declaration = PathIgnore.Declaration(entries, root, emptyList(), emptyList(), outside, defaults).withLooseSources(sources)
        return PathIgnore.gated(
            PathIgnore.apply(
                changed, declaration, { emptyList() },
                judged = { null },
                loose = { sources?.judge(root, bases, it, mapDir, git, letterCase = letterCase).orEmpty() },
            ) { candidates -> candidates.filterTo(mutableSetOf()) { it in named } },
            { PathIgnore.recordsEveryJvm(mapDir) },
            { taskInputs },
            { unobserved },
        )
    }

    private fun assertLeftOut(applied: PathIgnore.Applied, path: String = script, case: String = path) {
        assertEquals(listOf("default:loose-source"), applied.ignored.filter { it.path == path }.map { it.label }, case)
        assertTrue(path !in applied.kept, case)
    }

    /** [path] stays, by [protection]; null for one the entry does not match at all. */
    private fun assertStays(applied: PathIgnore.Applied, protection: Protection?, path: String = script, case: String = path) {
        assertTrue(path in applied.kept, case)
        assertEquals(listOfNotNull(protection), applied.notIgnored.filter { it.path == path }.map { it.protection }, case)
    }

    @Test
    fun `a tracked source of each language in no source set is left out, and a script or another file is not`(@TempDir root: File) {
        val sources = listOf(script, ".jbang/A.kt", ".jbang/B.groovy", ".jbang/C.scala")
        val others = listOf(".jbang/run.kts", ".jbang/notes.txt")
        repository(root, *(sources + others).toTypedArray())
        val applied = applied(root, sources + others)
        sources.forEach { assertLeftOut(applied, it) }
        others.forEach { assertStays(applied, null, it) }
    }

    @Test
    fun `a file under a source directory or any src directory stays`(@TempDir root: File) {
        val listed = "tools/gen/A.java"
        val inSrc = "scripts/src/B.java"
        repository(root, listed, inSrc)
        assertLeftOut(applied(root, listOf(listed)), listed)
        assertStays(applied(root, listOf(listed), sources(root, listOf(File(root, "tools/gen")))), null, listed)
        assertStays(applied(root, listOf(inSrc)), null, inSrc)
    }

    @Test
    fun `the root or a directory above it as a source directory leaves no file loose`(@TempDir dir: File) {
        val root = repository(File(dir, "build").apply { mkdirs() })
        assertStays(applied(root, sources = sources(root, listOf(root))), null, case = "the root")
        assertStays(applied(root, sources = sources(root, listOf(File(root, "..")))), null, case = "above it")
    }

    @Test
    fun `a source directory reached through a link keeps the files where they lie, and a link is never left out`(@TempDir root: File) {
        repository(root, script, "scripts/A.java")
        assumeTrue(runCatching { Files.createSymbolicLink(File(root, "linked").toPath(), File(root, "scripts").toPath()) }.isSuccess, "no links here")
        assertLeftOut(applied(root, listOf("scripts/A.java")), "scripts/A.java")
        assertStays(applied(root, listOf("scripts/A.java"), sources(root, listOf(File(root, "linked")))), null, "scripts/A.java")
        File(root, "scripts/A.java").delete()
        assertStays(applied(root, listOf("scripts/A.java"), sources(root, listOf(File(root, "linked")))), null, "scripts/A.java", "deleted")

        Files.createSymbolicLink(File(root, "Link.java").toPath(), File(root, script).toPath())
        commit(root)
        assertStays(applied(root, listOf("Link.java")), null, "Link.java")
    }

    @Test
    fun `a file of a project whose source directories are not all known stays, and one beside it does not`(@TempDir root: File) {
        repository(root, script, "app/scripts/A.java")
        val sources = sources(root, unreported = setOf("app"))
        assertStays(applied(root, listOf("app/scripts/A.java"), sources), null, "app/scripts/A.java")
        assertLeftOut(applied(root, sources = sources))
        assertStays(applied(root, sources = sources(root, unreported = setOf(""))), null, case = "the root project")
    }

    @Test
    fun `an untracked file stays, and one tracked in the index or at any base is left out, deleted or not`(@TempDir root: File) {
        repository(root)
        val added = ".jbang/New.java"
        write(root, added)
        assertStays(applied(root, listOf(added)), null, added)
        val without = git(root, "rev-parse", "HEAD")
        git(root, "add", added)
        assertLeftOut(applied(root, listOf(added)), added, "in the index only")
        val with = commit(root)
        git(root, "rm", "-q", "--cached", added)
        git(root, "commit", "-q", "-m", "untracked again")
        assertStays(applied(root, listOf(added), bases = listOf("HEAD", without)), null, added, "at neither base")
        assertLeftOut(applied(root, listOf(added), bases = listOf("HEAD", with)), added, "at the second base")
        File(root, added).delete()
        assertLeftOut(applied(root, listOf(added), bases = listOf(with)), added, "deleted")
    }

    @Test
    fun `below the repository's top, only the file tracked under the build's own directory counts`(@TempDir top: File) {
        val root = File(top, "build").apply { mkdirs() }
        write(root, "settings.gradle.kts", "")
        write(root, "build.gradle.kts", "")
        write(root, "tools/Own.java")
        write(top, "tools/Top.java")
        write(top, "tools/Both.java")
        write(root, "tools/Both.java")
        git(top, "init", "-q")
        commit(top)
        write(root, "tools/Top.java")
        val sources = sources(root, projects = mapOf("" to ":"), buildFiles = mapOf(":" to "build.gradle.kts"))
        assertLeftOut(applied(root, listOf("tools/Own.java"), sources), "tools/Own.java")
        assertStays(applied(root, listOf("tools/Top.java"), sources), null, "tools/Top.java")
        assertStays(applied(root, listOf("tools/Both.java"), sources), null, "tools/Both.java")
        assertStays(applied(root, listOf("tools/Own.java"), sources, outside = setOf("tools/Own.java")), Protection.OUTSIDE_ROOT, "tools/Own.java")
    }

    @Test
    fun `a file git cannot place stays`(@TempDir root: File) {
        repository(root)
        assertStays(applied(root, git = { null }), null, case = "git silent")
        assertStays(applied(root, git = { error("git failed") }), null, case = "git failing")
        assertStays(applied(root, bases = listOf("0123456789012345678901234567890123456789")), null, case = "a base git lacks")
        assertStays(applied(root, listOf("\".jbang/\\303\\251.java\"")), null, "\".jbang/\\303\\251.java\"")
    }

    @Test
    fun `a file stays when a script names it or a directory above it`(@TempDir root: File) {
        val nested = "tools/scripts/gen/A.java"
        repository(root, script, nested)
        listOf(
            script to "from(\"\$rootDir/.jbang\")", script to "file(\"Launcher.java\")", script to "file('.jbang/Launcher.java')",
            script to "// see .jbang/*.java", script to "from(\"\$rootDir\\\\.jbang\\\\\")", script to "file(\"LAUNCHER.java\")",
            nested to "file(\"scripts/gen\")", nested to "file(\"gen\")", nested to "file(\"tools\")", nested to "from(\"\$tools/A.java\")",
        ).forEach { (path, text) ->
            listOf("settings.gradle.kts", "build.gradle.kts", "app/build.gradle.kts").forEach { file ->
                val before = File(root, file).readText()
                File(root, file).writeText("$before\n$text\n")
                assertStays(applied(root, listOf(path)), Protection.NAMED_IN_BUILD, path, "$text in $file")
                File(root, file).writeText(before)
            }
        }
        listOf("dev.jbang", "my-tools", "**/*.java", "genesis", "MyLauncher.java", "Launcher.javac").forEach { text ->
            write(root, "build.gradle.kts", "x = \"$text\"\n")
            val applied = applied(root, listOf(script, nested))
            assertLeftOut(applied, script, text)
            assertLeftOut(applied, nested, text)
        }
    }

    @Test
    fun `a new file stays where a test JVM listed a directory above it, or its listings are unknown`(@TempDir root: File) {
        repository(root)
        val without = git(root, "rev-parse", "HEAD")
        val added = ".jbang/deep/New.java"
        write(root, added)
        git(root, "add", added)
        val changed = listOf(added, script)
        listOf(listOf(".jbang/deep"), listOf(".jbang"), listOf("."), listOf("*"), null).forEach { listed ->
            val applied = applied(root, changed, listed = listed)
            assertStays(applied, Protection.READ_AT_CAPTURE, added, "$listed")
            assertLeftOut(applied, script, "$listed")
        }
        assertLeftOut(applied(root, changed, listed = listOf(".jbang/deeper", "app")), added, "elsewhere")
        commit(root)
        assertLeftOut(applied(root, changed, listed = listOf(".jbang")), added, "at every base")
        assertStays(applied(root, changed, listed = listOf(".jbang"), bases = listOf("HEAD", without)), Protection.READ_AT_CAPTURE, added, "at one base")
    }

    @Test
    fun `a listing counts under another letter case where the file system ignores case`(@TempDir root: File) {
        repository(root)
        File(root, script).delete()
        val listed = listOf(".JBANG")

        assertStays(applied(root, listed = listed, letterCase = LetterCase.IGNORED), Protection.READ_AT_CAPTURE)
        assertLeftOut(applied(root, listed = listed, letterCase = LetterCase.TOLD_APART))
    }

    @Test
    fun `a deleted file stays where a test JVM listed a directory above it, or its listings are unknown`(@TempDir root: File) {
        repository(root)
        assertLeftOut(applied(root, listed = listOf(".jbang")), case = "edited, which no listing shows")
        File(root, script).delete()
        listOf(listOf(".jbang"), listOf("."), listOf("*"), null).forEach { listed ->
            assertStays(applied(root, listed = listed), Protection.READ_AT_CAPTURE, case = "$listed")
        }
        assertLeftOut(applied(root, listed = listOf("app")), case = "listed elsewhere")
    }

    @Test
    fun `a file stays when a script reaches it by a partial name or lists the root`(@TempDir root: File) {
        val generator = "tools-gen/Gen.java"
        repository(root, script, generator)
        listOf(
            script to "fileTree(\"x\") { include(\".jb*/**\") }", script to "include(\"Launch*.java\")", script to "file(\"\$name.java\")",
            script to "file(\"Launche?.java\")", generator to "file(\"\$x/tools-\$kind\")", generator to "from(\"tools-*/\")",
            generator to "from(\"\${a.b}-gen/x\")", script to "rootDir.walk()", generator to "from(rootDir)",
        ).forEach { (path, text) ->
            write(root, "build.gradle.kts", "$text\n")
            assertStays(applied(root, listOf(path)), Protection.NAMED_IN_BUILD, path, text)
        }
        listOf("\"**/*.java\"", "\".*\"", "\"\$rootDir/x\"", "\"lib-\$version.jar\"", "/** a */ x*2").forEach { text ->
            write(root, "build.gradle.kts", "$text\n")
            assertLeftOut(applied(root, listOf(script)), script, text)
        }
    }

    @Test
    fun `a file a project's own script names stays`(@TempDir root: File) {
        repository(root, "Launcher.java")
        assertLeftOut(applied(root, listOf("Launcher.java")), "Launcher.java")
        write(root, "app/build.gradle.kts", "files('Launcher.java')\n")
        assertStays(applied(root, listOf("Launcher.java")), Protection.NAMED_IN_BUILD, "Launcher.java")
    }

    @Test
    fun `gradle properties and an applied script count, and a script that cannot be told keeps every file`(@TempDir root: File) {
        repository(root)
        write(root, "app/gradle.properties", "launchers=.jbang\n")
        assertStays(applied(root), Protection.NAMED_IN_BUILD, case = "a project's property")
        write(root, "app/gradle.properties", "launchers=none\n")
        write(root, "gradle/extra.gradle.kts", "")
        write(root, "build.gradle.kts", "apply(from = \"gradle/extra.gradle.kts\")\n")
        assertLeftOut(applied(root), case = "applied, naming nothing")
        write(root, "gradle/extra.gradle.kts", "file(\".jbang\")")
        assertStays(applied(root), Protection.NAMED_IN_BUILD, case = "applied")
        write(root, "build.gradle.kts", "apply(from = where())\n")
        assertStays(applied(root), Protection.NAMED_IN_BUILD, case = "an unknown script")
        write(root, "build.gradle.kts", "")
        val unknown = sources(root, buildFiles = mapOf(":" to "build.gradle.kts"))
        assertStays(applied(root, sources = unknown), Protection.NAMED_IN_BUILD, case = "a project whose script is unknown")
        val unreadable = sources(root).judge(root, listOf("HEAD"), listOf(script), null, read = { null })
        assertEquals(mapOf<String, Protection?>(script to Protection.NAMED_IN_BUILD), unreadable)
    }

    @Test
    fun `a script that builds buildSrc or an included build counts, a convention plugin in its src does not`(@TempDir root: File) {
        repository(root)
        val sources = sources(root, included = listOf("logic"))
        write(root, "logic/src/main/kotlin/conventions.gradle.kts", "// .jbang/*.java")
        write(root, "buildSrc/src/main/groovy/conventions.gradle", "// .jbang/*.java")
        assertLeftOut(applied(root, sources = sources))
        listOf("logic/build.gradle.kts", "logic/plugins/build.gradle", "buildSrc/build.gradle.kts").forEach { script ->
            write(root, script, "sourceSets.main { java.srcDir(\"../.jbang\") }")
            assertStays(applied(root, sources = sources), Protection.NAMED_IN_BUILD, case = script)
            write(root, script, "")
        }
    }

    @Test
    fun `each script of two projects that share a directory counts`(@TempDir root: File) {
        repository(root)
        write(root, "app/other.gradle", "from(\"\$rootDir/.jbang\")")
        val sources = sources(
            root, buildFiles = mapOf(":" to "build.gradle.kts", ":app" to "app/build.gradle.kts", ":other" to "app/other.gradle"),
        )
        assertStays(applied(root, sources = sources), Protection.NAMED_IN_BUILD)
    }

    @Test
    fun `on Maven a POM that names the file or cannot be read keeps it, and a source root does`(@TempDir root: File) {
        repository(root)
        write(root, "pom.xml", "<project><artifactId>dev.jbang</artifactId></project>")
        val pom = File(root, "pom.xml")
        fun maven(poms: List<File> = listOf(pom), dirs: List<File> = emptyList()) = sources(root, dirs, poms = poms, projects = emptyMap())
        assertLeftOut(applied(root, sources = maven()))
        assertStays(applied(root, sources = maven(dirs = listOf(File(root, ".jbang")))), null)
        assertStays(applied(root, sources = maven(listOf(pom, File(root, "gone/pom.xml")))), Protection.NAMED_IN_BUILD, case = "an unread POM")
        pom.writeText("<project><!-- .jbang --></project>")
        assertStays(applied(root, sources = maven()), Protection.NAMED_IN_BUILD)
    }

    @Test
    fun `a file of an included build stays, and every file when a settings file names one this cannot tell`(@TempDir root: File) {
        repository(root, script, "logic/Tool.java")
        assertStays(applied(root, listOf("logic/Tool.java"), sources(root, included = listOf("logic"))), Protection.BUILD_FILE, "logic/Tool.java")
        assertLeftOut(applied(root, sources = sources(root, included = listOf("logic"))))
        assertStays(applied(root, sources = sources(root, included = null)), Protection.BUILD_FILE)
    }

    @Test
    fun `every protection of a default keeps the file`(@TempDir root: File) {
        repository(root, script, "gradle/Tool.java", "sample/Tool.java")
        write(root, "sample/settings.gradle.kts", "")
        assertStays(applied(root, reads = null), Protection.NO_READ_EVIDENCE)
        assertStays(applied(root, unobserved = true), Protection.NO_READ_EVIDENCE, case = "JVMs the agent cannot see")
        assertStays(applied(root, taskInputs = listOf("app/in.txt")), Protection.TASK_INPUT)
        assertStays(applied(root, named = setOf(script)), Protection.NAMED_IN_CLASSES)
        assertStays(applied(root, listOf("gradle/Tool.java")), Protection.BUILD_FILE, "gradle/Tool.java")
        assertStays(applied(root, listOf("sample/Tool.java")), Protection.BUILD_FILE, "sample/Tool.java")
    }

    @Test
    fun `JVMs the agent cannot see keep no path another default leaves out`(@TempDir root: File) {
        repository(root, script, "README.md")
        val applied = applied(root, listOf(script, "README.md"), defaults = PathIgnore.DEFAULTS, unobserved = true)
        assertEquals(listOf("README.md"), applied.ignored.map { it.path })
        assertStays(applied, Protection.NO_READ_EVIDENCE)
    }

    @Test
    fun `a file a test JVM read is left out with the read as its evidence`(@TempDir root: File) {
        repository(root)
        assertLeftOut(applied(root, reads = listOf(script)))
        assertEquals(mapOf(script to PathIgnore.Evidence.READ), PathIgnore.evidence(listOf(script), map(root, listOf(script)), LetterCase.TOLD_APART))
    }

    @Test
    fun `a file notReadByTests lists or an IDE keeps is left to that rule`(@TempDir root: File) {
        repository(root, script, ".idea/Live.java")
        assertStays(applied(root, sources = sources(root, notReadByTests = listOf(".jbang/*"))), null)
        assertStays(applied(root, listOf(".idea/Live.java")), null, ".idea/Live.java")
    }

    @Test
    fun `any other entry that matches wins, and pathIgnoreDefaults off leaves this one on`(@TempDir root: File) {
        repository(root, script, "docs/Snippet.java")
        val changed = listOf(script, "docs/Snippet.java")
        val own = applied(root, changed, entries = listOf(".jbang/"), defaults = PathIgnore.DEFAULTS)
        assertEquals(mapOf(script to ".jbang/", "docs/Snippet.java" to "default:docs/"), own.ignored.associate { it.path to it.label })
        val alone = applied(root, changed)
        assertEquals(setOf("default:loose-source"), alone.ignored.map { it.label }.toSet())
        assertEquals(emptyList(), alone.kept)
    }

    @Test
    fun `off, or without a file that may match, neither git nor a script is asked`(@TempDir root: File) {
        repository(root)
        val asked = mutableListOf<Any>()
        assertStays(applied(root, sources = null, defaults = PathIgnore.DEFAULTS, git = { asked.add(it); null }), null)
        sources(root).judge(
            root, listOf("HEAD"), listOf("app/src/main/java/A.java", "a.txt"), null, { asked.add(it); null }, { asked.add(it); null },
        )
        assertEquals(emptyList<Any>(), asked)
    }

    @Test
    fun `the declaration matches by name and directory alone, so that each edit of such a file counts`(@TempDir root: File) {
        repository(root)
        val declaration = PathIgnore.Declaration(emptyList(), root, emptyList(), emptyList(), emptySet())
        assertTrue(!declaration.matches(script))
        val on = declaration.withLooseSources(sources(root))
        assertTrue(on.matches(script) && on.matches(".jbang/New.java"))
        assertTrue(!on.matches("app/src/main/java/A.java") && !on.matches(".jbang/run.kts"))
    }
}
