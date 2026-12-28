package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore.Protection
import io.github.zeuspizza.yoriwake.gradle.change.validated
import io.github.zeuspizza.yoriwake.gradle.report.PathIgnoreReport
import java.io.File
import java.nio.file.Files
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.gradle.api.InvalidUserDataException
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class PathIgnoreTest {

    private val files = listOf(
        "README.md", "CHANGELOG.md", "notes.txt",
        "docs/guide.md", "docs/api/index.md", "docs/api/deep/x.txt", "docs/a.b",
        "core/README.md", "core/docs/guide.md",
        "a/b", "a/x/b", "a/x/y/b", "a/bb",
        "x1.md", "x22.md",
        "with space/file one.md",
    )

    private val patterns = listOf(
        "docs/**", "**/*.md", "*.md", "docs/", "a/**/b", "x?.md", "docs/*", "docs/*/*.md",
        "**", "docs/**/*.txt", "**/docs/**", "core/*", "with space/*",
    )

    @Test
    fun `a change-set item escapes a comma and a percent, and the test JVM reads back the path`() {
        // The escaped forms the agent's tests feed its matcher, so the two sides cannot drift.
        val escaped = mapOf(
            "a,b" to "a%2Cb", "100%" to "100%25", "a%2Cb" to "a%252Cb", "%25" to "%2525",
            "docker/users,v2.json" to "docker/users%2Cv2.json", "docker/100%.json" to "docker/100%25.json",
        )
        escaped.forEach { (path, item) ->
            assertEquals(item, PathIgnore.escape(path), path)
            assertEquals(path, FilterRule.unescape(item), item)
        }
    }

    @Test
    fun `each pattern matches what Gradle's include matches`(@TempDir dir: File) {
        files.forEach { File(dir, it).also { file -> file.parentFile.mkdirs() }.writeText("x") }
        val project = ProjectBuilder.builder().withProjectDir(File(dir, "project").also { it.mkdirs() }).build()
        val all = files.toSet()
        patterns.forEach { pattern ->
            val gradle = project.fileTree(dir).matching { it.include(pattern) }.files
                .map { it.relativeTo(dir).invariantSeparatorsPath }.filter { it in all }.toSet()
            val ours = files.filter { PathIgnore.matches(pattern, it) }.toSet()
            assertEquals(gradle, ours, "pattern $pattern")
        }
    }

    @Test
    fun `a star stays within one directory`() {
        assertTrue(PathIgnore.matches("docs/*", "docs/guide.md"))
        assertFalse(PathIgnore.matches("docs/*", "docs/api/index.md"))
        assertFalse(PathIgnore.matches("*.md", "core/README.md"))
    }

    @Test
    fun `a leading double star matches no directory as well as several`() {
        assertTrue(PathIgnore.matches("**/*.md", "README.md"))
        assertTrue(PathIgnore.matches("**/*.md", "core/README.md"))
        assertTrue(PathIgnore.matches("**/*.md", "a/b/c/d.md"))
    }

    @Test
    fun `matching is case-exact`() {
        assertFalse(PathIgnore.matches("docs/**", "Docs/guide.md"))
        assertFalse(PathIgnore.matches("*.md", "README.MD"))
    }

    @Test
    fun `paths with spaces and non-ASCII names match as written`() {
        assertTrue(PathIgnore.matches("with space/*", "with space/file one.md"))
        assertTrue(PathIgnore.matches("docs/ü*", "docs/übersicht.md"))
        assertTrue(PathIgnore.matches("docs/??.md", "docs/日本.md"))
    }

    @Test
    fun `entries written for another dialect fail the build naming pathIgnore and the entry`() {
        listOf("!docs/**", "/docs/**", "docs\\x", "../x", "docs/./x", "docs/{a,b}", "docs/[ab]", "", " ", "C:/docs",
            "docs/a**", "docs\tx").forEach { entry ->
            val failure = assertThrows<InvalidUserDataException>("entry '$entry'") {
                PathIgnore.validated(listOf("docs/**", entry), ":app")
            }
            assertContains(failure.message!!, "pathIgnore")
            assertContains(failure.message!!, "'$entry'")
            assertContains(failure.message!!, ":app")
        }
    }

    @Test
    fun `entries in the grammar pass validation`() {
        val entries = listOf("docs/**", "**/*.md", "*.md", "docs/", "a/**/b", "x?.md", "**", "with space/*")
        assertEquals(entries, PathIgnore.validated(entries, ":"))
    }

    private fun declaration(
        root: File,
        vararg entries: String,
        sourceDirs: List<String> = emptyList(),
        buildLogicDirs: List<String> = emptyList(),
        outsideRoot: Set<String> = emptySet(),
    ) = PathIgnore.Declaration(entries.toList(), root, sourceDirs, buildLogicDirs, outsideRoot)

    private val namesNothing: (Collection<String>) -> Set<String> = { emptySet() }

    /** Nothing can tell which paths the test task hands its test JVM. */
    private val handsUnknown: () -> Collection<File>? = { null }

    @Test
    fun `a path is listable unless a protection, the grammar or its own entry keeps it`(@TempDir root: File) {
        val none = declaration(root, sourceDirs = listOf("core/src/main/java"), buildLogicDirs = listOf("logic"), outsideRoot = setOf("up.txt"))
        fun kept(entry: String, protection: Protection, default: Boolean) =
            listOf(PathIgnore.Kept("notes.txt", entry, protection, default))

        assertEquals(
            listOf(".jbang/Launcher.java", "src/changes/changes.xml"),
            listOf(
                ".jbang/Launcher.java", "src/changes/changes.xml", "core/src/main/java/a/Calc.java", "app/build.gradle.kts",
                "gradle/libs.versions.toml", "logic/a.txt", "up.txt", "\"\\303\\274.txt\"", "routes/[id].ts",
            ).filter { PathIgnore.listable(it, none, emptyList()) },
        )
        // Already matched by the build's own entry, or kept by a class that names it: listing it again changes nothing.
        assertFalse(PathIgnore.listable("notes.txt", none, kept("*.txt", Protection.NAMED_IN_CLASSES, default = false)))
        assertFalse(PathIgnore.listable("notes.txt", none, kept("**/README*", Protection.NAMED_IN_CLASSES, default = true)))
        // Held to more than the build's own entry would be.
        assertTrue(PathIgnore.listable("notes.txt", none, kept("docs/", Protection.NO_READ_EVIDENCE, default = true)))
        assertTrue(PathIgnore.listable("notes.txt", none, kept("docs/", Protection.TASK_INPUT, default = true)))
        // A test may read these in a process of its own, which the build's own entry would not be checked for.
        assertFalse(PathIgnore.listable("notes.txt", none, kept(PathIgnore.NODE_PROJECT, Protection.NAMED_IN_CLASSES, default = true)))
        assertFalse(PathIgnore.listable("notes.txt", none, kept(PathIgnore.NODE_PROJECT, Protection.HANDED_TO_TESTS, default = true)))
        // A submodule changes as one path, whatever it holds.
        File(root, "logic").mkdirs()
        assertFalse(PathIgnore.listable("logic", none, emptyList()))
    }

    @Test
    fun `a matched path leaves the change set with the entry that matched it`(@TempDir root: File) {
        val applied = PathIgnore.apply(
            listOf("docs/guide.md", "core/src/main/java/a/Calc.java"), declaration(root, "docs/**"), handsUnknown, namesNothing,
        )
        assertEquals(listOf("core/src/main/java/a/Calc.java"), applied.kept)
        assertEquals(listOf(PathIgnore.Ignored("docs/guide.md", "docs/**")), applied.ignored)
        assertTrue(applied.notIgnored.isEmpty())
    }

    @Test
    fun `no declaration leaves every path in place`(@TempDir root: File) {
        val paths = listOf("docs/guide.md", "README.md")
        assertEquals(paths, PathIgnore.apply(paths, null, handsUnknown, namesNothing).kept)
        assertEquals(paths, PathIgnore.apply(paths, declaration(root), handsUnknown, namesNothing).kept)
    }

    @Test
    fun `a file under any src directory is kept from a default as source-set`(@TempDir root: File) {
        val applied = PathIgnore.apply(
            listOf("core/src/test/resources/expected.md", "app/src/test/resources/fixture.md", "docs/src/docs/x.md"),
            withDefaults(root), handsUnknown, namesNothing,
        )
        assertTrue(applied.ignored.isEmpty())
        assertEquals(setOf(Protection.SOURCE_SET), applied.notIgnored.map { it.protection }.toSet())
        assertEquals(3, applied.kept.size)
    }

    @Test
    fun `the build's own entry leaves out a file under src that no declared root holds`(@TempDir root: File) {
        val applied = PathIgnore.apply(
            listOf("src/changes/changes.xml", "src/main/resources/changes.xml"),
            declaration(root, "**/changes.xml", sourceDirs = listOf("src/main/java", "src/main/resources")), handsUnknown, namesNothing,
        )
        assertEquals(listOf(PathIgnore.Ignored("src/changes/changes.xml", "**/changes.xml")), applied.ignored)
        assertEquals(
            listOf(PathIgnore.Kept("src/main/resources/changes.xml", "**/changes.xml", Protection.SOURCE_SET)),
            applied.notIgnored,
        )
    }

    @Test
    fun `a file under a source directory Gradle reports is kept as source-set`(@TempDir root: File) {
        val applied = PathIgnore.apply(
            listOf("lib/fixtures/data.md"), declaration(root, "**", sourceDirs = listOf("lib/fixtures")), handsUnknown, namesNothing,
        )
        assertEquals(listOf("lib/fixtures/data.md"), applied.kept)
        assertEquals(Protection.SOURCE_SET, applied.notIgnored.single().protection)
    }

    @Test
    fun `build files and build logic are kept as build-file`(@TempDir root: File) {
        File(root, "tools/settings.gradle.kts").also { it.parentFile.mkdirs() }.writeText("")
        val paths = listOf(
            "build.gradle.kts", "settings.gradle", "gradle.properties", "gradle/libs.versions.toml",
            "gradle/wrapper/gradle-wrapper.properties", "gradlew", "buildSrc/README.md", "conventions.gradle",
            "logic/README.md", "tools/README.md", "libs.versions.toml",
        )
        val applied = PathIgnore.apply(paths, declaration(root, "**", buildLogicDirs = listOf("logic")), handsUnknown, namesNothing)
        assertTrue(applied.ignored.isEmpty(), "${applied.ignored}")
        assertEquals(setOf(Protection.BUILD_FILE), applied.notIgnored.map { it.protection }.toSet())
    }

    @Test
    fun `on Maven the POMs, the wrapper, mvn configuration and another build are kept as build-file`(@TempDir root: File) {
        File(root, "tools/standalone/pom.xml").also { it.parentFile.mkdirs() }.writeText("")
        File(root, "lib/pom.xml").also { it.parentFile.mkdirs() }.writeText("")
        val maven = PathIgnore.Declaration(listOf("**"), root, emptyList(), emptyList(), emptySet(), maven = true, moduleDirs = listOf("", "lib"))
        val kept = listOf("pom.xml", "lib/pom.xml", ".mvn/maven.config", ".mvn/extensions.xml", "mvnw", "mvnw.cmd", "lib/pom.yml", "tools/standalone/notes.md")

        val applied = PathIgnore.apply(kept + "lib/README.md", maven, handsUnknown, namesNothing)

        assertEquals(kept.toSet(), applied.notIgnored.filter { it.protection == Protection.BUILD_FILE }.map { it.path }.toSet())
        assertEquals(listOf("lib/README.md"), applied.ignored.map { it.path })
    }

    @Test
    fun `a submodule that is or holds build logic, a module or a source directory stays`(@TempDir root: File) {
        // git lists a changed submodule as its directory, which `vendor/` matches as it matches a file below it.
        listOf("logic", "plugins", "lib/core", "sources/java", "data", "other").forEach { File(root, "vendor/$it").mkdirs() }
        File(root, "vendor/other/settings.gradle.kts").writeText("")
        listOf("buildSrc", "gradle").forEach { File(root, it).mkdirs() }
        val declaration = PathIgnore.Declaration(
            listOf("vendor/", "buildSrc/", "gradle/"), root,
            sourceDirs = listOf("vendor/sources/java"), buildLogicDirs = listOf("vendor/logic"), outsideRoot = emptySet(),
            moduleDirs = listOf("", "vendor/lib/core"), includedBuildDirs = listOf("vendor/plugins/conventions"),
        )
        val kept = mapOf(
            "vendor/logic" to Protection.BUILD_FILE,
            "vendor/plugins" to Protection.BUILD_FILE,
            "vendor/lib" to Protection.BUILD_FILE,
            "vendor/lib/core" to Protection.BUILD_FILE,
            // An untracked clone, as git lists it.
            "vendor/lib/core/" to Protection.BUILD_FILE,
            "vendor/other" to Protection.BUILD_FILE,
            "buildSrc" to Protection.BUILD_FILE,
            "gradle" to Protection.BUILD_FILE,
            "vendor/sources" to Protection.SOURCE_SET,
            "vendor/sources/java" to Protection.SOURCE_SET,
        )

        val applied = PathIgnore.apply(kept.keys.toList() + "vendor/data", declaration, handsUnknown, namesNothing)

        assertEquals(kept, applied.notIgnored.associate { it.path to it.protection })
        assertEquals(listOf("vendor/data"), applied.ignored.map { it.path })
    }

    @Test
    fun `a submodule holding a build file anywhere stays, and one holding data does not`(@TempDir root: File) {
        listOf(
            "vendor/scripts/ci/common.gradle", "vendor/plugins/conventions/settings.gradle.kts", "vendor/catalog/gradle/deps.toml",
            "vendor/parents/bom/pom.xml", "vendor/data/a/b.json", "vendor/data/.git/hooks/x.gradle",
        ).forEach { File(root, it).apply { parentFile.mkdirs() }.writeText("") }
        val paths = listOf("vendor/scripts", "vendor/plugins", "vendor/catalog", "vendor/parents", "vendor/data", "vendor/data/")
        fun kept(maven: Boolean) = PathIgnore.apply(
            // No included build is known, as with the defaults off or an includeBuild by a computed name.
            paths,
            PathIgnore.Declaration(listOf("vendor/"), root, emptyList(), emptyList(), emptySet(), maven = maven, includedBuildDirs = null),
            handsUnknown, namesNothing,
        ).notIgnored.associate { it.path to it.protection }

        val gradle = listOf("vendor/scripts", "vendor/plugins", "vendor/catalog").associateWith { Protection.BUILD_FILE }
        assertEquals(gradle, kept(maven = false))
        assertEquals(gradle + ("vendor/parents" to Protection.BUILD_FILE), kept(maven = true))
    }

    @Test
    fun `a default keeps a submodule holding a src directory, as it keeps the files below one`(@TempDir root: File) {
        listOf("docs/spec/src/main/openapi/api.yaml", "docs/site/index.html").forEach {
            File(root, it).apply { parentFile.mkdirs() }.writeText("")
        }
        val applied = PathIgnore.apply(listOf("docs/spec", "docs/site"), withDefaults(root), handsUnknown, namesNothing)
        assertEquals(mapOf("docs/spec" to Protection.SOURCE_SET), applied.notIgnored.associate { it.path to it.protection })

        val declared = PathIgnore.apply(listOf("docs/spec"), withDefaults(root, "docs/"), handsUnknown, namesNothing)
        assertEquals(listOf("docs/spec"), declared.ignored.map { it.path })
    }

    @Test
    fun `a submodule that cannot be read through stays`(@TempDir root: File) {
        val closed = File(root, "vendor/data/closed").apply { mkdirs(); setReadable(false, false) }
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(closed.canRead(), "this user reads every directory")
            val applied = PathIgnore.apply(listOf("vendor/data"), declaration(root, "vendor/"), handsUnknown, namesNothing)
            assertEquals(listOf(Protection.BUILD_FILE), applied.notIgnored.map { it.protection })
        } finally {
            closed.setReadable(true, false)
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "making a link needs a privilege there")
    fun `a link to a directory is judged by what that directory holds`(@TempDir root: File) {
        File(root, "shared/scripts/common.gradle").apply { parentFile.mkdirs() }.writeText("")
        File(root, "shared/data/a.json").apply { parentFile.mkdirs() }.writeText("")
        File(root, "links").mkdirs()
        listOf("scripts", "data").forEach { Files.createSymbolicLink(File(root, "links/$it").toPath(), File(root, "shared/$it").toPath()) }

        val applied = PathIgnore.apply(listOf("links/scripts", "links/data"), declaration(root, "links/"), handsUnknown, namesNothing)

        assertEquals(listOf("links/scripts"), applied.notIgnored.map { it.path })
        assertEquals(listOf("links/data"), applied.ignored.map { it.path })
    }

    private fun gitIn(clone: File, vararg args: String) {
        val command = listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + args
        val process = ProcessBuilder(command).directory(clone).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { output }
    }

    /** The digest of `vendor/data`, asked of a project of its own each time, as each build has: one build asks git once. */
    private fun submoduleDigest(dir: File) = io.github.zeuspizza.yoriwake.gradle.wiring.ignoredContentDigest(
        ProjectBuilder.builder().withProjectDir(dir).build(), declaration(dir, "vendor/"), listOf("vendor/data"),
    )

    @Test
    fun `each change git sees in a listed submodule moves the declared-path digest, its ignored outputs do not`(@TempDir dir: File) {
        val clone = File(dir, "vendor/data").apply { mkdirs() }
        fun git(vararg args: String) = gitIn(clone, *args)
        fun digest() = submoduleDigest(dir)
        File(clone, ".gitignore").writeText("build/\n")
        File(clone, "a.json").writeText("one")
        git("init"); git("add", "."); git("commit", "-m", "one")
        val first = digest()
        File(clone, "build/out.txt").apply { parentFile.mkdirs() }.writeText("output")
        assertEquals(first, digest())

        File(clone, "a.json").writeText("two, edited")
        val edited = digest()
        File(clone, "a.json").writeText("three, edited again")
        val editedAgain = digest()
        git("commit", "-am", "two")
        val bumped = digest()
        File(clone, "a.json").writeText("four")
        git("commit", "-am", "three")

        assertEquals(5, setOf(first, edited, editedAgain, bumped, digest()).size)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "making a link needs a privilege there")
    fun `a link in a listed submodule is not followed, and Kotlin's session marker moves nothing`(@TempDir dir: File) {
        val clone = File(dir, "vendor/data").apply { mkdirs() }
        gitIn(clone, "init")
        File(dir, "outside/a.json").apply { parentFile.mkdirs() }.writeText("one")
        Files.createSymbolicLink(File(clone, "self").toPath(), File(".").toPath())
        Files.createSymbolicLink(File(clone, "up").toPath(), File(dir, "outside").toPath())
        val first = submoduleDigest(dir)

        File(dir, "outside/a.json").writeText("two, longer")
        File(clone, ".kotlin/sessions/a.salive").apply { parentFile.mkdirs() }.writeText("")

        assertEquals(first, submoduleDigest(dir))
    }

    @Test
    fun `an include reaches below a directory when a file there can match it`() {
        listOf("conf/*.txt", "conf/", "**/*.txt", "c*/a/b.txt", "conf/a/b/c.txt").forEach { assertTrue(PathIgnore.reachesBelow(it, "conf/"), it) }
        listOf("NOTICE.txt", "conf", "*.txt", "*", "other/*.txt").forEach { assertFalse(PathIgnore.reachesBelow(it, "conf"), it) }
        assertTrue(PathIgnore.reachesBelow("conf/a/*.txt", "conf/a"))
        assertFalse(PathIgnore.reachesBelow("conf/*.txt", "conf/a"))
    }

    @Test
    fun `a clone git lists with a trailing slash is looked up in the classes without it`(@TempDir root: File) {
        File(root, "vendor/clone").mkdirs()
        val asked = mutableListOf<String>()
        val applied = PathIgnore.apply(listOf("vendor/clone/"), declaration(root, "vendor/"), handsUnknown) { paths -> asked += paths; paths.toSet() }
        assertEquals(listOf("vendor/clone"), asked)
        assertEquals(listOf("vendor/clone/" to Protection.NAMED_IN_CLASSES), applied.notIgnored.map { it.path to it.protection })
    }

    @Test
    fun `on Maven a submodule that is a module, or another build, stays`(@TempDir root: File) {
        listOf("vendor/lib", "vendor/other", "vendor/data").forEach { File(root, it).mkdirs() }
        listOf("vendor/lib/pom.xml", "vendor/other/pom.xml").forEach { File(root, it).writeText("<project/>") }
        val declaration = PathIgnore.Declaration(
            listOf("vendor/"), root, emptyList(), emptyList(), emptySet(), maven = true, moduleDirs = listOf("", "vendor/lib"),
        )

        val applied = PathIgnore.apply(listOf("vendor/lib", "vendor/other", "vendor/data"), declaration, handsUnknown, namesNothing)

        assertEquals(setOf("vendor/lib", "vendor/other"), applied.notIgnored.filter { it.protection == Protection.BUILD_FILE }.map { it.path }.toSet())
        assertEquals(listOf("vendor/data"), applied.ignored.map { it.path })
    }

    @Test
    fun `under a Gradle declaration a pom is no build file`(@TempDir root: File) {
        val applied = PathIgnore.apply(listOf("pom.xml"), declaration(root, "**/*.xml"), handsUnknown, namesNothing)
        assertEquals(listOf("pom.xml"), applied.ignored.map { it.path })
    }

    @Test
    fun `a path outside the Gradle root is kept as outside-root`(@TempDir root: File) {
        val applied = PathIgnore.apply(
            listOf("docs/x.md"), declaration(root, "docs/**", outsideRoot = setOf("docs/x.md")), handsUnknown, namesNothing,
        )
        assertEquals(listOf("docs/x.md"), applied.kept)
        assertEquals(Protection.OUTSIDE_ROOT, applied.notIgnored.single().protection)
    }

    @Test
    fun `a file git was told to overlook beside the build is kept, whatever build or project it lies in`(@TempDir dir: File) {
        val root = File(dir, "service").apply { mkdirs() }
        for (name in listOf("web/package.json", "other/settings.gradle")) File(dir, name).apply { parentFile.mkdirs() }.writeText("{}")
        val paths = listOf("../docs/guide.md", "../web/src.txt", "../other/notes.txt")
        val declared = PathIgnore.Declaration(
            listOf("**/*.txt"), root, emptyList(), emptyList(), emptySet(), defaults = PathIgnore.DEFAULTS, includedBuildDirs = emptyList(),
        )

        val applied = PathIgnore.apply(paths, declared, { emptyList() }, namesNothing)

        assertEquals(paths, applied.kept)
        assertEquals(setOf(Protection.OUTSIDE_ROOT), applied.notIgnored.map { it.protection }.toSet())
        for (path in paths) assertNull(PathIgnore.nestedBuildRoot(path, declared) ?: PathIgnore.nodeProjectRoot(path, declared), path)
    }

    @Test
    fun `a path a compiled class names is kept as named-in-classes`(@TempDir root: File) {
        val applied = PathIgnore.apply(
            listOf("README.md", "docs/guide.md"), declaration(root, "**/*.md"), handsUnknown, { setOf("README.md") },
        )
        assertEquals(listOf("README.md"), applied.kept)
        assertEquals(PathIgnore.Kept("README.md", "**/*.md", Protection.NAMED_IN_CLASSES), applied.notIgnored.single())
    }

    @Test
    fun `classes that cannot be searched keep every matched path`(@TempDir root: File) {
        val failing: (Collection<String>) -> Set<String>? = { error("no classes") }
        assertEquals(listOf("README.md"), PathIgnore.apply(listOf("README.md"), declaration(root, "*.md"), handsUnknown, failing).kept)
        assertEquals(listOf("README.md"), PathIgnore.apply(listOf("README.md"), declaration(root, "*.md"), handsUnknown) { null }.kept)
    }

    @Test
    fun `a double star alone leaves out only unprotected paths`(@TempDir root: File) {
        val paths = listOf("src/main/java/a/A.java", "src/main/resources/app.yml", "build.gradle.kts", "README.md")
        val applied = PathIgnore.apply(
            paths, declaration(root, "**", sourceDirs = listOf("src/main/java", "src/main/resources")), handsUnknown, namesNothing,
        )
        assertEquals(listOf("README.md"), applied.ignored.map { it.path })
        assertEquals(paths - "README.md", applied.kept)
    }

    @Test
    fun `a path git printed in quotes is kept as git-quoted`(@TempDir root: File) {
        val quoted = "\"docs/\\303\\274bersicht.md\""
        val applied = PathIgnore.apply(listOf(quoted, "docs/a.md"), declaration(root, "**"), handsUnknown, namesNothing)
        assertEquals(listOf(quoted), applied.kept)
        assertEquals(PathIgnore.Kept(quoted, "**", Protection.GIT_QUOTED), applied.notIgnored.single())
    }

    @Test
    fun `a map that records no reads is said to give no read evidence`(@TempDir root: File) {
        val applied = PathIgnore.apply(listOf("docs/a.md"), declaration(root, "docs/**"), handsUnknown, namesNothing)
        val lines = PathIgnoreReport.lines(applied, File(root, "no-map"), LetterCase.TOLD_APART)
        assertTrue(lines.any { "nothing can show that the paths pathIgnore left out are unread" in it }, "$lines")
        assertEquals(PathIgnore.Evidence.NO_READ_EVIDENCE, PathIgnoreReport.evidence(applied, File(root, "no-map"), LetterCase.TOLD_APART)["docs/a.md"])
    }

    private fun withDefaults(root: File, vararg entries: String, sourceDirs: List<String> = emptyList()) =
        PathIgnore.Declaration(entries.toList(), root, sourceDirs, emptyList(), emptySet(), PathIgnore.DEFAULTS)

    private val noInputs: () -> List<String> = { emptyList() }

    private val everyJvmRecorded: () -> Boolean = { true }

    @Test
    fun `a build's own entry wins over a default that matches the same path`(@TempDir root: File) {
        val applied = PathIgnore.apply(listOf("docs/guide.md", "README.md"), withDefaults(root, "docs/**"), handsUnknown, namesNothing)
        assertEquals(
            listOf(PathIgnore.Ignored("README.md", "**/README*", default = true), PathIgnore.Ignored("docs/guide.md", "docs/**")),
            applied.ignored,
        )
    }

    @Test
    fun `the docs default is the top-level directory only`(@TempDir root: File) {
        val applied = PathIgnore.apply(listOf("docs/a/b.txt", "core/docs/a.txt"), withDefaults(root), handsUnknown, namesNothing)
        assertEquals(listOf(PathIgnore.Ignored("docs/a/b.txt", "docs/", default = true)), applied.ignored)
        assertEquals(listOf("core/docs/a.txt"), applied.kept)
    }

    @Test
    fun `a readme under src is kept from a default as source-set`(@TempDir root: File) {
        val applied = PathIgnore.apply(listOf("src/test/resources/README.txt"), withDefaults(root), handsUnknown, namesNothing)
        assertEquals(
            PathIgnore.Kept("src/test/resources/README.txt", "**/README*", Protection.SOURCE_SET, default = true),
            applied.notIgnored.single(),
        )
    }

    @Test
    fun `a default-matched path the map cannot show unread stays, where a build's own entry leaves it out`(
        @TempDir root: File,
    ) {
        val noMap = File(root, "no-map")
        val byDefault = PathIgnore.gated(
            PathIgnore.apply(listOf("docs/x.md"), withDefaults(root), handsUnknown, namesNothing),
            { PathIgnore.recordsEveryJvm(noMap) }, noInputs,
        )
        assertEquals(listOf("docs/x.md"), byDefault.kept)
        assertEquals(PathIgnore.Kept("docs/x.md", "docs/", Protection.NO_READ_EVIDENCE, default = true), byDefault.notIgnored.single())

        val declared = PathIgnore.gated(
            PathIgnore.apply(listOf("docs/x.md"), withDefaults(root, "docs/**"), handsUnknown, namesNothing),
            { PathIgnore.recordsEveryJvm(noMap) }, noInputs,
        )
        assertEquals(emptyList(), declared.kept)
        assertEquals(listOf(PathIgnore.Ignored("docs/x.md", "docs/**")), declared.ignored)
    }

    @Test
    fun `a resource counts as read through itself, a directory above it, its archive read whole or every file`(@TempDir root: File) {
        val mapDir = File(root, "map").apply { mkdirs() }
        val contract = io.github.zeuspizza.yoriwake.agent.contract.AgentContract::class.java
        fun file(name: String) = File(mapDir, contract.getField(name).get(null) as String)
        file("COVERAGE_FILE").writeText("SUCCESSFUL\t1\tdev.T\tdev.T#t\n")
        file("POSITIONS_FILE").writeText("run/w1\t1\tdev.T#t\n")
        file("FIRST_TOUCH_FILE").writeText("")
        file("NAMED_TOUCH_FILE").writeText("")
        file("MAP_SCHEMA_VERSION_FILE").writeText("${io.github.zeuspizza.yoriwake.agent.contract.AgentContract.MAP_SCHEMA_VERSION}")
        fun reads(vararg rows: String, recorded: Boolean = true): List<String>? {
            file("RESOURCE_TOUCH_FILE").writeText(
                (if (recorded) "run/w1\t0\trecorded\tsources\n" else "") + rows.joinToString("") { "run/w1\t1\tread\t$it\n" }
            )
            return PathIgnore.recordedReads(mapDir)
        }
        fun read(vararg rows: String) = PathIgnore.readLocations(
            reads(*rows)!!, listOf("a/classes/x.list", "a/libs/a.jar!/y.list", "a/f.zip"), LetterCase.TOLD_APART,
        )

        assertEquals(emptySet(), read("a/classes/other.list", "a/libs/a.jar!/other.list", "a/class", "a/libs/a.jar2!/y.list", "a/f.zip2"))
        assertEquals(setOf("a/classes/x.list", "a/libs/a.jar!/y.list"), read("a/classes/x.list", "a/libs/a.jar!/y.list"))
        assertEquals(setOf("a/classes/x.list"), read("a/classes"))
        assertEquals(setOf("a/libs/a.jar!/y.list"), read("a/libs/a.jar"))
        assertEquals(setOf("a/f.zip"), read("a/f.zip!/paths.txt"))
        assertEquals(setOf("a/classes/x.list", "a/libs/a.jar!/y.list", "a/f.zip"), read("*"))
        assertNull(reads("a/classes/other.list", recorded = false))

        val sources = listOf("a/src/main/scala/A.scala", "a/src/main/scala/B.scala")
        reads(sources[0])
        assertEquals(setOf(sources[0]), PathIgnore.sourcesRead(mapDir, sources, LetterCase.TOLD_APART))
        // A map from before source files were among the reads, one that recorded none, and no map.
        file("RESOURCE_TOUCH_FILE").writeText("run/w1\t0\trecorded\t\nrun/w1\t1\tread\ta/x.txt\n")
        assertNull(PathIgnore.sourcesRead(mapDir, sources, LetterCase.TOLD_APART))
        reads(sources[0], recorded = false)
        assertNull(PathIgnore.sourcesRead(mapDir, sources, LetterCase.TOLD_APART))
        assertNull(PathIgnore.sourcesRead(null, sources, LetterCase.TOLD_APART))
    }

    @Test
    fun `a default-matched path stays left out when the map recorded every test JVM's reads`(@TempDir root: File) {
        val applied = PathIgnore.gated(PathIgnore.apply(listOf("docs/x.md"), withDefaults(root), handsUnknown, namesNothing), everyJvmRecorded, noInputs)
        assertEquals(listOf(PathIgnore.Ignored("docs/x.md", "docs/", default = true)), applied.ignored)
    }

    @Test
    fun `a default-matched path stays when some test JVM's reads went unrecorded, whatever another JVM read`(@TempDir root: File) {
        // A read in a recorded JVM opens no window in an unrecorded one, so it cannot leave a default standing.
        val applied = PathIgnore.gated(PathIgnore.apply(listOf("docs/x.md"), withDefaults(root), handsUnknown, namesNothing), { false }, noInputs)
        assertEquals(emptyList(), applied.ignored)
        assertEquals(PathIgnore.Kept("docs/x.md", "docs/", Protection.NO_READ_EVIDENCE, default = true), applied.notIgnored.single())
    }

    @Test
    fun `a test task input of its own under the root keeps every default-matched path`(@TempDir root: File) {
        val applied = PathIgnore.gated(
            PathIgnore.apply(listOf("docs/x.md", "README.md", "notes/a.txt"), withDefaults(root, "notes/**"), handsUnknown, namesNothing),
            everyJvmRecorded, { listOf("docs/x.md") },
        )
        assertEquals(listOf(PathIgnore.Ignored("notes/a.txt", "notes/**")), applied.ignored)
        assertEquals(setOf(Protection.TASK_INPUT), applied.notIgnored.map { it.protection }.toSet())
        assertEquals(listOf("README.md", "docs/x.md"), applied.notIgnored.map { it.path })
    }

    @Test
    fun `no default left a path out, so neither the map nor the task's inputs are asked`(@TempDir root: File) {
        val applied = PathIgnore.apply(listOf("notes/a.txt"), withDefaults(root, "notes/**"), handsUnknown, namesNothing)
        assertTrue(applied === PathIgnore.gated(applied, { error("map asked") }, { error("inputs asked") }))
    }

    @Test
    fun `a task input is any file under the root outside the classpath and the test classes`(@TempDir root: File) {
        val classes = File(root, "build/classes/java/test")
        val extra = io.github.zeuspizza.yoriwake.gradle.wiring.extraTaskInputs(
            root,
            setOf(File(classes, "dev/ATest.class"), File(root, "libs/a.jar"), File(root, "docs/x.md"), File("/elsewhere/agent.jar")),
            setOf(classes, File(root, "libs/a.jar")),
        )
        assertEquals(listOf("docs/x.md"), extra)
    }

    @Test
    fun `the agent jars yoriwake and Kover put in a build directory are no task input of the build's own`(@TempDir root: File) {
        fun extra(vararg paths: String) =
            io.github.zeuspizza.yoriwake.gradle.wiring.extraTaskInputs(root, paths.map { File(root, it) }.toSet(), emptySet())
        val bundled = io.github.zeuspizza.yoriwake.gradle.wiring.JacocoSwap
            .location(ProjectBuilder.builder().withProjectDir(root).build(), "0.8.15").relativeTo(root).invariantSeparatorsPath
        val agents = arrayOf(bundled, "app/build/kover/kover-jvm-agent-0.9.9.jar", "out/app/kover/kover-jvm-agent-0.9.3.jar")

        assertEquals(emptyList(), extra(*agents))
        assertEquals(listOf("docs/x.md"), extra(*agents, "docs/x.md"))
        // The name alone, or the directory alone, is a file of the build's own.
        val own = listOf(
            "build/kover/report.xml", "build/yoriwake/notes.md", "libs/kover-jvm-agent-0.9.9.jar",
            "mykover/kover-jvm-agent-0.9.9.jar", "tools/org.jacoco.agent-1.jar",
        )
        assertEquals(own, extra(*own.toTypedArray()))
    }

    @Test
    fun `a build whose changed paths match no entry or default builds no declaration`(@TempDir root: File) {
        val project = ProjectBuilder.builder().withProjectDir(root).build()
        val declare = { paths: List<String>, defaults: Boolean ->
            io.github.zeuspizza.yoriwake.gradle.wiring.pathIgnoreDeclaration(project, emptyList(), defaults, emptyList(), listOf("HEAD"), paths, null)
        }
        assertNull(declare(listOf("src/main/java/A.java"), true))
        assertNull(declare(listOf("docs/x.md"), false))
        assertEquals(PathIgnore.DEFAULTS, declare(listOf("docs/x.md"), true)!!.defaults)
    }

    private fun nested(
        root: File,
        included: List<String>? = emptyList(),
        moduleDirs: List<String> = listOf("", "lib"),
        sourceDirs: List<String> = emptyList(),
        maven: Boolean = false,
    ) = PathIgnore.Declaration(
        emptyList(), root, sourceDirs, emptyList(), emptySet(), PathIgnore.DEFAULTS,
        maven = maven, moduleDirs = moduleDirs, includedBuildDirs = included,
    )

    private fun file(root: File, path: String) = File(root, path).also { it.parentFile.mkdirs() }.writeText("")

    private val handsNothing: () -> Collection<File> = { emptyList() }

    @Test
    fun `the files of another build the build does not include are left out by default, build files too`(@TempDir root: File) {
        file(root, "forge/settings.gradle")
        val paths = listOf("forge/infrastructure/shared.yaml", "forge/sub/build.gradle", "forge/sub/src/main/java/a/T.rocker.raw", "lib/src/main/java/A.java")
        val applied = PathIgnore.apply(paths, nested(root), handsNothing, namesNothing)
        assertEquals(listOf("lib/src/main/java/A.java"), applied.kept)
        assertEquals(setOf("default:nested-build"), applied.ignored.map { it.label }.toSet())
        assertEquals(setOf("forge"), applied.ignored.map { it.nestedRoot }.toSet())
        assertTrue(PathIgnoreReport.lines(applied, File(root, "map"), LetterCase.TOLD_APART).any { it.startsWith("forge holds a build of its own") })
    }

    @Test
    fun `a nested build any includeBuild names, or holding a project or a source directory, stays a build file`(@TempDir root: File) {
        file(root, "forge/settings.gradle")
        val path = listOf("forge/build.gradle")
        assertEquals(path, PathIgnore.apply(path, nested(root, included = listOf("forge")), handsNothing, namesNothing).kept)
        assertEquals(path, PathIgnore.apply(path, nested(root, moduleDirs = listOf("", "forge/app")), handsNothing, namesNothing).kept)
        assertEquals(path, PathIgnore.apply(path, nested(root, sourceDirs = listOf("forge/src/main/java")), handsNothing, namesNothing).kept)
        val doc = listOf("forge/notes.md")
        assertEquals(Protection.BUILD_FILE, PathIgnore.apply(doc, nested(root, included = null), handsNothing, namesNothing).notIgnored.single().protection)
    }

    @Test
    fun `a build under src, under buildSrc or inside a module is no nested build to leave out`(@TempDir root: File) {
        listOf("src/test/resources/projects/x", "buildSrc/x", "lib/samples/x").forEach { file(root, "$it/settings.gradle") }
        val paths = listOf("src/test/resources/projects/x/build.gradle", "buildSrc/x/build.gradle", "lib/samples/x/build.gradle")
        assertEquals(paths, PathIgnore.apply(paths, nested(root), handsNothing, namesNothing).kept)
    }

    @Test
    fun `a nested build a test class names or the test task hands over keeps every file in it`(@TempDir root: File) {
        file(root, "forge/settings.gradle")
        val paths = listOf("forge/app/shared.yaml")
        val named = PathIgnore.apply(paths, nested(root), handsNothing) { candidates -> candidates.filter { it == "forge" }.toSet() }
        assertEquals(Protection.NAMED_IN_CLASSES, named.notIgnored.single().protection)
        file(root, "tools/forge/settings.gradle")
        val above = PathIgnore.apply(listOf("tools/forge/x.yaml"), nested(root), handsNothing) { candidates -> candidates.filter { it == "tools" }.toSet() }
        assertEquals(Protection.NAMED_IN_CLASSES, above.notIgnored.single().protection)
        val handed = PathIgnore.apply(paths, nested(root), { listOf(File(root, "forge/samples")) }, namesNothing)
        assertEquals(Protection.HANDED_TO_TESTS, handed.notIgnored.single().protection)
        val spelled = PathIgnore.apply(paths, nested(root), { listOf(File(root, "Forge/samples")) }, namesNothing)
        assertEquals(Protection.HANDED_TO_TESTS, spelled.notIgnored.single().protection)
        val unknown = PathIgnore.apply(paths, nested(root), { null }, namesNothing)
        assertEquals(Protection.HANDED_TO_TESTS, unknown.notIgnored.single().protection)
        assertEquals(paths, PathIgnore.apply(paths, nested(root), { listOf(root, File(root, "lib")) }, namesNothing).ignored.map { it.path })
    }

    @Test
    fun `only the entry for another build or a Node project left a path out as nothing hands the tests one there`(@TempDir root: File) {
        file(root, "forge/settings.gradle")
        file(root, "web/ui/package.json")
        val declaration = PathIgnore.Declaration(
            listOf("vendor/"), root, emptyList(), emptyList(), emptySet(), PathIgnore.DEFAULTS,
            moduleDirs = listOf("", "lib"), includedBuildDirs = emptyList(),
        )
        val applied = PathIgnore.apply(listOf("forge/a/x.yaml", "web/ui/src/App.vue", "vendor/a.c", "docs/x.md"), declaration, handsNothing, namesNothing)

        assertEquals(
            mapOf("forge/a/x.yaml" to "forge", "web/ui/src/App.vue" to "web/ui", "vendor/a.c" to null, "docs/x.md" to null),
            applied.ignored.associate { it.path to PathIgnore.unhandedRoot(it, declaration) },
        )
    }

    @Test
    fun `a handed value the file system refuses as a path hands over no nested build, a glob still does`(@TempDir root: File) {
        file(root, "forge/settings.gradle")
        val paths = listOf("forge/app/shared.yaml")
        // Windows refuses a colon past the drive letter (`-XX:+UseG1GC`, `https://...`), as every
        // file system refuses a NUL character: such a value names no directory a test reads.
        val refused = File(root, "-XX:+UseG1GC\u0000")
        assertEquals(paths, PathIgnore.apply(paths, nested(root), { listOf(refused) }, namesNothing).ignored.map { it.path })
        val glob = PathIgnore.apply(paths, nested(root), { listOf(refused, File(root, "forge/*\u0000")) }, namesNothing)
        assertEquals(Protection.HANDED_TO_TESTS, glob.notIgnored.single().protection)
    }

    @Test
    fun `on Maven a directory with a pom of no reactor module is another build, unless it lies under src`(@TempDir root: File) {
        file(root, "examples/pom.xml")
        file(root, "lib/pom.xml")
        file(root, "lib/src/it/case/pom.xml")
        val declaration = nested(root, maven = true)
        val applied = PathIgnore.apply(listOf("examples/pom.xml", "lib/pom.xml", "lib/src/it/case/pom.xml", "lib/src/it/case/x.md"), declaration, handsNothing, namesNothing)
        assertEquals(listOf("examples/pom.xml"), applied.ignored.map { it.path })
        assertEquals(listOf("lib/pom.xml", "lib/src/it/case/pom.xml", "lib/src/it/case/x.md"), applied.kept)
        assertEquals(setOf(Protection.BUILD_FILE), applied.notIgnored.map { it.protection }.toSet())
        assertEquals(listOf("examples/pom.xml"), PathIgnore.apply(listOf("examples/pom.xml"), nested(root, maven = true, moduleDirs = listOf("", "examples")), handsNothing, namesNothing).kept)
    }

    @Test
    fun `includeBuild names its build by literals only`() {
        assertEquals(listOf("forge", "../logic", "x"), PathIgnore.includedBuilds("includeBuild('forge')\npluginManagement { includeBuild(\"../logic\") }\nincludeBuild 'x'"))
        assertEquals(emptyList(), PathIgnore.includedBuilds("include(\"a\")\ngradle.includedBuilds"))
        assertNull(PathIgnore.includedBuilds("includeBuild(file(\"forge\"))"))
        assertNull(PathIgnore.includedBuilds("includeBuild(\"${'$'}rootDir/forge\")"))
    }

    @Test
    fun `asciidoc and release notes are defaults`(@TempDir root: File) {
        val paths = listOf("guide/x.adoc", "RELEASE_NOTES.txt", "RELEASE-NOTES.md", "sub/RELEASE_NOTES")
        assertEquals(paths.sorted(), PathIgnore.apply(paths, withDefaults(root), handsUnknown, namesNothing).ignored.map { it.path })
    }

    @Test
    fun `documentation under a src directory that names no source set of a fully reported module is left out`(@TempDir root: File) {
        val declaration = PathIgnore.Declaration(
            emptyList(), root, emptyList(), emptyList(), emptySet(), PathIgnore.DEFAULTS,
            moduleDirs = listOf("", "doc", "mongo", "app"),
            sourceSetNames = mapOf("" to setOf("main", "test"), "doc" to setOf("main", "test"), "mongo" to setOf("main", "test")),
        )
        val left = listOf("doc/src/en/guide/x.adoc", "mongo/docs/src/docs/asciidoc/x.adoc", "src/docs/x.md")
        val kept = listOf("doc/src/test/resources/x.md", "app/src/foo/x.md", "doc/src/en/notes.txt", "doc/src/x.md", "doc/src/en/README.txt")
        val applied = PathIgnore.apply(left + kept, declaration, handsUnknown, namesNothing)
        assertEquals(left.sorted(), applied.ignored.map { it.path })
        assertTrue(kept.all { it in applied.kept })
        val maven = PathIgnore.Declaration(emptyList(), root, emptyList(), emptyList(), emptySet(), PathIgnore.DEFAULTS, maven = true, moduleDirs = listOf(""))
        assertEquals(listOf("src/changes/x.md"), PathIgnore.apply(listOf("src/changes/x.md"), maven, handsUnknown, namesNothing).kept)
    }

    @Test
    fun `defaults off turn the nested build off with the others`(@TempDir root: File) {
        file(root, "forge/settings.gradle")
        val project = ProjectBuilder.builder().withProjectDir(root).build()
        file(root, "settings.gradle")
        assertNull(io.github.zeuspizza.yoriwake.gradle.wiring.pathIgnoreDeclaration(project, emptyList(), false, emptyList(), listOf("HEAD"), listOf("forge/x.yaml"), null))
        val on = io.github.zeuspizza.yoriwake.gradle.wiring.pathIgnoreDeclaration(project, emptyList(), true, emptyList(), listOf("HEAD"), listOf("forge/x.yaml"), null)
        assertEquals(emptyList(), on!!.includedBuildDirs)
    }

    private fun node(
        root: File,
        moduleDirs: List<String> = listOf("", "lib"),
        maven: Boolean = false,
        sourceSetNames: Map<String, Set<String>> = emptyMap(),
    ) = PathIgnore.Declaration(
        emptyList(), root, emptyList(), emptyList(), emptySet(), PathIgnore.DEFAULTS,
        maven = maven, moduleDirs = moduleDirs, includedBuildDirs = emptyList(), sourceSetNames = sourceSetNames,
    )

    @Test
    fun `the files of a Node project beside the build are left out by default, its src too`(@TempDir root: File) {
        file(root, "ui/package.json")
        file(root, "ui/packages/ds/package.json")
        val paths = listOf("ui/src/App.vue", "ui/package-lock.json", "ui/packages/ds/src/x.ts", "lib/src/main/java/A.java")
        val applied = PathIgnore.apply(paths, node(root), handsNothing, namesNothing)
        assertEquals(listOf("lib/src/main/java/A.java"), applied.kept)
        assertEquals(setOf("default:node-project"), applied.ignored.map { it.label }.toSet())
        assertEquals("ui", PathIgnore.nodeProjectRoot("ui/packages/ds/src/x.ts", node(root)))
        // The console says nothing of another build for a Node project.
        assertTrue(PathIgnoreReport.lines(applied, File(root, "map"), LetterCase.TOLD_APART).none { "a build of its own" in it })
        assertTrue(applied.ignored.all { it.nestedRoot == null })
    }

    @Test
    fun `a package json at the root, under src, at a module or holding one makes no Node project`(@TempDir root: File) {
        listOf("", "src/main/frontend/", "docs-client/", "web/").forEach { file(root, "${it}package.json") }
        val declaration = node(root, moduleDirs = listOf("", "docs-client", "web/server"))
        val paths = listOf("tools/x.js", "src/x.ts", "src/main/frontend/x.ts", "docs-client/x.ts", "web/x.ts")
        assertTrue(paths.all { PathIgnore.nodeProjectRoot(it, declaration) == null }, "no Node project")
        assertEquals(paths, PathIgnore.apply(paths, declaration, handsNothing, namesNothing).kept)
    }

    @Test
    fun `a Node project inside a nested build is the nested build's`(@TempDir root: File) {
        file(root, "forge/settings.gradle")
        file(root, "forge/ui/package.json")
        val applied = PathIgnore.apply(listOf("forge/ui/x.ts"), node(root), handsNothing, namesNothing)
        assertEquals(listOf("default:nested-build"), applied.ignored.map { it.label })
    }

    @Test
    fun `a build file in a Node project stays, its siblings go`(@TempDir root: File) {
        file(root, "ui/package.json")
        val applied = PathIgnore.apply(listOf("ui/build.gradle", "ui/x.ts"), node(root), handsNothing, namesNothing)
        assertEquals(listOf("ui/build.gradle"), applied.kept)
        assertEquals(Protection.BUILD_FILE, applied.notIgnored.single().protection)
    }

    @Test
    fun `a Node project handed to tests or run by a Node tool a test class names keeps every file`(@TempDir root: File) {
        file(root, "ui/package.json")
        val paths = listOf("ui/src/App.vue", "ui/package.json")
        val handed = PathIgnore.apply(paths, node(root), { listOf(File(root, "ui/dist")) }, namesNothing)
        assertEquals(setOf(Protection.HANDED_TO_TESTS), handed.notIgnored.map { it.protection }.toSet())
        assertEquals(paths, handed.kept)
        assertEquals(paths, PathIgnore.apply(paths, node(root), { error("unreadable") }, namesNothing).kept)
        assertEquals(paths, PathIgnore.apply(paths, node(root), { null }, namesNothing).kept)
        assertEquals(emptyList(), PathIgnore.apply(paths, node(root), { listOf(root, File(root, "lib")) }, namesNothing).kept)
        listOf("npm", "npx", "yarn", "pnpm").forEach { tool ->
            val named = PathIgnore.apply(paths, node(root), handsNothing) { candidates -> candidates.filter { it == tool }.toSet() }
            assertEquals(setOf(Protection.NAMED_IN_CLASSES), named.notIgnored.map { it.protection }.toSet(), tool)
            assertEquals(paths, named.kept, tool)
        }
        assertEquals(paths, PathIgnore.apply(paths, node(root), handsNothing) { error("unsearchable") }.kept)
        assertEquals(paths, PathIgnore.apply(paths, node(root), handsNothing) { null }.kept)
        val byName = PathIgnore.apply(paths, node(root), handsNothing) { candidates -> candidates.filter { it == "ui/package.json" }.toSet() }
        assertEquals(listOf("ui/package.json"), byName.kept)
        assertEquals(Protection.NAMED_IN_CLASSES, byName.notIgnored.single().protection)
    }

    @Test
    fun `a class naming node keeps a Node project's files only when the build is strict about Node`(@TempDir root: File) {
        file(root, "ui/package.json")
        val paths = listOf("ui/check.js", "ui/x.ts")
        val namesNode: (Collection<String>) -> Set<String> = { candidates -> candidates.filter { it == "node" }.toSet() }
        assertEquals(paths, PathIgnore.apply(paths, node(root), handsNothing, namesNode).ignored.map { it.path })
        val strict = PathIgnore.Declaration(
            emptyList(), root, emptyList(), emptyList(), emptySet(), PathIgnore.DEFAULTS,
            moduleDirs = listOf(""), includedBuildDirs = emptyList(), nodeStrict = true,
        )
        val kept = PathIgnore.apply(paths, strict, handsNothing, namesNode)
        assertEquals(paths, kept.kept)
        assertEquals(setOf(Protection.NAMED_IN_CLASSES), kept.notIgnored.map { it.protection }.toSet())
        assertTrue(strict.withOutsideRoot(emptySet()).nodeStrict)
        assertEquals(paths, PathIgnore.apply(paths, strict, handsNothing, namesNothing).ignored.map { it.path })
    }

    @Test
    fun `defaults off or an included build of unknown name turn the Node project off`(@TempDir root: File) {
        file(root, "ui/package.json")
        val off = PathIgnore.Declaration(emptyList(), root, emptyList(), emptyList(), emptySet(), includedBuildDirs = null)
        assertFalse(off.matches("ui/x.ts"))
        assertEquals(listOf("ui/x.ts"), PathIgnore.apply(listOf("ui/x.ts"), off, handsNothing, namesNothing).kept)
        // An includeBuild by a computed name may name the directory: no Node project then.
        val unknown = PathIgnore.Declaration(emptyList(), root, emptyList(), emptyList(), emptySet(), PathIgnore.DEFAULTS, includedBuildDirs = null)
        assertNull(PathIgnore.nodeProjectRoot("ui/x.ts", unknown))
    }

    @Test
    fun `on Maven a Node project's files go, its src stays`(@TempDir root: File) {
        file(root, "ui/package.json")
        val applied = PathIgnore.apply(listOf("ui/package.json", "ui/src/App.vue"), node(root, maven = true), handsNothing, namesNothing)
        assertEquals(listOf("ui/package.json"), applied.ignored.map { it.path })
        assertEquals(Protection.SOURCE_SET, applied.notIgnored.single().protection)
    }

    @Test
    fun `docs-site sources and API dumps are defaults, docs-site sources narrow under src as documentation`(@TempDir root: File) {
        val left = listOf(
            "website/docs/x.mdx", "mkdocs.yml", "framework-docs/antora-playbook.yml",
            "kotest-property/api/kotest-property.api", "engine/api/jvm/engine.api", "engine/api/engine.klib.api",
            "module/src/docs/x.mdx",
        )
        val kept = listOf("core/src/test/resources/api/sample.api", "other/src/docs/x.mdx", "api.txt", "mkdocs.yaml")
        val declaration = node(root, moduleDirs = listOf("", "module", "core", "other"), sourceSetNames = mapOf("module" to setOf("main", "test")))
        val applied = PathIgnore.apply(left + kept, declaration, handsNothing, namesNothing)
        assertEquals(left.sorted(), applied.ignored.map { it.path })
        assertEquals(kept, applied.kept)
        assertEquals(setOf(Protection.SOURCE_SET), applied.notIgnored.map { it.protection }.toSet())
        assertTrue(PathIgnore.DEFAULTS.all { PathIgnore.problem(it) == null })
    }

    @Test
    fun `the gate puts back a Node project's files and the new globs as any default`(@TempDir root: File) {
        file(root, "ui/package.json")
        val paths = listOf("ui/x.ts", "site/x.mdx", "a/api/a.api")
        val applied = PathIgnore.apply(paths, node(root), handsNothing, namesNothing)
        assertEquals(paths.sorted(), applied.ignored.map { it.path })
        val inputs = PathIgnore.gated(applied, { true }, { listOf("ui/dist/x.js") })
        assertEquals(setOf(Protection.TASK_INPUT), inputs.notIgnored.map { it.protection }.toSet())
        assertEquals(paths.toSet(), inputs.kept.toSet())
        val unrecorded = PathIgnore.gated(applied, { false }, { emptyList() })
        assertEquals(setOf(Protection.NO_READ_EVIDENCE), unrecorded.notIgnored.map { it.protection }.toSet())
        assertEquals(paths.toSet(), unrecorded.kept.toSet())
    }

    @Test
    fun `a default entry is written with its prefix in the change set`() {
        assertEquals("docs/x.md\tdefault:docs/", PathIgnore.encode(PathIgnore.Ignored("docs/x.md", "docs/", default = true)))
    }

    @Test
    fun `an encoded item keeps commas and percent signs apart from the list`() {
        assertEquals("a%2Cb%25c.md\tdocs/**", PathIgnore.encode(PathIgnore.Ignored("a,b%c.md", "docs/**")))
        assertNull(PathIgnore.problem("docs/**"))
    }
}
