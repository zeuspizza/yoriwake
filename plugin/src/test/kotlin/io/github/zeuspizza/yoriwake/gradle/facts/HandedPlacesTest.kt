package io.github.zeuspizza.yoriwake.gradle.facts

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.text.Normalizer
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which modules the values a build hands its tests reach, whatever separates two paths in them and whatever a directory's name holds. */
class HandedPlacesTest {

    private fun reached(root: File, value: String, vararg modules: String): Set<String> {
        val places = HandedPlaces(root, modules.toList())
        return modulesHolding(handedPathTokens(listOf(value), File(root, "app"), places), root, modules.associateWith { it })
    }

    /** Each form a build gives a path in, around [path]. */
    private fun forms(path: String, beside: String) = listOf(
        path, "-Dx=$path", "[$path]", "-Dx=[$beside, $path]", "[$path, $beside]", "$beside;$path", "$beside|$path", "$beside,$path", "$beside $path",
        "$beside${File.pathSeparator}$path", "{a=$beside, b=$path}", "-Dx=\"$path\"", "'$path'", "jdbc:sqlite:$path?mode=ro", "-javaagent:$path=verbose",
        "-Xbootclasspath/a:$beside${File.pathSeparator}$path", "$beside+$path",
    )

    /** Names a file system takes on every operating system. */
    private val names = listOf("plain", "First Last", "First - Last", "a, b", "a=b", "a;b", "[a] (b)", "it's", "a & b", "50%25", "é b")

    @Test
    fun `a path reaches its module in every form, whatever the name of the checkout`(@TempDir dir: File) {
        for (name in names) {
            val root = File(dir, name)
            val fixtures = File(root, "lib/src/fixtures")
            val urls = listOf("${fixtures.toURI()}", "[${fixtures.toURI()}]", "-Dx=${fixtures.toPath().toUri()}", "jar:${fixtures.toURI()}!/x")
            for (value in forms(fixtures.path, File(root, "app/x").path) + urls) assertEquals(setOf("lib"), reached(root, value, "lib", "other") - "app", "$name: $value")
        }
    }

    @Test
    fun `a module whose own name holds a separator is reached, and its neighbours are not`(@TempDir dir: File) {
        for (name in names - "plain") {
            val module = "libs/$name"
            for (value in forms(File(dir, "$module/src").path, File(dir, "app/x").path) + "../$module/src" + "[../$module/src]" + "[${File(dir, "$module/src").toURI()}]") {
                assertContains(reached(dir, value, module, "libs/other", "app"), module, value)
                assertEquals(emptySet(), reached(dir, value, module, "libs/other", "app") - module - "app", value)
            }
        }
    }

    @Test
    fun `a module beside the root is reached by its own path`(@TempDir dir: File) {
        val root = File(dir, "First Last/main")
        val beside = File(root, "../b c").normalize()

        for (value in forms("$beside/src", File(root, "app/x").path)) assertEquals(setOf("../b c"), reached(root, value, "lib", "../b c"), value)
    }

    @Test
    fun `the longest of two names that begin alike is found, and a name inside another is not`(@TempDir dir: File) {
        val root = File(dir, "main").apply { mkdirs() }

        assertEquals(setOf("../b c/d e"), reached(root, "[$dir/b c/d e/src]", "../b c/d e", "../b"))
        assertContains(reached(root, "[$dir/b c/d e/src]", "../b c", "../b c/d e"), "../b c/d e")
        assertContains(reached(root, "[../../a,b c/src]", "../a,b", "../a,b c"), "../a,b c")
        assertEquals(setOf("x/a"), reached(root, "[$root/x/a,b2/src]", "x/a", "a,b"), "a list's first path, in no module of the second name")
    }

    @Test
    fun `a word is no path where only the new cuts make it one, and a pattern hands over the directory before it`(@TempDir dir: File) {
        fun fromRoot(value: String) = modulesHolding(
            handedPathTokens(listOf(value), dir, HandedPlaces(dir, listOf("core", "libs/a", "libs/b"))), dir, listOf("core", "libs/a", "libs/b").associateWith { it },
        )

        // As text, on both kinds of system: asked for a file named `core|it`, Windows itself takes `core`, the part before what no name there may hold.
        for ((root, windows) in listOf("C:\\repo" to true, "/repo" to false)) {
            val places = HandedPlaces.ofText(root, listOf("core"), windows)
            for (message in listOf("fix(core): it is quicker", "[core] a fix", "{\"module\":\"core\"}", "core|it", "a%20core")) {
                assertFalse("core" in places.parts(message), "$message, Windows: $windows")
            }
        }
        for (value in listOf("core", "-Dx=core", "core,libs", "fix core", "core/src", "[core/src]")) assertContains(fromRoot(value), "core", value)
        for (value in listOf("libs/{a,b}/src", "$dir/libs/{a,b}/src", "[$dir/libs/]")) assertEquals(setOf("libs/a", "libs/b"), fromRoot(value), value)
        assertContains(reached(dir, "[../lib/x]", "lib"), "lib")
        assertContains(HandedPlaces(dir, emptyList()).parts("-Dx=$dir/web [1]"), "$dir/web [1]")
    }

