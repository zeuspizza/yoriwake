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

        for (message in listOf("fix(core): it is quicker", "[core] a fix", "{\"module\":\"core\"}", "core;it", "a%20core")) {
            assertEquals(emptySet(), fromRoot(message), message)
        }
        for (value in listOf("core", "-Dx=core", "core,libs", "fix core", "core/src", "[core/src]")) assertContains(fromRoot(value), "core", value)
        for (value in listOf("libs/{a,b}/src", "$dir/libs/{a,b}/src", "[$dir/libs/]")) assertEquals(setOf("libs/a", "libs/b"), fromRoot(value), value)
        assertContains(reached(dir, "[../lib/x]", "lib"), "lib")
        assertContains(HandedPlaces(dir, emptyList()).parts("-Dx=$dir/web [1]"), "$dir/web [1]")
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
