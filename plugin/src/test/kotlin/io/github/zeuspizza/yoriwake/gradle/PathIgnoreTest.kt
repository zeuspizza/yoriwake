package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore.Protection
import io.github.zeuspizza.yoriwake.gradle.change.validated
import io.github.zeuspizza.yoriwake.gradle.report.PathIgnoreReport
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.gradle.api.InvalidUserDataException
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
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
        val lines = PathIgnoreReport.lines(applied, File(root, "no-map"))
        assertTrue(lines.any { "nothing can show that the paths pathIgnore left out are unread" in it }, "$lines")
        assertEquals(PathIgnore.Evidence.NO_READ_EVIDENCE, PathIgnoreReport.evidence(applied, File(root, "no-map"))["docs/a.md"])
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
        fun read(vararg rows: String) = PathIgnore.readLocations(reads(*rows)!!, listOf("a/classes/x.list", "a/libs/a.jar!/y.list", "a/f.zip"))

        assertEquals(emptySet(), read("a/classes/other.list", "a/libs/a.jar!/other.list", "a/class", "a/libs/a.jar2!/y.list", "a/f.zip2"))
        assertEquals(setOf("a/classes/x.list", "a/libs/a.jar!/y.list"), read("a/classes/x.list", "a/libs/a.jar!/y.list"))
        assertEquals(setOf("a/classes/x.list"), read("a/classes"))
        assertEquals(setOf("a/libs/a.jar!/y.list"), read("a/libs/a.jar"))
        assertEquals(setOf("a/f.zip"), read("a/f.zip!/paths.txt"))
        assertEquals(setOf("a/classes/x.list", "a/libs/a.jar!/y.list", "a/f.zip"), read("*"))
        assertNull(reads("a/classes/other.list", recorded = false))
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
        assertTrue(PathIgnoreReport.lines(applied, File(root, "map")).any { it.startsWith("forge holds a build of its own") })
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
        val unknown = PathIgnore.apply(paths, nested(root), { null }, namesNothing)
        assertEquals(Protection.HANDED_TO_TESTS, unknown.notIgnored.single().protection)
        assertEquals(paths, PathIgnore.apply(paths, nested(root), { listOf(root, File(root, "lib")) }, namesNothing).ignored.map { it.path })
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
        assertTrue(PathIgnoreReport.lines(applied, File(root, "map")).none { "a build of its own" in it })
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