    /** As text, so that every system shows what Windows does. */
    @Test
    fun `a Windows path is found in every form, by either slash, and a drive is no separator`() {
        for (root in listOf("C:\\repo", "C:\\Users\\First - Last\\a, b", "\\\\server\\share\\my repo")) {
            val places = HandedPlaces.ofText(root, listOf("lib", "my lib"), windows = true)
            fun found(value: String) = places.parts(value).map { it.replace(Regex("[/\\\\]+"), "/") }
            for (at in listOf("lib\\src", "my lib\\src")) {
                val path = "$root\\$at"
                val forward = path.replace('\\', '/')
                val expected = forward.replace("//", "/")
                val url = "file:/" + forward.replace(" ", "%20")
                val forms = listOf(
                    path, forward, path.lowercase(), "-Dx=$path", "[$path]", "[$root\\app\\x, $path]", "$root\\app;$path", "$root\\app|$path", "$root\\app:$path",
                    "{\"dir\":\"${path.replace("\\", "\\\\")}\"}", "-javaagent:$path=verbose", "\"$path\\\"", url, "[$url, x]", "jar:$url!/x",
                )
                for (value in forms) assertTrue(found(value).any { it.startsWith(expected, ignoreCase = true) }, "$value: ${found(value)}")
                for (value in listOf("[$path]", "$root\\app;$path", "-javaagent:$path=verbose")) assertContains(found(value), expected, value)
            }
            assertTrue(found("$root\\libs\\{a,b}\\src").any { it == "$root\\libs\\".replace(Regex("[/\\\\]+"), "/") }, root)
        }

        val places = HandedPlaces.ofText("C:\\repo", listOf("lib"), windows = true)
        for (value in listOf("[D:\\other\\src]", "a|D:\\other\\src")) assertContains(places.parts(value), "D:\\other\\src", value)
        assertContains(places.parts("[file:/D:/other/src]"), "/D:/other/src", "a drive after a URL's slash")
        assertContains(places.parts("core;it"), "core", "the path separator there")
        assertFalse(HandedPlaces.ofText("/repo", listOf("lib"), windows = false).parts("core;it").contains("core"))
    }

    @Test
    fun `a changed file's directory is known by name, though it is no module`(@TempDir dir: File) {
        val ui = File(dir, "web ui, new/dist").path

        assertContains(HandedPlaces(dir, listOf("lib"), listOf("web ui, new/src/a.js")).parts("-Dx=1 -Dui=$ui|y"), ui)
    }

    @Test
    fun `a slash too many hides no path, and places read back from a store find the same`(@TempDir dir: File) {
        val root = File(dir, "First Last")
        val value = "[${root.path.replace(File.separator, File.separator + File.separator)}${File.separator}${File.separator}lib/my src]"
        val bytes = java.io.ByteArrayOutputStream()
        val places = HandedPlaces(root, listOf("lib")).also { it.parts(value) }
        java.io.ObjectOutputStream(bytes).use { it.writeObject(places) }
        val back = java.io.ObjectInputStream(bytes.toByteArray().inputStream()).use { it.readObject() } as HandedPlaces

        assertEquals(setOf("lib"), reached(root, value, "lib", "other"))
        assertEquals(places.parts(value), back.parts(value))
    }

    @Test
    fun `a directory above modules reaches those under it, the root and what only looks like it nothing`(@TempDir dir: File) {
        val root = File(dir, "First Last")

        assertEquals(setOf("libs/a", "libs/b"), reached(root, "[${File(root, "libs")}]", "libs/a", "libs/b", "c"))
        for (value in listOf("[$root]", "$dir", "[/data$root/libs/a]", "[$root-2/libs/a]", "[${root}2/libs/a]", "[x.$root/libs/a]", "libs a")) {
            assertEquals(emptySet(), reached(root, value, "libs/a", "libs/b", "c"), value)
        }
    }

    @Test
    fun `the root's letter case and the way its accents are written do not matter`(@TempDir dir: File) {
        val root = File(dir, "Pr\u00e9 Mier")
        val lib = File(root, "lib/src").path

        for (value in listOf(lib.uppercase(), Normalizer.normalize(lib, Normalizer.Form.NFD), String(lib.toByteArray(), Charsets.ISO_8859_1))) {
            assertEquals(setOf("lib"), reached(root, "[$value]", "lib", "other"), value)
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "a link needs a right there")
    fun `a path that names the checkout by the directory a link leads to reaches its module`(@TempDir dir: File) {
        val real = File(dir.canonicalFile, "real one").apply { mkdirs() }
        val root = Files.createSymbolicLink(File(dir, "link").toPath(), real.toPath()).toFile()

        for (value in forms("$real/lib/src", "$real/app/x")) assertEquals(setOf("lib"), reached(root, value, "lib", "other"), value)
        // A module beside the root by a link into it: its own path counts as handed over too.
        val main = File(dir.canonicalFile, "main").apply { File(this, "libs").mkdirs() }
        Files.createSymbolicLink(File(main.parentFile, "shared").toPath(), File(main, "libs").toPath())
        assertContains(reached(main, "-Dx=$main/libs/a/src", "libs/a", "../shared"), "libs/a")
    }

    @Test
    fun `each part is the path itself, not what stands beside it`(@TempDir dir: File) {
        val root = File(dir, "First Last")
        val jar = File(root, "lib/build/libs/lib.jar").path

        for (value in listOf("$jar=verbose", "[$jar, $jar]", "$jar${File.pathSeparator}$jar")) assertEquals(
            setOf(jar), HandedPlaces(root, listOf("lib")).parts(value).filterTo(mutableSetOf()) { "lib.jar" in it }, value,
        )
    }
}
