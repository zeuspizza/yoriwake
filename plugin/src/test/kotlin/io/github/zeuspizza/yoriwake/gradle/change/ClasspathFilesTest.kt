package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.gradle.makeReadable
import io.github.zeuspizza.yoriwake.gradle.makeUnreadable
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ClasspathFilesTest {

    private fun jar(target: File, time: Long, vararg entries: Pair<String, String>): File {
        target.parentFile.mkdirs()
        ZipOutputStream(target.outputStream()).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name).apply { this.time = time })
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return target
    }

    private fun file(root: File, path: String, content: String) =
        File(root, path).apply { parentFile.mkdirs(); writeText(content) }

    private fun found(walk: ClasspathFiles.Walk) = assertIs<ClasspathFiles.Walk.Found>(walk).digests

    /** [found] without the rows that are no file (a manifest's attributes, a jar's directory entries), for tests about which files are walked. */
    private fun files(walk: ClasspathFiles.Walk) = found(walk).filterKeys { row ->
        listOf(ClasspathFiles.EXPOSED_SUFFIX, ClasspathFiles.ATTRIBUTES_SUFFIX, ClasspathFiles.DIRECTORIES_SUFFIX).none(row::endsWith)
    }

    @Test
    fun `a resource directory and an own jar give a row per non-class file, the jar per entry`(@TempDir root: File) {
        val resources = File(root, "app/build/resources/test")
        file(resources, "info.properties", "info=a\n")
        file(resources, "nested/data.json", "{}")
        file(resources, "dev/sample/Ignored.class", "bytes")
        val lib = jar(
            File(root, "lib/build/libs/lib.jar"), 0L,
            "META-INF/MANIFEST.MF" to "Build-Revision: r1\n",
            "dev/lib/Lib.class" to "bytes",
        )

        val digests = found(ClasspathFiles.walk(listOf(resources, lib), listOf(), root))

        assertEquals(
            setOf(
                "app/build/resources/test/info.properties",
                "app/build/resources/test/nested/data.json",
                "lib/build/libs/lib.jar!/META-INF/MANIFEST.MF",
                "lib/build/libs/lib.jar!/META-INF/MANIFEST.MF${ClasspathFiles.EXPOSED_SUFFIX}",
                "lib/build/libs/lib.jar!/META-INF/MANIFEST.MF${ClasspathFiles.ATTRIBUTES_SUFFIX}",
                "lib/build/libs/lib.jar${ClasspathFiles.DIRECTORIES_SUFFIX}",
            ),
            digests.keys,
        )
    }

    private fun manifestRows(root: File, manifest: String): Map<String, String> {
        val lib = jar(File(root, "lib.jar"), 0L, "META-INF/MANIFEST.MF" to manifest)
        return found(ClasspathFiles.walk(listOf(lib), listOf(), root))
    }

    @Test
    fun `a stamp the class loader does not take moves the manifest and not its loaded attributes`(@TempDir root: File) {
        val before = manifestRows(root, "Manifest-Version: 1.0\nImplementation-Version: 1\nBuild-Time: t1\n")
        val after = manifestRows(root, "Manifest-Version: 1.0\nImplementation-Version: 1\nBuild-Time: t2\n")

        assertEquals(mapOf("lib.jar!/META-INF/MANIFEST.MF" to "changed"), ClasspathFiles.compare(before, after).files)
    }

    @Test
    fun `an attribute the class loader takes moves the manifest's loaded attributes too`(@TempDir root: File) {
        for (name in listOf("Class-Path", "Multi-Release", "Automatic-Module-Name", "Implementation-Version", "Sealed")) {
            val before = manifestRows(root, "Manifest-Version: 1.0\n$name: a\n")
            val after = manifestRows(root, "Manifest-Version: 1.0\n$name: b\n")

            assertEquals(
                setOf("lib.jar!/META-INF/MANIFEST.MF", "lib.jar!/META-INF/MANIFEST.MF${ClasspathFiles.EXPOSED_SUFFIX}"),
                ClasspathFiles.compare(before, after).files.keys,
                name,
            )
        }
    }

    @Test
    fun `a package's section counts as the main section does`(@TempDir root: File) {
        val before = manifestRows(root, "Manifest-Version: 1.0\n\nName: dev/lib/\nSpecification-Version: 1\n")
        val after = manifestRows(root, "Manifest-Version: 1.0\n\nName: dev/lib/\nSpecification-Version: 2\n")

        assertTrue(
            "lib.jar!/META-INF/MANIFEST.MF${ClasspathFiles.EXPOSED_SUFFIX}" in ClasspathFiles.compare(before, after).files,
        )
    }

    @Test
    fun `a manifest that does not parse cannot vouch for its loaded attributes`(@TempDir root: File) {
        val rows = manifestRows(root, "not a manifest line without a colon\n")

        assertEquals(ClasspathFiles.UNREADABLE, rows["lib.jar!/META-INF/MANIFEST.MF${ClasspathFiles.EXPOSED_SUFFIX}"])
    }

    @Test
    fun `a directory's manifest is a plain file`(@TempDir root: File) {
        val resources = File(root, "res")
        file(resources, "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nImplementation-Version: 1\n")

        assertEquals(setOf("res/META-INF/MANIFEST.MF"), found(ClasspathFiles.walk(listOf(resources), listOf(), root)).keys)
    }

    @Test
    fun `a dependency jar from outside the root gives no rows`(@TempDir dir: File) {
        val root = File(dir, "project").apply { mkdirs() }
        val dependency = jar(File(dir, "cache/dep.jar"), 0L, "META-INF/MANIFEST.MF" to "x\n")

        assertEquals(emptyMap(), found(ClasspathFiles.walk(listOf(dependency), listOf(), root)))
    }

    @Test
    fun `a module whose build directory lies outside the root still gives rows`(@TempDir dir: File) {
        val root = File(dir, "project").apply { mkdirs() }
        val buildDir = File(dir, "out/app")
        val resources = File(buildDir, "resources/test")
        file(resources, "info.properties", "info=a\n")

        val digests = found(ClasspathFiles.walk(listOf(resources), listOf(buildDir.path), root))

        assertEquals(setOf("../out/app/resources/test/info.properties"), digests.keys)
    }

    @Test
    fun `Gradle's state under the root is not build output`(@TempDir root: File) {
        val agent = jar(File(root, ".gradle/yoriwake-agent/agent.jar"), 0L, "META-INF/MANIFEST.MF" to "x\n")

        assertEquals(emptyMap(), found(ClasspathFiles.walk(listOf(agent), listOf(), root)))
    }

    @Test
    fun `a jar rebuilt with the same entries and new timestamps gives the same rows`(@TempDir root: File) {
        val lib = File(root, "lib/build/libs/lib.jar")
        jar(lib, 0L, "META-INF/MANIFEST.MF" to "Build-Revision: r1\n", "a.txt" to "a")
        val before = found(ClasspathFiles.walk(listOf(lib), listOf(), root))

        jar(lib, 1_700_000_000_000L, "META-INF/MANIFEST.MF" to "Build-Revision: r1\n", "a.txt" to "a")

        assertEquals(before, found(ClasspathFiles.walk(listOf(lib), listOf(), root)))
    }

    /** The rows of `lib.jar`, built with [entries]; one ending in `/` is a directory's. */
    private fun ownJar(root: File, vararg entries: String): Map<String, String> {
        val lib = jar(File(root, "lib.jar"), 0L, *entries.map { it to if (it.endsWith("/")) "" else "x" }.toTypedArray())
        return found(ClasspathFiles.walk(listOf(lib), listOf(), root))
    }

    private val directoriesRow = "lib.jar" + ClasspathFiles.DIRECTORIES_SUFFIX

    @Test
    fun `an own jar moves with a directory's entry gained or lost`(@TempDir root: File) {
        val without = ownJar(root, "a/b/c.txt", "dev/X.class")
        val listed = ownJar(root, "a/", "a/b/", "a/b/c.txt", "dev/", "dev/X.class")
        val gained = ClasspathFiles.compare(without, listed)

        assertEquals(mapOf(directoriesRow to "changed"), gained.files)
        assertEquals(mapOf(directoriesRow to "changed"), ClasspathFiles.compare(listed, without).files)
        // One directory of several, which holds class files alone.
        val classesAlone = ownJar(root, "a/", "a/b/", "a/b/c.txt", "dev/X.class")
        assertEquals(mapOf(directoriesRow to "changed"), ClasspathFiles.compare(classesAlone, listed).files)

        // A test that found no directory read no file, so none can be named as a reader.
        assertEquals(null, gained.traceable(root))
        assertEquals(emptySet(), ClasspathFiles.stamped(gained, listOf("**"), root))
        assertEquals("lib.jar (its directory entries changed)", gained.named())
    }

    @Test
    fun `a package that comes or goes moves no own jar whose directories all have an entry, or none`(@TempDir root: File) {
        val without = ownJar(root, "a/c.txt", "dev/X.class")
        assertEquals(emptyMap(), ClasspathFiles.compare(without, ownJar(root, "a/c.txt", "dev/X.class", "dev/more/Y.class")).files)
        val listed = ownJar(root, "a/", "a/c.txt", "dev/", "dev/X.class")
        val more = ownJar(root, "a/", "a/c.txt", "dev/", "dev/X.class", "dev/more/", "dev/more/Y.class")
        assertEquals(emptyMap(), ClasspathFiles.compare(listed, more).files)
        assertEquals(emptyMap(), ClasspathFiles.compare(more, listed).files)
    }

    @Test
    fun `an empty directory an incremental compiler left behind moves no own jar`(@TempDir root: File) {
        val listed = ownJar(root, "dev/", "dev/X.class")
        val leftover = ownJar(root, "dev/", "dev/X.class", "dev/gone/")
        assertEquals(listed, leftover)
        assertEquals(ownJar(root, "dev/X.class"), ownJar(root, "dev/X.class", "gone/"))
    }

    @Test
    fun `the first package of an own jar without one moves nothing, listed or not`(@TempDir root: File) {
        val empty = ownJar(root, "a.txt")
        assertFalse(directoriesRow in empty, empty.toString())
        assertEquals(emptyMap(), ClasspathFiles.compare(empty, ownJar(root, "a.txt", "dev/X.class")).files)
        assertEquals(emptyMap(), ClasspathFiles.compare(empty, ownJar(root, "a.txt", "dev/", "dev/X.class")).files)
    }

    @Test
    fun `a map recorded before an own jar's directory entries were moves nothing for them`(@TempDir root: File) {
        val now = ownJar(root, "a/", "a/c.txt")
        assertTrue(directoriesRow in now, now.toString())
        val older = now - directoriesRow

        assertEquals(emptyMap(), ClasspathFiles.compare(older, now).files)
        assertEquals(emptyMap(), ClasspathFiles.compare(now, older).files)
    }

    @Test
    fun `a walk over its file budget refuses rather than recording part of the files`(@TempDir root: File) {
        val resources = File(root, "build/resources/test")
        repeat(3) { file(resources, "r$it.txt", "$it") }

        assertIs<ClasspathFiles.Walk.Refused>(ClasspathFiles.walk(listOf(resources), listOf(), root, maxFiles = 2))
    }

    @Test
    fun `a jar that cannot be opened moves as a whole`(@TempDir root: File) {
        val broken = file(root, "lib/build/libs/lib.jar", "not a zip")

        assertEquals(
            mapOf("lib/build/libs/lib.jar" to ClasspathFiles.UNREADABLE),
            found(ClasspathFiles.walk(listOf(broken), listOf(), root)),
        )
    }

    @Test
    fun `what a walked jar's manifest Class-Path names gives rows too, class files included`(@TempDir root: File) {
        val extra = File(root, "app/build/extra")
        val path = jar(File(extra, "path.jar"), 0L, "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\nClass-Path: flavor.jar lib/\n")
        jar(File(extra, "flavor.jar"), 0L, "flavor.properties" to "flavor=a\n", "dev/F.class" to "bytes")
        file(extra, "lib/x.txt", "x")
        file(extra, "lib/dev/Y.class", "bytes")

        val digests = files(ClasspathFiles.walk(listOf(path), listOf(), root))

        assertEquals(
            setOf(
                "app/build/extra/path.jar!/META-INF/MANIFEST.MF",
                "app/build/extra/flavor.jar!/flavor.properties",
                "app/build/extra/flavor.jar!/dev/F.class",
                "app/build/extra/lib/x.txt",
                "app/build/extra/lib/dev/Y.class",
            ),
            digests.keys,
        )
    }

    @Test
    fun `jars whose manifests name each other are walked once each`(@TempDir root: File) {
        val libs = File(root, "build/libs")
        val a = jar(File(libs, "a.jar"), 0L, "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\nClass-Path: b.jar\n")
        jar(File(libs, "b.jar"), 0L, "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\nClass-Path: a.jar\n")

        assertEquals(
            setOf("build/libs/a.jar!/META-INF/MANIFEST.MF", "build/libs/b.jar!/META-INF/MANIFEST.MF"),
            files(ClasspathFiles.walk(listOf(a), listOf(), root)).keys,
        )
    }

    @Test
    fun `a Class-Path entry the walk cannot resolve moves`(@TempDir root: File) {
        val path = jar(File(root, "build/libs/path.jar"), 0L, "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\nClass-Path: %zz\n")

        assertTrue(ClasspathFiles.UNREADABLE in found(ClasspathFiles.walk(listOf(path), listOf(), root)).values)
    }

    @Test
    fun `a Class-Path entry that is not a file URL, or names nothing, gives no rows`(@TempDir root: File) {
        val path = jar(
            File(root, "build/libs/path.jar"), 0L,
            "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\nClass-Path: https://example.com/x.jar missing.jar\n",
        )

        val digests = files(ClasspathFiles.walk(listOf(path), listOf(), root))

        assertEquals(setOf("build/libs/path.jar!/META-INF/MANIFEST.MF"), digests.keys)
        assertTrue(ClasspathFiles.UNREADABLE !in digests.values)
    }

    @Test
    fun `a jar in Gradle's module cache a manifest names gives no rows`(@TempDir dir: File) {
        val root = File(dir, "project").apply { mkdirs() }
        val home = File(dir, "home")
        val cached = jar(File(home, "caches/modules-2/files-2.1/g/a/1/0a/a.jar"), 0L, "a.txt" to "a")
        val path = jar(
            File(root, "build/libs/path.jar"), 0L,
            "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\nClass-Path: ${cached.toURI()}\n",
        )

        assertEquals(
            setOf("build/libs/path.jar!/META-INF/MANIFEST.MF"),
            files(ClasspathFiles.walk(listOf(path), listOf(), root, gradleUserHome = home)).keys,
        )
    }

    @Test
    fun `a directory a manifest names whose path only spells like Gradle's module cache gives rows`(@TempDir dir: File) {
        val root = File(dir, "project").apply { mkdirs() }
        val conf = File(dir, "vendor/caches/modules-2/conf").apply { mkdirs() }
        File(conf, "settings.properties").writeText("mode=a\n")
        val path = jar(
            File(root, "build/libs/path.jar"), 0L,
            "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\nClass-Path: ${conf.toURI()}\n",
        )

        val digests = files(ClasspathFiles.walk(listOf(path), listOf(), root, gradleUserHome = File(dir, "home")))

        assertTrue("../vendor/caches/modules-2/conf/settings.properties" in digests, digests.toString())
    }

    @Test
    fun `a changed, an appeared and a gone file all count as moved`() {
        val moved = ClasspathFiles.compare(
            recorded = mapOf("a" to "1", "b" to "2", "c" to "3"),
            current = mapOf("a" to "1", "b" to "changed", "d" to "4"),
        )

        assertEquals(mapOf("b" to "changed", "c" to "gone", "d" to "appeared"), moved.files)
    }

    @Test
    fun `a file unreadable at either end counts as moved, even unreadable at both`() {
        val unreadable = ClasspathFiles.UNREADABLE

        val moved = ClasspathFiles.compare(
            recorded = mapOf("now" to "1", "then" to unreadable, "both" to unreadable),
            current = mapOf("now" to unreadable, "then" to "1", "both" to unreadable),
        )

        assertEquals(setOf("now", "then", "both"), moved.files.keys)
    }

    @Test
    fun `nothing moved when every digest matches`() {
        assertTrue(ClasspathFiles.compare(mapOf("a" to "1"), mapOf("a" to "1")).isEmpty)
    }

    @Test
    fun `changed non-class files beneath the root are handed to the selector`(@TempDir root: File) {
        file(root, "app/info.properties", "info=b\n")
        val moved = ClasspathFiles.compare(
            recorded = mapOf("app/info.properties" to "1", "lib.jar!/META-INF/MANIFEST.MF" to "1", "lib.jar!/META-INF/MANIFEST.MF${ClasspathFiles.EXPOSED_SUFFIX}" to "e"),
            current = mapOf("app/info.properties" to "2", "lib.jar!/META-INF/MANIFEST.MF" to "2", "lib.jar!/META-INF/MANIFEST.MF${ClasspathFiles.EXPOSED_SUFFIX}" to "e"),
        )

        assertEquals(listOf("app/info.properties", "lib.jar!/META-INF/MANIFEST.MF"), moved.traceable(root))
    }

    @Test
    fun `any move whose readers are not recorded is not handed over`(@TempDir dir: File) {
        val root = File(dir, "project").apply { mkdirs() }
        // Each file exists, so a case is stopped by its own rule: a file that cannot be read counts
        // as an archive and would be stopped by that rule instead.
        file(dir, "elsewhere/a.properties", "a")
        val cases = mapOf(
            "appeared" to (emptyMap<String, String>() to mapOf("a.properties" to "1")),
            "gone" to (mapOf("a.properties" to "1") to emptyMap()),
            "unreadable" to (mapOf("a.properties" to "1") to mapOf("a.properties" to ClasspathFiles.UNREADABLE)),
            "a class file" to (mapOf("x.jar!/A.class" to "1") to mapOf("x.jar!/A.class" to "2")),
            "outside the root" to (mapOf("../elsewhere/a.properties" to "1") to mapOf("../elsewhere/a.properties" to "2")),
            "loaded attributes" to (
                mapOf("x.jar!/META-INF/MANIFEST.MF" to "1", "x.jar!/META-INF/MANIFEST.MF${ClasspathFiles.EXPOSED_SUFFIX}" to "e") to
                    mapOf("x.jar!/META-INF/MANIFEST.MF" to "2", "x.jar!/META-INF/MANIFEST.MF${ClasspathFiles.EXPOSED_SUFFIX}" to "f")
                ),
        )
        for ((case, tables) in cases) {
            assertEquals(null, ClasspathFiles.compare(tables.first, tables.second).traceable(root), case)
        }
    }

    @Test
    fun `a changed file stampedFiles names is no move, and every other move stays`(@TempDir root: File) {
        file(root, "app/build/resources/main/build.properties", "time=2\n")
        file(root, "app/build/resources/main/app.properties", "name=b\n")
        val manifest = "app/build/libs/app.jar!/META-INF/MANIFEST.MF"
        val moved = ClasspathFiles.compare(
            recorded = mapOf(
                "app/build/resources/main/build.properties" to "1", "app/build/resources/main/app.properties" to "1",
                manifest to "1", manifest + ClasspathFiles.EXPOSED_SUFFIX to "e", "gone.properties" to "1",
                "${ClasspathFiles.DEPENDENCY_PREFIX}lib/META-INF/MANIFEST.MF" to "1",
            ),
            current = mapOf(
                "app/build/resources/main/build.properties" to "2", "app/build/resources/main/app.properties" to "2",
                manifest to "2", manifest + ClasspathFiles.EXPOSED_SUFFIX to "f",
                "${ClasspathFiles.DEPENDENCY_PREFIX}lib/META-INF/MANIFEST.MF" to "2",
            ),
        )
        val stamped = listOf("**/build.properties", "**/META-INF/MANIFEST.MF", "**/gone.properties", "**")

        assertEquals(
            setOf("app/build/resources/main/build.properties", manifest),
            ClasspathFiles.stamped(moved, stamped.dropLast(1), root),
        )
        assertEquals(emptySet(), ClasspathFiles.stamped(moved, emptyList(), root))
        // Even `**` leaves what the class loader takes, a dependency and a file that is gone moving.
        assertEquals(
            setOf("app/build/resources/main/build.properties", "app/build/resources/main/app.properties", manifest),
            ClasspathFiles.stamped(moved, listOf("**"), root),
        )
    }

    @Test
    fun `a changed file with a comma in its name is handed over`(@TempDir root: File) {
        // The list reaches the selector escaped, so the comma no longer splits it.
        assertEquals(listOf("a,b.properties"), changed(root, "a,b.properties", "a"))
    }

    /** One file of [path] that changed, written beneath [root] with [content]. */
    private fun changed(root: File, path: String, content: String): List<String>? {
        file(root, path, content)
        return ClasspathFiles.compare(mapOf(path to "1"), mapOf(path to "2")).traceable(root)
    }

    @Test
    fun `a moved source file is not handed over, its reads are recorded as a class's`(@TempDir root: File) {
        for (path in listOf("res/config.groovy", "res/A.java", "res/a.kt", "res/a.scala")) {
            assertEquals(null, changed(root, path, "plain text"), path)
        }
        assertEquals(listOf("res/config.properties"), changed(root, "res/config.properties", "plain text"))
    }

    @Test
    fun `an archive inside a directory is not handed over, by its name or by its content`(@TempDir root: File) {
        assertEquals(null, changed(root, "res/fixture.jar", "plain text"), "an archive by its name")
        assertEquals(null, changed(root, "res/fixture.bin", "PK\u0003\u0004 an archive by its content"),
            "an archive by its content")
        assertEquals(listOf("res/fixture.txt"), changed(root, "res/fixture.txt", "plain text"))
    }

    @Test
    fun `a zip behind a launch script is not handed over, a plain text file is`(@TempDir root: File) {
        File(root, "res/launcher").apply { parentFile.mkdirs() }.outputStream().use { out ->
            out.write("#!/bin/sh\n# runs the archive appended to this script\n".toByteArray())
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("greeting.txt"))
                zip.write("clean\n".toByteArray())
                zip.closeEntry()
            }
        }
        file(root, "res/notes.txt", "a plain text file, longer than a zip's end record")

        val launcher = ClasspathFiles.compare(mapOf("res/launcher" to "1"), mapOf("res/launcher" to "2"))
        val notes = ClasspathFiles.compare(mapOf("res/notes.txt" to "1"), mapOf("res/notes.txt" to "2"))

        assertEquals(null, launcher.traceable(root))
        assertEquals(listOf("res/notes.txt"), notes.traceable(root))
    }

    @Test
    fun `a manifest's loaded attributes are named on the manifest`() {
        val moved = ClasspathFiles.compare(
            recorded = mapOf("x.jar!/META-INF/MANIFEST.MF" to "1"),
            current = mapOf("x.jar!/META-INF/MANIFEST.MF" to "1", "x.jar!/META-INF/MANIFEST.MF${ClasspathFiles.EXPOSED_SUFFIX}" to "e"),
        )

        assertEquals("x.jar!/META-INF/MANIFEST.MF (its loaded attributes appeared)", moved.named())
    }

    @Test
    fun `a read is keyed as the walk keys the file it read`(@TempDir dir: File) {
        val root = File(dir, "root").apply { mkdirs() }
        val link = java.nio.file.Files.createSymbolicLink(File(dir, "link").toPath(), root.toPath()).toFile()
        File(root, "app/info.properties").apply { parentFile.mkdirs(); writeText("a") }

        assertEquals("app/info.properties", ClasspathFiles.keyOf(root, File(root, "app/info.properties").absolutePath))
        assertEquals("app/info.properties", ClasspathFiles.keyOf(root, File(link, "app/info.properties").absolutePath))
        assertEquals("lib.jar!/x.properties", ClasspathFiles.keyOf(root, File(root, "lib.jar").absolutePath + "!/x.properties"))
        assertEquals(null, ClasspathFiles.keyOf(root, File(dir, "elsewhere.txt").absolutePath))
    }

    @Test
    fun `the resolved name a read is also recorded under keys as the walk keys the file`(@TempDir root: File) {
        val file = File(root, "app/info.properties").apply { parentFile.mkdirs(); writeText("a") }
        val link = java.nio.file.Files.createSymbolicLink(File(root, "alias").toPath(), File(root, "app").toPath())
        val resolved = file.toPath().toRealPath().toString()
        java.nio.file.Files.delete(link)

        assertEquals("app/info.properties", ClasspathFiles.keyOf(root, resolved))
        // The path as given no longer leads to the file once the link is gone.
        assertNotEquals("app/info.properties", ClasspathFiles.keyOf(root, File(link.toFile(), "info.properties").absolutePath))
    }

    @Test
    fun `seven moved files name five and count the rest`() {
        val moved = ClasspathFiles.compare(emptyMap(), (1..7).associate { "f$it" to "$it" })

        assertEquals(
            "f1 (appeared), f2 (appeared), f3 (appeared), f4 (appeared), f5 (appeared) and 2 more",
            moved.named(),
        )
    }

    private fun git(dir: File, vararg args: String) {
        val exit = ProcessBuilder(listOf("git", "-c", "user.email=t@example.com", "-c", "user.name=t") + args)
            .directory(dir).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
        assertEquals(0, exit, "git ${args.joinToString(" ")}")
    }

    /**
     * A repository at [root] with `src/test/resources/a.txt` committed with `\n` and [attributes] as
     * `.gitattributes` when given, then checked out again under `core.autocrlf` as [autocrlf].
     */
    private fun repository(root: File, autocrlf: String = "true", attributes: String? = null): File {
        git(root, "init", "-q")
        git(root, "config", "core.autocrlf", "false")
        file(root, "src/test/resources/a.txt", "one\ntwo\n")
        attributes?.let { file(root, ".gitattributes", it) }
        git(root, "add", ".")
        git(root, "commit", "-q", "-m", "base")
        git(root, "config", "core.autocrlf", autocrlf)
        File(root, "src/test/resources/a.txt").delete()
        git(root, "checkout", "--", "src/test/resources/a.txt")
        return root
    }

    /** The digest the walk records for a copy of a.txt under build/resources/test with [content]. */
    private fun copyDigest(root: File, content: String, name: String = "a.txt"): String? {
        val resources = File(root, "build/resources/test")
        resources.deleteRecursively()
        file(resources, name, content)
        return found(ClasspathFiles.walk(listOf(resources), listOf(), root))["build/resources/test/$name"]
    }

    @Test
    fun `a copy of a tracked text file digests the same whatever its line endings`(@TempDir root: File) {
        repository(root)

        assertEquals(copyDigest(root, "one\ntwo\n"), copyDigest(root, "one\r\ntwo\r\n"))
    }

    @Test
    fun `the same holds for the copy inside an own jar`(@TempDir root: File) {
        repository(root)
        fun jarDigest(content: String) = found(
            ClasspathFiles.walk(listOf(jar(File(root, "build/libs/x.jar"), 0L, "a.txt" to content)), listOf(), root)
        )["build/libs/x.jar!/a.txt"]

        assertEquals(jarDigest("one\ntwo\n"), jarDigest("one\r\ntwo\r\n"))
    }

    @Test
    fun `a file without a carriage return digests by its bytes, as before`(@TempDir root: File) {
        repository(root)
        val bytes = java.security.MessageDigest.getInstance("SHA-256").digest("one\ntwo\n".toByteArray())
            .joinToString("") { "%02x".format(it) }

        assertEquals(bytes, copyDigest(root, "one\ntwo\n"))
    }

    @Test
    fun `a pinned, unset or binary path keeps its bytes digest`(@TempDir dir: File) {
        for (attributes in listOf("*.txt eol=lf\n", "*.txt -text\n", "*.txt binary\n")) {
            val root = File(dir, attributes.filter(Char::isLetter)).apply { mkdirs() }
            repository(root, attributes = attributes)

            assertNotEquals(copyDigest(root, "one\ntwo\n"), copyDigest(root, "one\r\ntwo\r\n"), attributes)
        }
    }

    @Test
    fun `a file no tracked blob matches, or matched at another path, keeps its bytes digest`(@TempDir root: File) {
        repository(root)

        // Generated: its content is no tracked file's.
        assertNotEquals(copyDigest(root, "gen\n"), copyDigest(root, "gen\r\n"))
        // a.txt's content under another name is not a copy of a.txt.
        assertNotEquals(copyDigest(root, "one\ntwo\n", "b.txt"), copyDigest(root, "one\r\ntwo\r\n", "b.txt"))
    }

    @Test
    fun `a file committed with carriage returns keeps its bytes digest`(@TempDir root: File) {
        git(root, "init", "-q")
        git(root, "config", "core.autocrlf", "false")
        file(root, "src/test/resources/a.txt", "one\r\ntwo\r\n")
        git(root, "add", ".")
        git(root, "commit", "-q", "-m", "base")
        git(root, "config", "core.autocrlf", "true")

        assertNotEquals(copyDigest(root, "one\ntwo\n"), copyDigest(root, "one\r\ntwo\r\n"))
    }

    @Test
    fun `a copy with carriage returns git did not write keeps its bytes digest`(@TempDir root: File) {
        // Checked out with '\n': the '\r\n' in the copy came from the build, not from git.
        repository(root, autocrlf = "false")

        assertNotEquals(copyDigest(root, "one\ntwo\n"), copyDigest(root, "one\r\ntwo\r\n"))
    }

    @Test
    fun `the working tree's file decides, whatever setting put its carriage returns there`(@TempDir root: File) {
        // `* text eol=crlf`, with core.autocrlf off: git still writes '\r\n'.
        repository(root, autocrlf = "false", attributes = "*.txt text eol=crlf\n")

        assertEquals(copyDigest(root, "one\ntwo\n"), copyDigest(root, "one\r\ntwo\r\n"))
    }

    @Test
    fun `outside a git work tree, or when git fails, every file keeps its bytes digest`(@TempDir root: File) {
        assertNotEquals(copyDigest(root, "one\ntwo\n"), copyDigest(root, "one\r\ntwo\r\n"))

        repository(root)
        val resources = File(root, "build/resources/test").apply { deleteRecursively() }
        file(resources, "a.txt", "one\r\ntwo\r\n")
        val failing = found(ClasspathFiles.walk(listOf(resources), listOf(), root, text = TrackedText(root) { null }))
        assertNotEquals(copyDigest(root, "one\ntwo\n"), failing["build/resources/test/a.txt"])
    }

    /** A [TrackedText] at [root] that counts its index listings. */
    private class CountedText(root: File, byBytes: Boolean = false) {
        var listings = 0
        val text = TrackedText(root, byBytes) { arguments ->
            if ("--stage" in arguments) listings++
            ChangeDetection.rawGit(root, arguments)
        }
    }

    @Test
    fun `compared by bytes, a copy git converted keeps its bytes digest and git is not asked`(@TempDir root: File) {
        repository(root)
        val resources = File(root, "build/resources/test").apply { mkdirs() }
        file(resources, "a.txt", "one\r\ntwo\r\n")
        val counted = CountedText(root, byBytes = true)

        val strict = found(ClasspathFiles.walk(listOf(resources), listOf(), root, text = counted.text))

        val bytes = java.security.MessageDigest.getInstance("SHA-256").digest("one\r\ntwo\r\n".toByteArray())
            .joinToString("") { "%02x".format(it) }
        assertEquals(bytes, strict["build/resources/test/a.txt"])
        assertEquals(0, counted.listings)
    }

    @Test
    fun `a stamp taken by bytes never equals one that leaves line endings out, even of the same bytes`(@TempDir root: File) {
        repository(root, autocrlf = "false")
        val resources = File(root, "build/resources/test").apply { mkdirs() }
        file(resources, "a.txt", "one\ntwo\n")
        fun stamp(byBytes: Boolean) = io.github.zeuspizza.yoriwake.gradle.capture.SelectionRecord.classpathDigest(
            listOf(resources), root, File(root, "../m2").absoluteFile, TrackedText(root, byBytes),
        )

        assertNotEquals(stamp(byBytes = false), stamp(byBytes = true))
        assertEquals(stamp(byBytes = true), stamp(byBytes = true))
        assertFalse(ClasspathFiles.BY_BYTES in found(ClasspathFiles.walk(listOf(resources), listOf(), root)))
    }

    @Test
    fun `one execution's stamp and tables list the index once and digest as fresh readings do`(@TempDir root: File) {
        repository(root)
        val resources = File(root, "build/resources/test").apply { mkdirs() }
        file(resources, "a.txt", "one\r\ntwo\r\n")
        val home = File(root, "../m2").absoluteFile
        val counted = CountedText(root)

        val stamp = io.github.zeuspizza.yoriwake.gradle.capture.SelectionRecord.classpathDigest(listOf(resources), root, home, counted.text)
        val selecting = found(ClasspathFiles.table(listOf(resources), listOf(), root, mapOf(), text = counted.text))
        val capture = found(ClasspathFiles.table(listOf(resources), listOf(), root, mapOf(), text = counted.text))

        assertEquals(1, counted.listings)
        assertEquals(io.github.zeuspizza.yoriwake.gradle.capture.SelectionRecord.classpathDigest(listOf(resources), root, home), stamp)
        assertEquals(found(ClasspathFiles.table(listOf(resources), listOf(), root, mapOf())), selecting)
        assertEquals(selecting, capture)
        assertEquals(copyDigest(root, "one\ntwo\n"), selecting["build/resources/test/a.txt"])
    }

    @Test
    fun `a copy no tracked blob matches keeps its bytes digest with a shared reading`(@TempDir root: File) {
        repository(root)
        val resources = File(root, "build/resources/test").apply { mkdirs() }
        file(resources, "a.txt", "one\r\ntwo\r\n")
        file(resources, "gen.txt", "gen\r\n")
        val counted = CountedText(root)

        val shared = found(ClasspathFiles.walk(listOf(resources), listOf(), root, text = counted.text))
        val again = found(ClasspathFiles.walk(listOf(resources), listOf(), root, text = counted.text))

        val bytes = java.security.MessageDigest.getInstance("SHA-256").digest("gen\r\n".toByteArray())
            .joinToString("") { "%02x".format(it) }
        assertEquals(bytes, shared["build/resources/test/gen.txt"])
        assertEquals(shared, again)
        assertEquals(1, counted.listings)
    }

    /** A machine: a root, a Gradle user home and a user home, each in its own directory under [base]. */
    private class Machine(base: File) {
        val root = File(base, "work/sample").apply { mkdirs() }
        val gradleHome = File(base, "gradle-home").apply { mkdirs() }
        val home = File(base, "user").apply { mkdirs() }
        val repository = File(base, "m2/repository").apply { mkdirs() }
        val homes = mapOf(
            ClasspathFiles.GRADLE_USER_HOME to gradleHome,
            ClasspathFiles.PROJECT_CACHE_DIR to File(root, ".gradle"),
            ClasspathFiles.MAVEN_REPOSITORY to repository,
            ClasspathFiles.USER_HOME to home,
        )

        fun table(vararg classpath: File) = ClasspathFiles.table(classpath.toList(), listOf(), root, homes)
    }

    private fun dependencies(walk: ClasspathFiles.Walk) =
        found(walk).filterKeys { it.startsWith(ClasspathFiles.DEPENDENCY_PREFIX) }

    private val moduleJar = "caches/modules-2/files-2.1/org.apache.commons/commons-lang3/3.17.0/abc/commons-lang3-3.17.0.jar"

    @Test
    fun `a module-cache jar is named by its path under the Gradle user home and never opened`(@TempDir base: File) {
        val machine = Machine(base)
        val unreadable = File(machine.gradleHome, moduleJar).apply { parentFile.mkdirs(); mkdirs() }

        val first = dependencies(machine.table(unreadable))
        val second = dependencies(machine.table(unreadable))

        assertTrue("dependency:<gradle-module-cache>/${moduleJar.substringAfter("files-2.1/")}" in first, first.toString())
        assertTrue(ClasspathFiles.compare(first, second).isEmpty)
        assertTrue(first.values.none { it == ClasspathFiles.UNREADABLE }, first.toString())
    }

    @Test
    fun `the same table from two Gradle user homes and two roots compares equal`(@TempDir base: File) {
        val tables = listOf("one", "two").map { name ->
            val machine = Machine(File(base, name))
            val module = jar(File(machine.gradleHome, moduleJar), 0L, "a.txt" to "a")
            val agent = jar(File(machine.root, ".gradle/yoriwake-agent/yoriwake-agent.jar"), 0L, "agent.txt" to "agent")
            val local = jar(File(machine.home, "libs/local.jar"), 0L, "local.txt" to "local")
            val resources = File(machine.root, "build/resources/test").apply { mkdirs() }
            file(resources, "info.properties", "info=a")
            found(machine.table(resources, module, agent, local))
        }

        assertEquals(tables[0], tables[1])
        assertTrue(ClasspathFiles.DEPENDENCY_ORDER in tables[0])
        assertTrue(tables[0].keys.none { "yoriwake-agent" in it }, tables[0].toString())
        assertTrue("dependency:<outside>/local.jar" in tables[0], tables[0].toString())
    }

    @Test
    fun `a read-only module cache keys a jar as the Gradle user home's does`(@TempDir base: File) {
        val machine = Machine(base)
        val home = jar(File(machine.gradleHome, moduleJar), 0L, "a.txt" to "a")
        val readOnly = File(base, "ro-cache/${moduleJar.removePrefix("caches/")}").also { it.parentFile.mkdirs(); home.copyTo(it) }

        assertEquals(dependencies(machine.table(home)), dependencies(machine.table(readOnly)))
    }

    @Test
    fun `a jar that no zip reader opens is read by its bytes`(@TempDir base: File) {
        val machine = Machine(base)
        val empty = File(base, "tools/empty.jar").apply { parentFile.mkdirs(); writeBytes(ByteArray(0)) }

        val table = dependencies(machine.table(empty))

        assertTrue(table.values.none { it == ClasspathFiles.UNREADABLE }, table.toString())
    }

    private val releasedJar = "org/apache/commons/lang3/3.17.0/lang3-3.17.0.jar"

    @Test
    fun `a released Maven repository jar overwritten with other bytes moves its row`(@TempDir base: File) {
        val machine = Machine(base)
        val lang3 = jar(File(machine.repository, releasedJar), 0L, "a.txt" to "a")
        val before = found(machine.table(lang3))
        assertTrue(ClasspathFiles.compare(before, found(machine.table(lang3))).isEmpty)

        jar(lang3, 0L, "a.txt" to "b")

        assertEquals(
            mapOf("dependency:<maven-repository>/$releasedJar" to "changed"),
            ClasspathFiles.compare(before, found(machine.table(lang3))).files,
        )
    }

    @Test
    fun `the same released Maven jar on two machines compares equal`(@TempDir base: File) {
        val tables = listOf("one", "two").map { name ->
            val machine = Machine(File(base, name))
            found(machine.table(jar(File(machine.repository, releasedJar), 0L, "a.txt" to "a")))
        }

        assertEquals(tables[0], tables[1])
    }

    private val generatedJar = "caches/8.14.2/generated-gradle-jars/gradle-api-8.14.2.jar"

    @Test
    fun `a generated Gradle jar with other bytes moves its row, and the same jar under two Gradle user homes compares equal`(
        @TempDir base: File,
    ) {
        val tables = listOf("one", "two").map { name ->
            val machine = Machine(File(base, name))
            found(machine.table(jar(File(machine.gradleHome, generatedJar), 0L, "a.txt" to "a")))
        }
        assertEquals(tables[0], tables[1])

        val machine = Machine(File(base, "one"))
        val generated = jar(File(machine.gradleHome, generatedJar), 0L, "a.txt" to "b")

        assertEquals(
            mapOf("dependency:<gradle-user-home>/$generatedJar" to "changed"),
            ClasspathFiles.compare(tables[0], found(machine.table(generated))).files,
        )
    }

    @Test
    fun `a wrapper distribution's jar with other bytes moves its row`(@TempDir base: File) {
        val machine = Machine(base)
        val relative = "wrapper/dists/gradle-8.14.2-bin/abc123/gradle-8.14.2/lib/gradle-core-8.14.2.jar"
        val distribution = jar(File(machine.gradleHome, relative), 0L, "a.txt" to "a")
        val before = found(machine.table(distribution))

        jar(distribution, 0L, "a.txt" to "b")

        assertEquals(
            mapOf("dependency:<gradle-user-home>/$relative" to "changed"),
            ClasspathFiles.compare(before, found(machine.table(distribution))).files,
        )
    }

    @Test
    fun `a jar the build keeps under the project cache directory with other bytes moves its row`(@TempDir base: File) {
        val machine = Machine(base)
        val tool = jar(File(machine.root, ".gradle/tools/tool.jar"), 0L, "a.txt" to "a")
        val before = found(machine.table(tool))

        jar(tool, 0L, "a.txt" to "b")

        assertEquals(
            mapOf("dependency:<project-cache-dir>/tools/tool.jar" to "changed"),
            ClasspathFiles.compare(before, found(machine.table(tool))).files,
        )
    }

    @Test
    fun `a released version in mavenLocal under the user's home moves with its entries, not their timestamps`(@TempDir base: File) {
        val machine = Machine(base)
        val relative = ".m2/repository/$releasedJar"
        val local = jar(File(machine.home, relative), 0L, "a.txt" to "a")
        val before = found(machine.table(local))

        jar(local, 1_000_000_000_000L, "a.txt" to "a")
        assertTrue(ClasspathFiles.compare(before, found(machine.table(local))).isEmpty)

        jar(local, 0L, "a.txt" to "b")
        assertEquals(
            mapOf("dependency:<home>/$relative" to "changed"),
            ClasspathFiles.compare(before, found(machine.table(local))).files,
        )
    }

    @Test
    fun `a Maven repository SNAPSHOT is read whole, and its metadata beside it is not`(@TempDir base: File) {
        val machine = Machine(base)
        val lang3 = jar(File(machine.repository, "org/apache/commons/lang3/3.18.0-SNAPSHOT/lang3-3.18.0-SNAPSHOT.jar"), 0L, "a.txt" to "a")
        val metadata = file(lang3.parentFile, "maven-metadata-central.xml", "<one/>")
        val before = found(machine.table(lang3))

        metadata.writeText("<two/>")
        assertTrue(ClasspathFiles.compare(before, found(machine.table(lang3))).isEmpty)

        jar(lang3, 0L, "a.txt" to "b")
        val moved = ClasspathFiles.compare(before, found(machine.table(lang3)))
        assertEquals(mapOf("dependency:<maven-repository>/org/apache/commons/lang3/3.18.0-SNAPSHOT/lang3-3.18.0-SNAPSHOT.jar" to "changed"), moved.files)
    }

    /** `caches/8.14/transforms/<hash>/transformed/<name>` under the Gradle user home. */
    private fun transformed(hash: String, name: String = "a.jar") = "caches/8.14/transforms/$hash/transformed/$name"

    /** The row of a transformed file: its workspace's hash is no part of it. */
    private fun transformedRow(name: String = "a.jar") = "dependency:<gradle-user-home>/${transformed("*", name)}"

    @Test
    fun `a transformed jar is one row wherever Gradle writes it, moved by its entries and never their timestamps`(@TempDir base: File) {
        val machine = Machine(base)
        val before = found(machine.table(jar(File(machine.gradleHome, transformed("abc")), 0L, "a.txt" to "one")))

        assertTrue(transformedRow() in before, before.toString())
        val elsewhere = jar(File(machine.gradleHome, transformed("def")), 1_000_000_000_000L, "a.txt" to "one")
        assertTrue(ClasspathFiles.compare(before, found(machine.table(elsewhere))).isEmpty)

        // The same path as recorded, with other content.
        val again = jar(File(machine.gradleHome, transformed("abc")), 0L, "a.txt" to "two")
        assertEquals(mapOf(transformedRow() to "changed"), ClasspathFiles.compare(before, found(machine.table(again))).files)
    }

    @Test
    fun `a transformed jar that gains a directory entry moves`(@TempDir base: File) {
        val machine = Machine(base)
        val output = jar(File(machine.gradleHome, transformed("abc")), 0L, "a/b/c.txt" to "one")
        val before = found(machine.table(output))

        jar(output, 0L, "a/b/" to "", "a/b/c.txt" to "one")

        assertEquals(mapOf(transformedRow() to "changed"), ClasspathFiles.compare(before, found(machine.table(output))).files)
    }

    @Test
    fun `a jar outside the build moves with a directory's entry gained or lost, and with an empty directory's`(@TempDir base: File) {
        val machine = Machine(base)
        val vendor = File(machine.home, "libs/vendor.jar")
        val row = "dependency:<outside>/vendor.jar"
        val before = found(machine.table(jar(vendor, 0L, "a/b/c.txt" to "one")))

        jar(vendor, 1_000_000_000_000L, "a/b/c.txt" to "one")
        assertTrue(ClasspathFiles.compare(before, found(machine.table(vendor))).isEmpty, "only its timestamps moved")

        val gained = found(machine.table(jar(vendor, 0L, "a/b/" to "", "a/b/c.txt" to "one")))
        assertEquals(mapOf(row to "changed"), ClasspathFiles.compare(before, gained).files)
        assertEquals(mapOf(row to "changed"), ClasspathFiles.compare(gained, before).files)
        val empty = found(machine.table(jar(vendor, 0L, "a/b/c.txt" to "one", "a/empty/" to "")))
        assertEquals(mapOf(row to "changed"), ClasspathFiles.compare(before, empty).files)
    }

    @Test
    fun `a transformed jar not called one is read by its entries too`(@TempDir base: File) {
        val machine = Machine(base)
        val output = jar(File(machine.gradleHome, transformed("abc", "a.aar")), 0L, "a.txt" to "one")
        val before = found(machine.table(output))

        jar(output, 1_000_000_000_000L, "a.txt" to "one")

        assertTrue(ClasspathFiles.compare(before, found(machine.table(output))).isEmpty)
    }

    @Test
    fun `transformed jars from two Gradle user homes and two roots compare equal`(@TempDir base: File) {
        val tables = listOf("one", "two").map { name ->
            val machine = Machine(File(base, name))
            found(machine.table(jar(File(machine.gradleHome, transformed(name)), name.length.toLong(), "a.txt" to "a")))
        }

        assertEquals(tables[0], tables[1])
    }

    @Test
    fun `a transformed directory is read by its files and directories`(@TempDir base: File) {
        val machine = Machine(base)
        fun output(hash: String) = File(machine.gradleHome, transformed(hash, "classes"))
        file(output("abc"), "dev/A.class", "a")
        file(output("def"), "dev/A.class", "a")
        val before = found(machine.table(output("abc")))

        assertTrue(ClasspathFiles.compare(before, found(machine.table(output("def")))).isEmpty)
        File(output("def"), "dev/empty").mkdirs()
        assertEquals(mapOf(transformedRow("classes") to "changed"), ClasspathFiles.compare(before, found(machine.table(output("def")))).files)
        file(output("abc"), "dev/A.class", "b")
        assertEquals(mapOf(transformedRow("classes") to "changed"), ClasspathFiles.compare(before, found(machine.table(output("abc")))).files)
    }

    @Test
    fun `a transformed directory holding a file that cannot be read never compares equal`(@TempDir base: File) {
        val machine = Machine(base)
        val output = File(machine.gradleHome, transformed("abc", "classes"))
        val hidden = file(output, "dev/A.class", "a")
        makeUnreadable(hidden)
        try {
            assumeTrue(runCatching { hidden.readBytes() }.isFailure, "this user can read a file denied to it (root?)")
            val memo = DigestMemo()
            fun table() = found(ClasspathFiles.table(listOf(output), listOf(), machine.root, machine.homes, digests = memo))

            assertEquals(mapOf(transformedRow("classes") to "unreadable"), ClasspathFiles.compare(table(), table()).files)
        } finally {
            makeReadable(hidden)
        }
    }

    @Test
    fun `two transformed jars of one name get a row each, and swapping their content moves both`(@TempDir base: File) {
        val machine = Machine(base)
        val one = jar(File(machine.gradleHome, transformed("abc", "classes.jar")), 0L, "a.txt" to "one")
        val two = jar(File(machine.gradleHome, transformed("def", "classes.jar")), 0L, "a.txt" to "two")
        val before = found(machine.table(one, two))
        val both = setOf(transformedRow("classes.jar"), transformedRow("classes.jar") + "#2")

        assertEquals(both, before.keys.filterTo(mutableSetOf()) { "/transforms/" in it })
        assertEquals(both, ClasspathFiles.compare(before, found(machine.table(two, one))).files.keys)
    }

    @Test
    fun `a table that named transformed jars by their path moves once`(@TempDir base: File) {
        val machine = Machine(base)
        val output = jar(File(machine.gradleHome, transformed("abc")), 0L, "a.txt" to "one")
        val recorded = mapOf("dependency:<gradle-user-home>/${transformed("abc")}" to "named")

        val moved = ClasspathFiles.compare(recorded, found(machine.table(output)) - ClasspathFiles.DEPENDENCY_ORDER)

        assertEquals(
            mapOf("dependency:<gradle-user-home>/${transformed("abc")}" to "gone", transformedRow() to "appeared"), moved.files,
        )
    }

    private val besideRow get() = transformedRow() + " (written beside it)"

    @Test
    fun `what a transform wrote beside its jar has a row, and another file the jar's manifest names has none`(@TempDir base: File) {
        val machine = Machine(base)
        val vendor = file(base, "vendor/b.jar", "b")
        fun output(hash: String, beside: String, time: Long): File {
            jar(File(machine.gradleHome, transformed(hash, "lib/c.jar")), time, "c.txt" to beside)
            jar(File(machine.gradleHome, transformed(hash, "lib/d.aar")), time, "d.txt" to "d")
            return jar(
                File(machine.gradleHome, transformed(hash)), time,
                "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\r\nClass-Path: ${vendor.toURI()} lib/c.jar\r\n\r\n",
            )
        }
        val before = found(machine.table(output("abc", "one", 0L)))

        assertEquals(setOf(transformedRow(), besideRow, ClasspathFiles.DEPENDENCY_ORDER), before.keys)
        vendor.writeText("other")
        assertTrue(ClasspathFiles.compare(before, found(machine.table(output("def", "one", 1_000_000_000_000L)))).isEmpty)
        assertEquals(mapOf(besideRow to "changed"), ClasspathFiles.compare(before, found(machine.table(output("def", "two", 0L)))).files)
    }

    @Test
    fun `an executable bit a transform sets beside its jar moves the row`(@TempDir base: File) {
        val machine = Machine(base)
        val tool = file(machine.gradleHome, transformed("abc", "bin/tool"), "run")
        val output = jar(File(machine.gradleHome, transformed("abc")), 0L, "a.txt" to "a")
        val before = found(machine.table(output))
        assumeTrue(!tool.canExecute() && tool.setExecutable(true) && File.separatorChar == '/', "no executable bit here")

        assertEquals(mapOf(besideRow to "changed"), ClasspathFiles.compare(before, found(machine.table(output))).files)
    }

    @Test
    fun `unchanged files beside a jar whose name moved are no move of their own, and changed ones are`(@TempDir base: File) {
        val machine = Machine(base)
        fun output(hash: String, name: String, beside: String): File {
            file(machine.gradleHome, transformed(hash, "listing.txt"), beside)
            return jar(File(machine.gradleHome, transformed(hash, name)), 0L, "a.txt" to name)
        }
        val before = found(machine.table(output("abc", "x-1.0.jar", "one")))
        fun moved(beside: String) = ClasspathFiles.compare(before, found(machine.table(output("def", "x-1.1.jar", beside)))).files
            .keys - ClasspathFiles.DEPENDENCY_ORDER
        val entries = setOf(transformedRow("x-1.0.jar"), transformedRow("x-1.1.jar"))

        assertEquals(entries, moved("one"))
        assertEquals(entries + entries.map { "$it (written beside it)" }, moved("two"))
    }

    @Test
    fun `classpath entries of one workspace are nothing beside each other`(@TempDir base: File) {
        val machine = Machine(base)
        val one = jar(File(machine.gradleHome, transformed("abc")), 0L, "a.txt" to "a")
        val two = jar(File(machine.gradleHome, transformed("abc", "lib/b.jar")), 0L, "b.txt" to "b")

        val rows = found(machine.table(one, two))

        // The directory holding the second is no file of its own either.
        assertEquals(setOf(transformedRow(), transformedRow("lib/b.jar"), ClasspathFiles.DEPENDENCY_ORDER), rows.keys)
    }

    @Test
    fun `files beside a jar too large to read for it move with the workspace Gradle gives them`(@TempDir base: File) {
        val machine = Machine(base)
        fun output(hash: String): File {
            val image = File(machine.gradleHome, transformed(hash, "distribution.img")).apply { parentFile.mkdirs() }
            java.io.RandomAccessFile(image, "rw").use { it.setLength(65L * 1024 * 1024) }
            return jar(File(machine.gradleHome, transformed(hash)), 0L, "a.txt" to "a")
        }
        val before = found(machine.table(output("abc")))

        assertTrue(ClasspathFiles.compare(before, found(machine.table(output("abc")))).isEmpty)
        assertEquals(mapOf(besideRow to "changed"), ClasspathFiles.compare(before, found(machine.table(output("def")))).files)
    }

    @Test
    fun `a link to nothing beside a jar compares by its target, and is not unreadable`(@TempDir base: File) {
        val machine = Machine(base)
        val output = jar(File(machine.gradleHome, transformed("abc")), 0L, "a.txt" to "a")
        val link = File(output.parentFile, "broken").toPath()
        assumeTrue(runCatching { java.nio.file.Files.createSymbolicLink(link, java.nio.file.Path.of("missing")) }.isSuccess, "no links here")
        val before = found(machine.table(output))

        assertTrue(ClasspathFiles.compare(before, found(machine.table(output))).isEmpty)
        java.nio.file.Files.delete(link)
        java.nio.file.Files.createSymbolicLink(link, java.nio.file.Path.of("elsewhere"))
        assertEquals(mapOf(besideRow to "changed"), ClasspathFiles.compare(before, found(machine.table(output))).files)
    }

    @Test
    fun `a transformed directory holding one that cannot be listed never compares equal`(@TempDir base: File) {
        val machine = Machine(base)
        val output = File(machine.gradleHome, transformed("abc", "classes"))
        file(output, "dev/A.class", "a")
        val hidden = File(output, "hidden").apply { mkdirs() }
        makeUnreadable(hidden)
        try {
            assumeTrue(hidden.listFiles() == null, "this user can list a directory denied to it (root?)")

            assertEquals(
                mapOf(transformedRow("classes") to "unreadable"),
                ClasspathFiles.compare(found(machine.table(output)), found(machine.table(output))).files,
            )
        } finally {
            makeReadable(hidden)
        }
    }

    @Test
    fun `a build's memo gives a file's digest again until its length or time moves, one file of a directory at a time`(@TempDir base: File) {
        val machine = Machine(base)
        val output = jar(File(machine.gradleHome, transformed("abc")), 0L, "a.txt" to "one")
        val directory = File(machine.gradleHome, transformed("abc", "classes"))
        val inside = file(directory, "dev/A.class", "one")
        val memo = DigestMemo()
        fun table() = found(ClasspathFiles.table(listOf(output, directory), listOf(), machine.root, machine.homes, digests = memo))
        val before = table()
        val time = java.nio.file.Files.getLastModifiedTime(output.toPath())

        assertEquals(before, found(machine.table(output, directory)), "the memo changes no digest")
        java.nio.file.Files.setLastModifiedTime(jar(output, 0L, "a.txt" to "two").toPath(), time)
        assertEquals(before, table(), "told by its length and time")
        output.setLastModified(time.toMillis() + 5_000)
        inside.writeText("longer")
        assertEquals(setOf(transformedRow(), transformedRow("classes")), ClasspathFiles.compare(before, table()).files.keys)
    }

    @Test
    fun `transformed jars are keyed as the table keys them`(@TempDir base: File) {
        val machine = Machine(base)
        val classpath = listOf("abc", "def").map { jar(File(machine.gradleHome, transformed(it, "classes.jar")), 0L, "a.txt" to it) }

        val keys = ClasspathFiles.keys(classpath, listOf(), machine.root, machine.homes)

        assertEquals(listOf(transformedRow("classes.jar"), transformedRow("classes.jar") + "#2"), keys.map { it.key })
        assertTrue(keys.all { it.transformed != null && it.key in found(machine.table(*classpath.toTypedArray())) })
        assertEquals(listOf("classes.jar", "classes.jar"), keys.map { ClasspathFiles.fileNameOf(it.key) })
    }

    @Test
    fun `a jar elsewhere under the Gradle user home is still read whole`(@TempDir base: File) {
        val machine = Machine(base)
        val accessors = jar(File(machine.gradleHome, "caches/8.14/kotlin-dsl/accessors/abc/a.jar"), 0L, "a.txt" to "one")
        val before = found(machine.table(accessors))

        jar(accessors, 0L, "a.txt" to "two")

        val moved = ClasspathFiles.compare(before, found(machine.table(accessors)))
        assertEquals(mapOf("dependency:<gradle-user-home>/caches/8.14/kotlin-dsl/accessors/abc/a.jar" to "changed"), moved.files)
    }

    @Test
    fun `the agent jar is no dependency, whether or not it is written or on the classpath`(@TempDir base: File) {
        val machine = Machine(base)
        val agent = File(machine.root, ".gradle/yoriwake-agent/yoriwake-agent.jar")
        val before = found(machine.table(agent))

        jar(agent, 0L, "agent.txt" to "one")

        assertTrue(ClasspathFiles.compare(before, found(machine.table(agent))).isEmpty)
        assertTrue(ClasspathFiles.compare(before, found(machine.table())).isEmpty)
        assertTrue(before.keys.none { "yoriwake-agent" in it }, before.toString())
    }

    @Test
    fun `a build's own jar named like the plugin's agent is a dependency, its change seen`(@TempDir base: File) {
        val machine = Machine(base)
        val tool = jar(File(base, "tools/yoriwake-agent.jar"), 0L, "tool.txt" to "one")
        val before = found(machine.table(tool))

        jar(tool, 0L, "tool.txt" to "two")

        val moved = ClasspathFiles.compare(before, found(machine.table(tool)))
        assertEquals(mapOf("dependency:<outside>/yoriwake-agent.jar" to "changed"), moved.files)
        assertEquals(
            listOf("dependency:<outside>/yoriwake-agent.jar"),
            ClasspathFiles.keys(listOf(tool), listOf(), machine.root, machine.homes).map { it.key },
        )
    }

    @Test
    fun `a jar outside every home is read by its entries and keyed by its name`(@TempDir base: File) {
        val tables = listOf(0L, 1_000_000_000_000L).mapIndexed { index, time ->
            val machine = Machine(File(base, "machine$index"))
            // An included build's jar, rebuilt with other entry timestamps.
            val included = jar(File(base, "included$index/build/libs/tool.jar"), time, "t.txt" to "t")
            val other = jar(File(base, "elsewhere$index/tool.jar"), 0L, "u.txt" to "u")
            val classes = File(base, "outside$index/classes").apply { mkdirs() }
            file(classes, "dev/Data.txt", "d")
            found(machine.table(included, other, classes))
        }

        assertEquals(tables[0], tables[1])
        assertEquals(
            setOf("dependency:<outside>/tool.jar", "dependency:<outside>/tool.jar#2", "dependency:<outside>/classes", ClasspathFiles.DEPENDENCY_ORDER),
            tables[0].keys,
        )
    }

    @Test
    fun `a directory outside the root moves when a file in it does`(@TempDir base: File) {
        val machine = Machine(base)
        val classes = File(base, "classes").apply { mkdirs() }
        val data = file(classes, "dev/Data.txt", "d")
        val before = found(machine.table(classes))

        data.writeText("e")

        assertEquals(setOf("dependency:<outside>/classes"), ClasspathFiles.compare(before, found(machine.table(classes))).files.keys)
    }

    @Test
    fun `a reorder moves only the order row`(@TempDir base: File) {
        val machine = Machine(base)
        val one = jar(File(machine.home, "libs/one.jar"), 0L, "a.txt" to "a")
        val two = jar(File(machine.home, "libs/two.jar"), 0L, "b.txt" to "b")

        val moved = ClasspathFiles.compare(found(machine.table(one, two)), found(machine.table(two, one)))

        assertEquals(mapOf(ClasspathFiles.DEPENDENCY_ORDER to "changed"), moved.files)
    }

    @Test
    fun `a dependency row is never handed to the selector`(@TempDir root: File) {
        val moved = ClasspathFiles.Moved(mapOf("dependency:<home>/libs/one.jar" to "changed"))

        assertEquals(null, moved.traceable(root))
    }

    @Test
    fun `a local repository beneath the root gives dependency rows, not walked entries`(@TempDir base: File) {
        val machine = Machine(base)
        val repository = File(machine.root, ".m2/repository")
        val lang3 = jar(File(repository, "org/lang3/1/lang3-1.jar"), 0L, "a.txt" to "a")

        val table = found(ClasspathFiles.table(listOf(lang3), listOf(), machine.root, machine.homes + (ClasspathFiles.MAVEN_REPOSITORY to repository)))

        assertEquals(setOf("dependency:<maven-repository>/org/lang3/1/lang3-1.jar", ClasspathFiles.DEPENDENCY_ORDER), table.keys)
    }

    @Test
    fun `a checkout inside the user's home walks its own output, and a jar beside it is a dependency`(@TempDir home: File) {
        val root = File(home, "projects/sample")
        val resources = File(root, "build/resources/test").apply { mkdirs() }
        file(resources, "info.properties", "info=a")
        val beside = jar(File(home, "projects/other/build/libs/other.jar"), 0L, "o.txt" to "o")

        val table = found(ClasspathFiles.table(listOf(resources, beside), listOf(), root, mapOf(ClasspathFiles.USER_HOME to home)))

        assertEquals(
            setOf("build/resources/test/info.properties", "dependency:<outside>/other.jar", ClasspathFiles.DEPENDENCY_ORDER),
            table.keys,
        )
    }

    private fun manifest(classPath: String) = "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\nClass-Path: $classPath\n"

    @Test
    fun `a file only a dependency's manifest names gets a row, and moves only that row`(@TempDir base: File) {
        val machine = Machine(base)
        val vendor = jar(File(base, "vendor/vendor.jar"), 0L, manifest("lib/a.jar"))
        val named = jar(File(base, "vendor/lib/a.jar"), 0L, "a.txt" to "a")
        val before = found(machine.table(vendor))

        assertTrue("dependency:<outside>/vendor.jar Class-Path lib/a.jar" in before, before.toString())

        jar(named, 0L, "a.txt" to "b")

        assertEquals(
            mapOf("dependency:<outside>/vendor.jar Class-Path lib/a.jar" to "changed"),
            ClasspathFiles.compare(before, found(machine.table(vendor))).files,
        )
    }

    @Test
    fun `a dependency naming a file gives the same table on two machines`(@TempDir base: File) {
        val tables = listOf("one", "two").map { name ->
            val machine = Machine(File(base, name))
            val vendor = jar(File(base, "$name/vendor/vendor.jar"), 0L, manifest("lib/a.jar"))
            jar(File(base, "$name/vendor/lib/a.jar"), 0L, "a.txt" to "a")
            found(machine.table(vendor))
        }

        assertEquals(tables[0], tables[1])
    }

    @Test
    fun `a named jar's own Class-Path gives chained rows, and jars naming each other one row each`(@TempDir base: File) {
        val machine = Machine(base)
        val vendor = jar(File(base, "vendor/vendor.jar"), 0L, manifest("a.jar"))
        jar(File(base, "vendor/a.jar"), 0L, manifest("b.jar"))
        jar(File(base, "vendor/b.jar"), 0L, manifest("a.jar vendor.jar"))

        val table = dependencies(machine.table(vendor))

        assertEquals(
            setOf(
                "dependency:<outside>/vendor.jar",
                "dependency:<outside>/vendor.jar Class-Path a.jar",
                "dependency:<outside>/vendor.jar Class-Path a.jar Class-Path b.jar",
                ClasspathFiles.DEPENDENCY_ORDER,
            ),
            table.keys,
        )
    }

    @Test
    fun `a missing named file is recorded, and moves when it appears`(@TempDir base: File) {
        val machine = Machine(base)
        val vendor = jar(File(base, "vendor/vendor.jar"), 0L, manifest("lib/a.jar"))
        val before = found(machine.table(vendor))

        jar(File(base, "vendor/lib/a.jar"), 0L, "a.txt" to "a")

        assertEquals(
            mapOf("dependency:<outside>/vendor.jar Class-Path lib/a.jar" to "changed"),
            ClasspathFiles.compare(before, found(machine.table(vendor))).files,
        )
    }

    @Test
    fun `a dependency's token the class loader cannot turn into a file never compares equal`(@TempDir base: File) {
        val machine = Machine(base)
        val vendor = jar(File(base, "vendor/vendor.jar"), 0L, manifest("%zz %ff.jar //elsewhere/share/x.jar"))

        val table = dependencies(machine.table(vendor))

        assertEquals(
            setOf(
                "dependency:<outside>/vendor.jar",
                "dependency:<outside>/vendor.jar Class-Path %zz",
                "dependency:<outside>/vendor.jar Class-Path %ff.jar",
                "dependency:<outside>/vendor.jar Class-Path //elsewhere/share/x.jar",
                ClasspathFiles.DEPENDENCY_ORDER,
            ),
            table.keys,
        )
        assertEquals(
            List(3) { ClasspathFiles.UNREADABLE },
            table.filterKeys { "Class-Path" in it }.values.toList(),
        )
    }

    @Test
    fun `a dependency's token that is not a file URL, or of no known protocol, gives no row`(@TempDir base: File) {
        val machine = Machine(base)
        val vendor = jar(File(base, "vendor/vendor.jar"), 0L, manifest("https://example.com/x.jar foo:bar.jar"))

        assertEquals(setOf("dependency:<outside>/vendor.jar", ClasspathFiles.DEPENDENCY_ORDER), dependencies(machine.table(vendor)).keys)
    }

    @Test
    fun `a file a dependency's manifest names with characters a URI rejects gets a row, and moves only that row`(@TempDir base: File) {
        val machine = Machine(base)
        val vendor = jar(File(base, "vendor/vendor.jar"), 0L, manifest("lib/a[1].jar lib/b{2}.jar file:lib/c[3].jar lib/d^4.jar"))
        val names = listOf("a[1].jar", "b{2}.jar", "c[3].jar", "d^4.jar")
        names.forEach { jar(File(base, "vendor/lib/$it"), 0L, "x.txt" to "a") }
        val before = found(machine.table(vendor))

        assertEquals(
            setOf("lib/a[1].jar", "lib/b{2}.jar", "file:lib/c[3].jar", "lib/d^4.jar"),
            before.keys.filter { "Class-Path" in it }.mapTo(mutableSetOf()) { it.substringAfter(" Class-Path ") },
        )
        assertTrue(ClasspathFiles.UNREADABLE !in before.values, before.toString())

        jar(File(base, "vendor/lib/b{2}.jar"), 0L, "x.txt" to "b")

        assertEquals(
            mapOf("dependency:<outside>/vendor.jar Class-Path lib/b{2}.jar" to "changed"),
            ClasspathFiles.compare(before, found(machine.table(vendor))).files,
        )
    }

    @Test
    fun `a dependency in a directory whose name a URL escapes names the file beside it`(@TempDir base: File) {
        val machine = Machine(base)
        val vendor = jar(File(base, "ven dor[1]%20#/vendor.jar"), 0L, manifest("lib/a.jar"))
        jar(File(base, "ven dor[1]%20#/lib/a.jar"), 0L, "x.txt" to "a")
        val before = found(machine.table(vendor))

        jar(File(base, "ven dor[1]%20#/lib/a.jar"), 0L, "x.txt" to "b")

        assertEquals(
            mapOf("dependency:<outside>/vendor.jar Class-Path lib/a.jar" to "changed"),
            ClasspathFiles.compare(before, found(machine.table(vendor))).files,
        )
    }

    @Test
    fun `a dependency naming a bracketed file gives the same table on two machines`(@TempDir base: File) {
        val tables = listOf("one", "two").map { name ->
            val machine = Machine(File(base, name))
            val vendor = jar(File(base, "$name/vendor/vendor.jar"), 0L, manifest("lib/a[1].jar"))
            jar(File(base, "$name/vendor/lib/a[1].jar"), 0L, "a.txt" to "a")
            found(machine.table(vendor))
        }

        assertEquals(tables[0], tables[1])
        assertTrue("dependency:<outside>/vendor.jar Class-Path lib/a[1].jar" in tables[0], tables[0].toString())
    }

    @Test
    fun `an escaped token names the file the class loader opens, and a fragment names nothing`(@TempDir base: File) {
        val machine = Machine(base)
        val vendor = jar(File(base, "vendor/vendor.jar"), 0L, manifest("x%20y.jar a#frag.jar p+q.jar"))
        val before = found(machine.table(vendor))
        val moved = { ClasspathFiles.compare(before, found(machine.table(vendor))).files.keys.map { it.substringAfter(" Class-Path ") } }

        jar(File(base, "vendor/x%20y.jar"), 0L, "x.txt" to "a")
        jar(File(base, "vendor/a#frag.jar"), 0L, "x.txt" to "a")
        jar(File(base, "vendor/p q.jar"), 0L, "x.txt" to "a")
        assertEquals(emptyList(), moved(), "none of these is the file its token names")

        jar(File(base, "vendor/x y.jar"), 0L, "x.txt" to "a")
        assertEquals(listOf("x%20y.jar"), moved())
        file(base, "vendor/a", "a")
        assertEquals(listOf("a#frag.jar", "x%20y.jar"), moved())
        jar(File(base, "vendor/p+q.jar"), 0L, "x.txt" to "a")
        assertEquals(listOf("a#frag.jar", "p+q.jar", "x%20y.jar"), moved())
    }

    @Test
    fun `a built jar naming a bracketed jar gives rows for its entries, and a changed entry moves`(@TempDir root: File) {
        val libs = File(root, "build/libs")
        val path = jar(File(libs, "path.jar"), 0L, manifest("a[1].jar"))
        val named = jar(File(libs, "a[1].jar"), 0L, "a.txt" to "a")
        val before = files(ClasspathFiles.walk(listOf(path), listOf(), root))

        assertEquals(setOf("build/libs/path.jar!/META-INF/MANIFEST.MF", "build/libs/a[1].jar!/a.txt"), before.keys)
        assertTrue(ClasspathFiles.UNREADABLE !in before.values, before.toString())

        jar(named, 0L, "a.txt" to "b")

        assertEquals(
            mapOf("build/libs/a[1].jar!/a.txt" to "changed"),
            ClasspathFiles.compare(before, files(ClasspathFiles.walk(listOf(path), listOf(), root))).files,
        )
    }

    private fun link(link: File, target: File): File {
        link.parentFile.mkdirs()
        assumeTrue(
            runCatching { java.nio.file.Files.createSymbolicLink(link.toPath(), target.toPath()) }.isSuccess,
            "this file system or user cannot create a symbolic link",
        )
        return link
    }

    @Test
    fun `a file a linked dependency's manifest names is followed from the link's target too`(@TempDir base: File) {
        val machine = Machine(base)
        val target = jar(File(base, "real/vendor.jar"), 0L, manifest("lib/a.jar"))
        val named = jar(File(base, "real/lib/a.jar"), 0L, "a.txt" to "a")
        val vendor = link(File(base, "elsewhere/vendor.jar"), target)
        val before = dependencies(machine.table(vendor))

        assertEquals(
            setOf(
                "dependency:<outside>/vendor.jar",
                "dependency:<outside>/vendor.jar Class-Path lib/a.jar",
                "dependency:<outside>/vendor.jar Class-Path lib/a.jar (real path)",
                ClasspathFiles.DEPENDENCY_ORDER,
            ),
            before.keys,
        )
        jar(named, 0L, "a.txt" to "b")
        assertEquals(
            mapOf("dependency:<outside>/vendor.jar Class-Path lib/a.jar (real path)" to "changed"),
            ClasspathFiles.compare(before, dependencies(machine.table(vendor))).files,
        )
        // The file beside the link is the one a JVM handed the link through a manifest opens.
        jar(File(base, "elsewhere/lib/a.jar"), 0L, "a.txt" to "a")
        assertEquals(
            setOf("dependency:<outside>/vendor.jar Class-Path lib/a.jar", "dependency:<outside>/vendor.jar Class-Path lib/a.jar (real path)"),
            ClasspathFiles.compare(before, dependencies(machine.table(vendor))).files.keys,
        )
    }

    @Test
    fun `a link beside its target, or a jar under a linked directory, names each file once`(@TempDir base: File) {
        val machine = Machine(base)
        val target = jar(File(base, "vendor/vendor.jar"), 0L, manifest("lib/a.jar"))
        jar(File(base, "vendor/lib/a.jar"), 0L, "a.txt" to "a")
        val beside = link(File(base, "vendor/alias.jar"), target)
        val under = File(link(File(base, "linked"), File(base, "vendor")), "vendor.jar")

        assertEquals(
            setOf("dependency:<outside>/alias.jar", "dependency:<outside>/alias.jar Class-Path lib/a.jar", ClasspathFiles.DEPENDENCY_ORDER),
            dependencies(machine.table(beside)).keys,
        )
        assertEquals(
            setOf("dependency:<outside>/vendor.jar", "dependency:<outside>/vendor.jar Class-Path lib/a.jar", ClasspathFiles.DEPENDENCY_ORDER),
            dependencies(machine.table(under)).keys,
        )
    }

    @Test
    fun `a jar under a linked directory whose manifest names a file above it is followed from the target too`(@TempDir base: File) {
        val machine = Machine(base)
        jar(File(base, "store/vendor/vendor.jar"), 0L, manifest("../common/a.jar"))
        val named = jar(File(base, "store/common/a.jar"), 0L, "a.txt" to "a")
        val vendor = File(link(File(base, "libs/vendor"), File(base, "store/vendor")), "vendor.jar")
        val before = dependencies(machine.table(vendor))

        assertEquals(
            setOf(
                "dependency:<outside>/vendor.jar",
                "dependency:<outside>/vendor.jar Class-Path ../common/a.jar",
                "dependency:<outside>/vendor.jar Class-Path ../common/a.jar (real path)",
                ClasspathFiles.DEPENDENCY_ORDER,
            ),
            before.keys,
        )
        jar(named, 0L, "a.txt" to "b")
        assertEquals(
            mapOf("dependency:<outside>/vendor.jar Class-Path ../common/a.jar (real path)" to "changed"),
            ClasspathFiles.compare(before, dependencies(machine.table(vendor))).files,
        )
    }

    @Test
    fun `a jar a manifest names is followed from where it was named, link or not`(@TempDir base: File) {
        val machine = Machine(base)
        val target = jar(File(base, "real/vendor.jar"), 0L, manifest("lib/a.jar"))
        link(File(base, "real/lib/a.jar"), jar(File(base, "third/a.jar"), 0L, manifest("b.jar")))
        val further = jar(File(base, "real/lib/b.jar"), 0L, "b.txt" to "a")
        jar(File(base, "third/b.jar"), 0L, "b.txt" to "a")
        val vendor = link(File(base, "elsewhere/vendor.jar"), target)
        val before = dependencies(machine.table(vendor))

        assertEquals(
            setOf(
                "dependency:<outside>/vendor.jar",
                "dependency:<outside>/vendor.jar Class-Path lib/a.jar",
                "dependency:<outside>/vendor.jar Class-Path lib/a.jar (real path)",
                "dependency:<outside>/vendor.jar Class-Path lib/a.jar (real path) Class-Path b.jar",
                ClasspathFiles.DEPENDENCY_ORDER,
            ),
            before.keys,
        )
        jar(further, 0L, "b.txt" to "b")
        assertEquals(
            mapOf("dependency:<outside>/vendor.jar Class-Path lib/a.jar (real path) Class-Path b.jar" to "changed"),
            ClasspathFiles.compare(before, dependencies(machine.table(vendor))).files,
        )
    }

    @Test
    fun `a file a linked build jar's manifest names is walked from the link's target too`(@TempDir root: File) {
        val target = jar(File(root, "store/path.jar"), 0L, manifest("lib/a.jar"))
        val named = jar(File(root, "store/lib/a.jar"), 0L, "a.txt" to "a")
        val path = link(File(root, "build/libs/path.jar"), target)
        val before = files(ClasspathFiles.walk(listOf(path), listOf(), root))

        assertEquals(setOf("build/libs/path.jar!/META-INF/MANIFEST.MF", "store/lib/a.jar!/a.txt"), before.keys)
        jar(named, 0L, "a.txt" to "b")
        assertEquals(
            mapOf("store/lib/a.jar!/a.txt" to "changed"),
            ClasspathFiles.compare(before, files(ClasspathFiles.walk(listOf(path), listOf(), root))).files,
        )
    }

    @Test
    fun `the files of a directory a dependency's manifest names count against the file budget`(@TempDir base: File) {
        val machine = Machine(base)
        val vendor = jar(File(base, "vendor/vendor.jar"), 0L, manifest("."))
        file(base, "vendor/a.txt", "a")
        file(base, "vendor/deep/b.txt", "b")
        val table = { maxFiles: Int, classpath: List<File> ->
            ClasspathFiles.table(classpath, listOf(), machine.root, machine.homes, maxFiles = maxFiles)
        }

        assertEquals(
            "the files a manifest Class-Path names exceed the 2-file budget",
            assertIs<ClasspathFiles.Walk.Refused>(table(2, listOf(vendor))).reason,
        )
        assertTrue("dependency:<outside>/vendor.jar Class-Path ." in found(table(3, listOf(vendor))))

        // One budget for the directories named and the build's own files.
        val resources = File(machine.root, "build/resources/test")
        repeat(2) { file(resources, "r$it.txt", "$it") }
        assertEquals(
            "the build-produced files on the classpath exceed the 4-file budget",
            assertIs<ClasspathFiles.Walk.Refused>(table(4, listOf(vendor, resources))).reason,
        )
        assertIs<ClasspathFiles.Walk.Found>(table(5, listOf(vendor, resources)))
    }

    @Test
    fun `the files of a classpath directory from outside the build count against the file budget`(@TempDir base: File) {
        val machine = Machine(base)
        val classes = File(base, "elsewhere/classes")
        file(classes, "a.txt", "a")
        file(classes, "deep/b.txt", "b")
        file(classes, "deep/c.txt", "c")
        val table = { maxFiles: Int, classpath: List<File> ->
            ClasspathFiles.table(classpath, listOf(), machine.root, machine.homes, maxFiles = maxFiles)
        }

        assertEquals(
            "the classpath directories from outside the build exceed the 2-file budget",
            assertIs<ClasspathFiles.Walk.Refused>(table(2, listOf(classes))).reason,
        )
        // Under the budget the row is the one an unbounded read gives.
        assertEquals(found(machine.table(classes)), found(table(3, listOf(classes))))
        assertNotEquals(ClasspathFiles.UNREADABLE, found(table(3, listOf(classes)))["dependency:<outside>/classes"])

        // One budget for the directories from outside and the build's own files.
        val resources = File(machine.root, "build/resources/test")
        repeat(2) { file(resources, "r$it.txt", "$it") }
        assertEquals(
            "the build-produced files on the classpath exceed the 4-file budget",
            assertIs<ClasspathFiles.Walk.Refused>(table(4, listOf(classes, resources))).reason,
        )
        assertIs<ClasspathFiles.Walk.Found>(table(5, listOf(classes, resources)))
    }

    @Test
    fun `a file that cannot be read under a directory a dependency's manifest names never compares equal`(@TempDir base: File) {
        val machine = Machine(base)
        val vendor = jar(File(base, "vendor/vendor.jar"), 0L, manifest("conf/"))
        val settings = file(base, "vendor/conf/settings.properties", "mode=a\n")
        val readable = found(machine.table(vendor))
        assumeTrue(makeUnreadable(settings), "this user can read a file denied to it (root?)")
        try {
            val table = found(machine.table(vendor))

            assertNotEquals(ClasspathFiles.UNREADABLE, readable["dependency:<outside>/vendor.jar Class-Path conf/"])
            assertEquals(ClasspathFiles.UNREADABLE, table["dependency:<outside>/vendor.jar Class-Path conf/"])
            assertEquals(
                mapOf("dependency:<outside>/vendor.jar Class-Path conf/" to "unreadable"),
                ClasspathFiles.compare(table, found(machine.table(vendor))).files,
            )
        } finally {
            makeReadable(settings)
        }
    }

    @Test
    fun `a directory that cannot be listed under a classpath directory from outside the build never compares equal`(@TempDir base: File) {
        val machine = Machine(base)
        val classes = File(base, "elsewhere/classes")
        file(classes, "a.txt", "a")
        val hidden = File(classes, "deep")
        file(hidden, "b.txt", "b")
        assertNotEquals(ClasspathFiles.UNREADABLE, found(machine.table(classes))["dependency:<outside>/classes"])
        makeUnreadable(hidden)
        try {
            assumeTrue(hidden.listFiles() == null, "this user can list a directory denied to it (root?)")
            val table = found(machine.table(classes))

            assertEquals(ClasspathFiles.UNREADABLE, table["dependency:<outside>/classes"])
            assertEquals(
                mapOf("dependency:<outside>/classes" to "unreadable"),
                ClasspathFiles.compare(table, found(machine.table(classes))).files,
            )
        } finally {
            makeReadable(hidden)
        }
    }

    @Test
    fun `a named directory reads each jar in it by its entries`(@TempDir base: File) {
        val machine = Machine(base)
        val vendor = jar(File(base, "vendor/vendor.jar"), 0L, manifest("."))
        val sibling = File(base, "vendor/sibling.jar")
        jar(sibling, 0L, "s.txt" to "s")
        val before = found(machine.table(vendor))

        jar(sibling, 1_000_000_000_000L, "s.txt" to "s")
        assertTrue(ClasspathFiles.compare(before, found(machine.table(vendor))).isEmpty)

        jar(sibling, 0L, "s.txt" to "t")
        assertEquals(
            mapOf("dependency:<outside>/vendor.jar Class-Path ." to "changed"),
            ClasspathFiles.compare(before, found(machine.table(vendor))).files,
        )
    }

    @Test
    fun `a dependency's manifest naming a directory that only spells like Gradle's module cache moves its row`(@TempDir base: File) {
        val machine = Machine(base)
        val vendor = jar(File(base, "vendor/vendor.jar"), 0L, manifest("caches/modules-2/conf/"))
        val settings = File(base, "vendor/caches/modules-2/conf/settings.properties").apply { parentFile.mkdirs(); writeText("mode=a\n") }
        val before = found(machine.table(vendor))
        settings.writeText("mode=b\n")

        assertEquals(
            mapOf("dependency:<outside>/vendor.jar Class-Path caches/modules-2/conf/" to "changed"),
            ClasspathFiles.compare(before, found(machine.table(vendor))).files,
        )
    }

    @Test
    fun `a SNAPSHOT and a mavenLocal jar follow their manifests, a module-cache jar does not`(@TempDir base: File) {
        val machine = Machine(base)
        val snapshot = jar(File(machine.repository, "org/s/1-SNAPSHOT/s-1-SNAPSHOT.jar"), 0L, manifest("s.txt"))
        val local = jar(File(machine.home, ".m2/repository/org/l/1/l-1.jar"), 0L, manifest("l.txt"))
        val cached = jar(File(machine.gradleHome, moduleJar), 0L, manifest("c.txt"))

        val named = dependencies(machine.table(snapshot, local, cached)).keys.filter { "Class-Path" in it }

        assertEquals(
            listOf(
                "dependency:<home>/.m2/repository/org/l/1/l-1.jar Class-Path l.txt",
                "dependency:<maven-repository>/org/s/1-SNAPSHOT/s-1-SNAPSHOT.jar Class-Path s.txt",
            ),
            named,
        )
    }

    @Test
    fun `a released Maven jar, a generated Gradle jar and a distribution's jar follow their manifests`(@TempDir base: File) {
        val machine = Machine(base)
        val released = jar(File(machine.repository, "org/r/1/r-1.jar"), 0L, manifest("r.txt"))
        val generated = jar(File(machine.gradleHome, generatedJar), 0L, manifest("g.txt"))
        val distribution = jar(File(machine.gradleHome, "wrapper/dists/gradle-8.14.2-bin/abc123/gradle-8.14.2/lib/d.jar"), 0L, manifest("d.txt"))

        val named = dependencies(machine.table(released, generated, distribution)).keys.filter { "Class-Path" in it }

        assertEquals(
            listOf(
                "dependency:<gradle-user-home>/$generatedJar Class-Path g.txt",
                "dependency:<gradle-user-home>/wrapper/dists/gradle-8.14.2-bin/abc123/gradle-8.14.2/lib/d.jar Class-Path d.txt",
                "dependency:<maven-repository>/org/r/1/r-1.jar Class-Path r.txt",
            ),
            named,
        )
    }

    @Test
    fun `a named file that is also a classpath entry gets no named row`(@TempDir base: File) {
        val machine = Machine(base)
        val vendor = jar(File(base, "vendor/vendor.jar"), 0L, manifest("a.jar"))
        val a = jar(File(base, "vendor/a.jar"), 0L, "a.txt" to "a")

        assertEquals(
            setOf("dependency:<outside>/vendor.jar", "dependency:<outside>/a.jar", ClasspathFiles.DEPENDENCY_ORDER),
            dependencies(machine.table(vendor, a)).keys,
        )
    }

    @Test
    fun `a file an upper-case JAR dependency's manifest names gets a row, and moves only that row`(@TempDir base: File) {
        val machine = Machine(base)
        val vendor = jar(File(base, "vendor/VENDOR.JAR"), 0L, manifest("lib/a.jar"))
        val named = jar(File(base, "vendor/lib/a.jar"), 0L, "a.txt" to "a")
        val before = found(machine.table(vendor))

        assertTrue("dependency:<outside>/VENDOR.JAR Class-Path lib/a.jar" in before, before.toString())

        jar(named, 0L, "a.txt" to "b")

        assertEquals(
            mapOf("dependency:<outside>/VENDOR.JAR Class-Path lib/a.jar" to "changed"),
            ClasspathFiles.compare(before, found(machine.table(vendor))).files,
        )
    }

    @Test
    fun `an upper-case JAR a dependency's manifest names gives chained rows`(@TempDir base: File) {
        val machine = Machine(base)
        val vendor = jar(File(base, "vendor/vendor.jar"), 0L, manifest("lib/B.JAR"))
        jar(File(base, "vendor/lib/B.JAR"), 0L, manifest("c.jar"))
        jar(File(base, "vendor/lib/c.jar"), 0L, "c.txt" to "c")

        assertTrue(
            "dependency:<outside>/vendor.jar Class-Path lib/B.JAR Class-Path c.jar" in dependencies(machine.table(vendor)),
        )
    }

    @Test
    fun `a zip dependency with no extension follows its manifest`(@TempDir base: File) {
        val machine = Machine(base)
        val vendor = jar(File(base, "vendor/vendor"), 0L, manifest("lib/a.jar"))
        jar(File(base, "vendor/lib/a.jar"), 0L, "a.txt" to "a")

        assertTrue("dependency:<outside>/vendor Class-Path lib/a.jar" in dependencies(machine.table(vendor)))
    }

    @Test
    fun `a text file on the classpath gives its own row only`(@TempDir base: File) {
        val machine = Machine(base)
        val notes = file(base, "vendor/notes.txt", "Class-Path: lib/a.jar\n")
        jar(File(base, "vendor/lib/a.jar"), 0L, "a.txt" to "a")

        assertEquals(
            setOf("dependency:<outside>/notes.txt", ClasspathFiles.DEPENDENCY_ORDER),
            dependencies(machine.table(notes)).keys,
        )
    }

    @Test
    fun `an upper-case JAR a walked jar's manifest names keeps its own row and gives rows for what it names`(
        @TempDir root: File,
    ) {
        val libs = File(root, "build/libs")
        val path = jar(File(libs, "path.jar"), 0L, manifest("VENDOR.JAR notes.txt"))
        jar(File(libs, "VENDOR.JAR"), 0L, manifest("a.jar %zz"))
        jar(File(libs, "a.jar"), 0L, "a.txt" to "a", "dev/A.class" to "bytes")
        file(libs, "notes.txt", "Class-Path: b.jar\n")
        jar(File(libs, "b.jar"), 0L, "b.txt" to "b")

        val digests = files(ClasspathFiles.walk(listOf(path), listOf(), root))

        assertEquals(
            setOf(
                "build/libs/path.jar!/META-INF/MANIFEST.MF",
                "build/libs/VENDOR.JAR",
                "build/libs/VENDOR.JAR Class-Path %zz",
                "build/libs/a.jar!/a.txt",
                "build/libs/a.jar!/dev/A.class",
                "build/libs/notes.txt",
            ),
            digests.keys,
        )
        assertEquals(ClasspathFiles.UNREADABLE, digests["build/libs/VENDOR.JAR Class-Path %zz"])
        assertNotEquals(ClasspathFiles.UNREADABLE, digests["build/libs/VENDOR.JAR"])
    }

    @Test
    fun `each entry is keyed as the table keys its row, build output by the path its files are walked under`(@TempDir dir: File) {
        val root = File(dir, "project").apply { mkdirs() }
        val gradleHome = File(dir, "gradle-home")
        val repository = File(dir, "m2")
        val cached = jar(File(gradleHome, "caches/modules-2/files-2.1/g/a/1/0a/a.jar"), 0L, "a.txt" to "a")
        val released = jar(File(repository, "g/b/1/b-1.jar"), 0L, "b.txt" to "b")
        val elsewhere = jar(File(dir, "elsewhere/c.jar"), 0L, "c.txt" to "c")
        val again = jar(File(dir, "other/c.jar"), 0L, "c.txt" to "d")
        val underRoot = jar(File(root, "repo/g/d/1/d-1.jar"), 0L, "d.txt" to "d")
        val classes = File(root, "app/build/classes").apply { mkdirs() }
        val classpath = listOf(classes, cached, released, elsewhere, again, underRoot)
        val homes = mapOf(ClasspathFiles.GRADLE_USER_HOME to gradleHome, ClasspathFiles.MAVEN_REPOSITORY to repository)

        val keys = ClasspathFiles.keys(classpath, listOf(File(root, "app/build").path), root, homes)
        val rows = found(ClasspathFiles.table(classpath, listOf(File(root, "app/build").path), root, homes))

        assertEquals(classpath.map { it.absoluteFile }, keys.map { it.file })
        for (key in keys.filter { it.read != ClasspathFiles.Read.BUILT }) assertTrue(key.key in rows, "${key.key} in $rows")
        assertEquals(listOf("app/build/classes", "repo/g/d/1/d-1.jar"), keys.filter { it.read == ClasspathFiles.Read.BUILT }.map { it.key })
        assertTrue(rows.keys.any { it.startsWith("repo/g/d/1/d-1.jar!/") }, rows.toString())
    }

    /** Ignores what [paths] and [attributes] name exactly, as a build's normalization would declare them. */
    private fun normalization(paths: Set<String> = emptySet(), attributes: Set<String> = emptySet()) =
        object : ClasspathFiles.Normalization {
            override fun ignoresResource(path: String) = path in paths

            override fun ignoresAttribute(name: String) = name in attributes
        }

    @Test
    fun `a changed file the normalization ignores within its classpath entry is no move, and every other move stays`(@TempDir root: File) {
        val resources = File(root, "app/build/resources/main")
        file(root, "app/build/resources/main/org/build-receipt.properties", "time=2\n")
        file(root, "app/build/resources/main/deeper/org/build-receipt.properties", "time=2\n")
        val appJar = jar(File(root, "app/build/libs/app.jar"), 0L, "org/build-receipt.properties" to "time=2\n")
        val inJar = "app/build/libs/app.jar!/org/build-receipt.properties"
        val keys = listOf(
            "app/build/resources/main/org/build-receipt.properties", "app/build/resources/main/deeper/org/build-receipt.properties", inJar,
        )
        val moved = ClasspathFiles.compare(
            recorded = keys.associateWith { "1" } + ("app/build/resources/main/gone.properties" to "1"),
            current = keys.associateWith { "2" },
        )
        val ignoring = normalization(paths = setOf("org/build-receipt.properties", "gone.properties"))

        // Within the directory on the classpath, not anywhere beneath it; a file that is gone still moves.
        assertEquals(
            setOf("app/build/resources/main/org/build-receipt.properties", inJar),
            ClasspathFiles.normalized(moved, emptyMap(), emptyMap(), ignoring, listOf(resources, appJar), root),
        )
        // A file no classpath entry holds is not taken as ignored, an entry of a jar only a manifest
        // names included, and no normalization ignores nothing.
        assertEquals(setOf(inJar), ClasspathFiles.normalized(moved, emptyMap(), emptyMap(), ignoring, listOf(appJar), root))
        assertEquals(emptySet(), ClasspathFiles.normalized(moved, emptyMap(), emptyMap(), ignoring, emptyList(), root))
        assertEquals(emptySet(), ClasspathFiles.normalized(moved, emptyMap(), emptyMap(), null, listOf(resources), root))
    }

    @Test
    fun `a jar manifest moves unless only attributes the normalization ignores changed, and an older map's still moves`(@TempDir root: File) {
        val jar = File(root, "app/build/libs/app.jar")
        fun manifest(vararg attributes: String) =
            "Manifest-Version: 1.0\n" + attributes.joinToString("") { "$it\n" } + "\nName: dev/sample/\nSealed: false\n\n"
        fun walk(vararg attributes: String): Map<String, String> {
            jar(jar, 0L, "META-INF/MANIFEST.MF" to manifest(*attributes), "dev/sample/a.txt" to "a")
            return found(ClasspathFiles.walk(listOf(jar), emptyList(), root))
        }
        val key = "app/build/libs/app.jar!/META-INF/MANIFEST.MF"
        val ignoring = normalization(attributes = setOf("bnd-lastmodified"))
        val then = walk("Bnd-LastModified: 1", "Built-By: a")
        assertTrue(key + ClasspathFiles.ATTRIBUTES_SUFFIX in then, then.toString())

        val stamped = walk("Bnd-LastModified: 2", "Built-By: a")
        val moved = ClasspathFiles.compare(then, stamped)
        assertEquals(setOf(key), moved.files.keys)
        assertEquals(setOf(key), ClasspathFiles.normalized(moved, then, stamped, ignoring, listOf(jar), root))
        // Added or removed, an ignored attribute is still only that attribute.
        val added = walk("Bnd-LastModified: 2", "Built-By: a", "Bnd-Extra: 1")
        assertEquals(emptySet(), ClasspathFiles.normalized(ClasspathFiles.compare(then, added), then, added, ignoring, listOf(jar), root))
        assertEquals(
            setOf(key),
            ClasspathFiles.normalized(ClasspathFiles.compare(then, added), then, added, normalization(attributes = setOf("bnd-lastmodified", "bnd-extra")), listOf(jar), root),
        )

        val built = walk("Bnd-LastModified: 2", "Built-By: b")
        assertEquals(emptySet(), ClasspathFiles.normalized(ClasspathFiles.compare(then, built), then, built, ignoring, listOf(jar), root))

        // A map recorded before the attribute rows has none to compare with, and reads none as appeared.
        val older = then.filterKeys { !it.endsWith(ClasspathFiles.ATTRIBUTES_SUFFIX) }
        val sinceOlder = ClasspathFiles.compare(older, stamped)
        assertEquals(setOf(key), sinceOlder.files.keys)
        assertEquals(emptySet(), ClasspathFiles.normalized(sinceOlder, older, stamped, ignoring, listOf(jar), root))
        assertEquals(emptySet(), ClasspathFiles.compare(stamped, older).files.keys - key)
    }

    @Test
    fun `two jar names pair when they differ in one version segment only`() {
        val pairing = listOf(
            "core-1.2.jar" to "core-1.3.jar",
            "core-1.0-SNAPSHOT.jar" to "core-1.0.jar",
            "core-1.9-tests.jar" to "core-1.10-tests.jar",
            "core-1.2.jar" to "core-11.2.jar",
            "my-lib-2.0.0-SNAPSHOT.jar" to "my-lib-2.1.0-SNAPSHOT.jar",
        )
        val apart = listOf(
            "core-api-1.0.jar" to "core-impl-1.0.jar",
            "core-1.0.jar" to "core-extra-1.1.jar",
            "core-1.2.jar" to "core-1.3-test-fixtures.jar",
            "core-1.0-RC1.jar" to "core-1.0.jar",
            "core.jar" to "core-1.0.jar",
            "core-1.2.jar" to "core-1.2.jar",
            "core-1.2.jar" to "other-1.3.jar",
        )
        pairing.forEach { (a, b) -> assertTrue(ClasspathFiles.renamedByVersion(a, b), "$a, $b") }
        apart.forEach { (a, b) -> assertTrue(!ClasspathFiles.renamedByVersion(a, b), "$a, $b") }
    }

    @Test
    fun `a built jar renamed by its version pairs only one to one, in its own directory`() {
        val old = "beta/build/libs/beta-1.2.jar"
        val new = "beta/build/libs/beta-1.3.jar"
        val classes = "app/build/classes/java/main"

        assertEquals(mapOf(new to old), ClasspathFiles.renamedJars(listOf(classes, old), listOf(classes, new)))
        // A main jar and its test fixtures renamed together pair main to main, fixtures to fixtures.
        val fixtures = "beta/build/libs/beta-1.2-test-fixtures.jar"
        val newFixtures = "beta/build/libs/beta-1.3-test-fixtures.jar"
        assertEquals(
            mapOf(new to old, newFixtures to fixtures),
            ClasspathFiles.renamedJars(listOf(old, fixtures), listOf(newFixtures, new)),
        )
        // Not a version rename, two candidates, or another directory: nothing pairs.
        assertEquals(emptyMap(), ClasspathFiles.renamedJars(listOf(old), listOf("beta/build/libs/beta-extra-1.3.jar")))
        assertEquals(emptyMap(), ClasspathFiles.renamedJars(listOf(old, "beta/build/libs/beta-1.1.jar"), listOf(new)))
        assertEquals(emptyMap(), ClasspathFiles.renamedJars(listOf(old), listOf(new, "beta/build/libs/beta-1.4.jar")))
        assertEquals(emptyMap(), ClasspathFiles.renamedJars(listOf(old), listOf("gamma/build/libs/beta-1.3.jar")))
        // A jar present at both ends is not renamed.
        assertEquals(emptyMap(), ClasspathFiles.renamedJars(listOf(old), listOf(old, new)))
    }

    /** A classpath view of [classpath] under [root], `beta`'s build directory among its build directories. */
    private fun view(root: File, classpath: List<File>) = object : io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView {
        override val rootDir = root
        override val moduleDirs = mapOf("" to ":", "beta" to ":beta")
        override val buildDirs = mapOf(":" to File(root, "build").absolutePath, ":beta" to File(root, "beta/build").absolutePath)
        override val dependencyHomes = emptyMap<String, File>()
        override val ownPath = ":"
        override fun classpathFiles() = classpath.toSet()
        override fun testOutputFiles() = emptySet<File>()
        override fun compileTimeFiles() = emptySet<File>()
        override fun declaredModules(): Set<String>? = null
        override fun jacocoVersion(): String? = null
        override fun jacocoSetting() = ""
        override fun testJvm(): Int? = null
        override fun agentCeiling(): String? = null
    }

    private val oldJar = "beta/build/libs/beta-1.2.jar"
    private val newJar = "beta/build/libs/beta-1.3.jar"
    private val renamed = mapOf(newJar to oldJar)

    /** What an edit accepted by its effect discounts: the classpath order, which names the jar as it is now. */
    private val order = { row: String -> row == ClasspathFiles.DEPENDENCY_ORDER }

    /** `beta`'s jar at [path] with [entries] beside its class, the manifest giving [attributes]. */
    private fun betaJar(root: File, path: String, vararg entries: Pair<String, String>, attributes: String = "") =
        jar(
            File(root, path), 0L,
            "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\n$attributes",
            "dev/beta/Gamma.class" to "bytes", *entries,
        )

    /** A map recording `beta-1.2.jar` with [entries]; the jar is then gone. */
    private fun recordedBeta(root: File, map: File, vararg entries: Pair<String, String>, attributes: String = "") {
        val old = betaJar(root, oldJar, *entries, attributes = attributes)
        val table = found(ClasspathFiles.table(listOf(old), view(root, listOf(old)).buildDirs.values, root, emptyMap()))
        io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder.writeClasspathFilesTo(
            File(map, io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder.RESOURCE_DIGESTS_FILE), table,
        )
        old.delete()
    }

    @Test
    fun `a renamed jar's entries are compared under its recorded name, and only what moved in it moves`(@TempDir root: File, @TempDir map: File) {
        recordedBeta(root, map, "version.properties" to "v=1\n", "data.txt" to "same")

        val unchanged = betaJar(root, newJar, "version.properties" to "v=1\n", "data.txt" to "same")
        assertEquals(ClasspathFilesVerdict.Unchanged, classpathFilesRule(map, view(root, listOf(unchanged)), discount = order, renamed = renamed))
        // Without the pair, every entry of the jar is gone and appeared, as before; what is walked keeps the name it has now.
        var walked = emptyMap<String, String>()
        val unpaired = assertIs<ClasspathFilesVerdict.Moved>(classpathFilesRule(map, view(root, listOf(unchanged)), discount = order) { walked = it })
        assertEquals("gone", unpaired.moved.files["$oldJar!/data.txt"])
        assertEquals("appeared", unpaired.moved.files["$newJar!/data.txt"])
        assertTrue("$newJar!/data.txt" in walked, walked.keys.toString())

        val changed = betaJar(root, newJar, "version.properties" to "v=2\n", "data.txt" to "same")
        val moved = assertIs<ClasspathFilesVerdict.Moved>(classpathFilesRule(map, view(root, listOf(changed)), discount = order, renamed = renamed) { walked = it })
        assertEquals(mapOf("$oldJar!/version.properties" to "changed"), moved.moved.files)
        assertTrue("$newJar!/version.properties" in walked, walked.keys.toString())

        val gained = betaJar(root, newJar, "version.properties" to "v=1\n", "data.txt" to "same", "extra.txt" to "new")
        val appeared = assertIs<ClasspathFilesVerdict.Moved>(classpathFilesRule(map, view(root, listOf(gained)), discount = order, renamed = renamed))
        assertEquals(mapOf("$oldJar!/extra.txt" to "appeared"), appeared.moved.files)
        assertEquals(null, appeared.moved.traceable(root))

        val listed = betaJar(root, newJar, "version.properties" to "v=1\n", "data.txt" to "same", "META-INF/" to "", "dev/" to "", "dev/beta/" to "")
        val folders = assertIs<ClasspathFilesVerdict.Moved>(classpathFilesRule(map, view(root, listOf(listed)), discount = order, renamed = renamed))
        assertEquals(mapOf(oldJar + ClasspathFiles.DIRECTORIES_SUFFIX to "changed"), folders.moved.files)
    }

    @Test
    fun `a renamed jar keeps its own rows when its recorded name is walked too`(@TempDir root: File) {
        val digests = mapOf("$oldJar!/a.txt" to "1", "$newJar!/a.txt" to "2", "$newJar Class-Path x.jar" to "3")
        assertEquals(digests, ClasspathFiles.renamedRows(digests, renamed))
        assertEquals(
            mapOf("$oldJar!/a.txt" to "2", "$oldJar Class-Path x.jar" to "3", "other.txt" to "4"),
            ClasspathFiles.renamedRows(mapOf("$newJar!/a.txt" to "2", "$newJar Class-Path x.jar" to "3", "other.txt" to "4"), renamed),
        )
    }

    @Test
    fun `what the normalization or stampedFiles leaves out of a renamed jar stays left out, named under its recorded name`(@TempDir root: File, @TempDir map: File) {
        recordedBeta(root, map, "receipt.properties" to "time=1\n", "stamp.txt" to "1", attributes = "Bnd-LastModified: 1\n")
        val current = betaJar(root, newJar, "receipt.properties" to "time=2\n", "stamp.txt" to "2", attributes = "Bnd-LastModified: 2\n")
        val ignoring = normalization(paths = setOf("receipt.properties"), attributes = setOf("bnd-lastmodified"))
        var normalized = emptyMap<String, Pair<String, String>>()
        var stamped = emptyMap<String, Pair<String, String>>()

        val verdict = classpathFilesRule(
            map, view(root, listOf(current)), discount = order, stamped = listOf("**/stamp.txt"), leftOut = { stamped = it },
            normalization = ignoring, normalizedOut = { normalized = it }, renamed = renamed,
        )

        assertEquals(ClasspathFilesVerdict.Unchanged, verdict)
        assertEquals(setOf("$oldJar!/receipt.properties", "$oldJar!/META-INF/MANIFEST.MF"), normalized.keys)
        assertEquals(setOf("$oldJar!/stamp.txt"), stamped.keys)
    }
}
