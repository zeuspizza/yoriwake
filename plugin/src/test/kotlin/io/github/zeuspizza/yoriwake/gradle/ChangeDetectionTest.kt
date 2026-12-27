package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.changedPaths
import io.github.zeuspizza.yoriwake.gradle.change.defaultBase
import io.github.zeuspizza.yoriwake.gradle.change.trackedPaths
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.gradle.api.provider.ProviderFactory
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The split between what the coverage map can reason about and what it cannot.
 *
 * Getting this wrong in one direction costs time; in the other it skips tests. A path dropped
 * rather than reported as unmappable turns "I cannot reason about this" into "this changed
 * nothing", and the selector acts on the second by running almost nothing.
 */
class ChangeDetectionTest {

    private val providers: ProviderFactory = ProjectBuilder.builder().build().providers


    @Test
    fun `a java-only change set is not inlinable, and anything else is`() {
        // The input to the missing-SMAP refusal. Only a changed Kotlin source can be the body a
        // caller inlines, so only that case needs Kotlin's SMAP signal to be present.
        assertFalse(
            ChangeDetection.split(listOf("src/main/java/com/acme/Thing.java")).inlinableSourceChanged,
            "a Java-only change set has no inline body to be blind to",
        )
        assertTrue(
            ChangeDetection.split(listOf("src/main/kotlin/com/acme/Thing.kt")).inlinableSourceChanged,
            "a changed Kotlin source can be inlined into a caller",
        )
        assertTrue(
            ChangeDetection.split(
                listOf("src/main/java/com/acme/Thing.java", "src/main/kotlin/com/acme/Other.kt"),
            ).inlinableSourceChanged,
            "one Kotlin source among Java ones is enough to need the signal",
        )
        // Groovy has no `inline`, so a Groovy change in a module whose Kotlin carries no SMAP
        // must not be refused for it.
        val groovy = ChangeDetection.split(listOf("src/main/groovy/com/acme/Thing.groovy"))
        assertFalse(groovy.inlinableSourceChanged, "a Groovy source has no inline body")
        assertEquals(setOf("com.acme.Thing"), groovy.classPrefixes)
        assertTrue(groovy.unmappablePaths.isEmpty(), "got ${groovy.unmappablePaths}")
        assertFalse(
            ChangeDetection.split(emptyList()).inlinableSourceChanged,
            "an empty change set has no changed source to inline",
        )
    }

    @Test
    fun `a kotlin source path becomes a class prefix`() {
        val change = ChangeDetection.split(listOf("app/src/main/kotlin/com/acme/Rules.kt"))

        assertEquals(setOf("com.acme.Rules"), change.classPrefixes)
        assertTrue(change.unmappablePaths.isEmpty())
    }

    @Test
    fun `java sources and test sources both map`() {
        val change = ChangeDetection.split(
            listOf(
                "app/src/test/kotlin/com/acme/RulesSpec.kt",
                "lib/src/main/java/com/other/Thing.java",
            )
        )

        assertEquals(setOf("com.acme.RulesSpec", "com.other.Thing"), change.classPrefixes)
    }

    @Test
    fun `a custom source set still maps`() {
        // src/integrationTest/... is as legitimate as src/main; refusing to map it would force a
        // full run for every integration-test edit.
        val change = ChangeDetection.split(listOf("app/src/integrationTest/kotlin/com/acme/A.kt"))

        assertEquals(setOf("com.acme.A"), change.classPrefixes)
    }

    @Test
    fun `a single-project build with no module directory still maps`() {
        // Requiring a module segment made every change in a single-project build unmappable, which
        // is safe and useless: it forces a full run for every edit.
        val change = ChangeDetection.split(listOf("src/main/java/dev/sample/Alpha.java"))

        assertEquals(setOf("dev.sample.Alpha"), change.classPrefixes)
    }

    @Test
    fun `windows separators are normalised`() {
        val change = ChangeDetection.split(listOf("""app\src\main\kotlin\com\acme\A.kt"""))

        assertEquals(setOf("com.acme.A"), change.classPrefixes)
    }

    @Test
    fun `a Groovy source directory maps its Groovy and its jointly compiled Java`() {
        val change = ChangeDetection.split(
            listOf("src/main/groovy/com/acme/Thing.groovy", "app/src/test/groovy/com/acme/Both.java"),
        )

        assertEquals(setOf("com.acme.Thing", "com.acme.Both"), change.classPrefixes)
        assertTrue(change.unmappablePaths.isEmpty(), "got ${change.unmappablePaths}")
    }

    @Test
    fun `a Groovy file outside a Groovy source directory is unmappable`() {
        // Neither compiles it: under resources it is read at run time, under java it is not compiled.
        val paths = listOf(
            "src/main/resources/scripts/x.groovy",
            "src/main/java/com/acme/Thing.groovy",
            "src/main/kotlin/com/acme/Thing.groovy",
            "src/main/groovy/com/acme/Thing.kt",
            "build.gradle",
        )

        assertEquals(paths, ChangeDetection.split(paths).unmappablePaths)
    }

    @Test
    fun `a Scala source is set aside with its path name and named by nothing its text declares`() {
        val root = sourceTree("app/src/test/scala/unit/kafka/Foo.scala" to "package kafka\n\nclass Bar { def one = 1 }\n")

        val change = ChangeDetection.split(listOf("app/src/test/scala/unit/kafka/Foo.scala"), root)

        assertEquals(emptySet(), change.classPrefixes)
        assertEquals(listOf("app/src/test/scala/unit/kafka/Foo.scala"), change.unmappablePaths)
        assertEquals(mapOf("app/src/test/scala/unit/kafka/Foo.scala" to setOf("unit.kafka.Foo")), change.codeLess)
    }

    @Test
    fun `a Java file in a Scala source directory maps as any Java source`() {
        val change = ChangeDetection.split(listOf("src/main/scala/com/acme/Both.java"))

        assertEquals(setOf("com.acme.Both"), change.classPrefixes)
        assertTrue(change.unmappablePaths.isEmpty(), "got ${change.unmappablePaths}")
    }

    @Test
    fun `a Scala file outside a Scala source directory only forces`() {
        val paths = listOf("src/main/resources/x.scala", "src/main/java/com/acme/X.scala", "src/main/scala-2.13/com/acme/X.scala", "src/main/scala/X.kt")

        val change = ChangeDetection.split(paths)

        assertEquals(paths, change.unmappablePaths)
        assertEquals(emptyMap(), change.codeLess)
    }

    @Test
    fun `a Scala source may have been read under any suffix of its path, another source under its path name`() {
        assertEquals(setOf("unit.kafka.Foo", "kafka.Foo", "Foo"), ChangeDetection.readNames("core/src/test/scala/unit/kafka/Foo.scala"))
        assertEquals(setOf("kafka.Foo_jvm"), ChangeDetection.readNames("src/test/kotlin/kafka/Foo.jvm.kt"))
        assertEquals(emptySet(), ChangeDetection.readNames("build.gradle"))
    }

    @Test
    fun `a build script is unmappable, not ignored`() {
        val change = ChangeDetection.split(listOf("app/build.gradle.kts"))

        assertTrue(change.classPrefixes.isEmpty())
        assertEquals(listOf("app/build.gradle.kts"), change.unmappablePaths)
    }

    @Test
    fun `a version catalog is unmappable`() {
        assertEquals(
            listOf("gradle/libs.versions.toml"),
            ChangeDetection.split(listOf("gradle/libs.versions.toml")).unmappablePaths,
        )
    }

    @Test
    fun `a resource is unmappable because coverage cannot see it`() {
        assertEquals(
            listOf("app/src/main/resources/config.yml"),
            ChangeDetection.split(listOf("app/src/main/resources/config.yml")).unmappablePaths,
        )
    }

    @Test
    fun `a mapped and an unmappable path in one change are both reported`() {
        // The unmappable one forces a full run, so losing it would be a silent skip.
        val change = ChangeDetection.split(
            listOf("app/src/main/kotlin/com/acme/A.kt", "app/build.gradle.kts")
        )

        assertEquals(setOf("com.acme.A"), change.classPrefixes)
        assertEquals(listOf("app/build.gradle.kts"), change.unmappablePaths)
    }

    @Test
    fun `a source file outside any module directory is unmappable`() {
        // Nothing to anchor a package to; treating it as mappable would invent a class name.
        assertEquals(
            listOf("Stray.kt"),
            ChangeDetection.split(listOf("Stray.kt")).unmappablePaths,
        )
    }

    @Test
    fun `blank paths are ignored entirely`() {
        val change = ChangeDetection.split(listOf("", "   "))

        assertTrue(change.classPrefixes.isEmpty())
        assertTrue(change.unmappablePaths.isEmpty())
    }

    @Test
    fun `git warnings are not mistaken for changed paths`() {
        // git writes advisory warnings to stderr — on Windows, one CRLF notice per staged file.
        // Merged into stdout, each warning would read as an unexplainable "changed path".
        val repo = java.nio.file.Files.createTempDirectory("yoriwake-repo").toFile()
        try {
            fun git(vararg args: String) = ProcessBuilder("git", *args)
                .directory(repo).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
            git("init")
            git("config", "core.autocrlf", "true")
            File(repo, "src/main/kotlin/com/acme").mkdirs()
            File(repo, "src/main/kotlin/com/acme/A.kt").writeText("class A\n")
            git("add", ".")
            git("-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "base")
            File(repo, "src/main/kotlin/com/acme/A.kt").writeText("class A { val n = 1 }\n")

            assertEquals(
                listOf("src/main/kotlin/com/acme/A.kt"),
                ChangeDetection.changedPaths(providers, repo, "HEAD"),
            )
        } finally {
            repo.deleteRecursively()
        }
    }

    @Test
    fun `build state leaves the clean-tree check when untracked, never when tracked`() {
        val git = ChangeDetection.Runner { arguments ->
            when (arguments.first()) {
                "status" -> listOf("?? .mvn/state", " M .mvn/tracked", "?? notes.txt")
                "ls-files" -> listOf(".mvn/state", "notes.txt")
                else -> null
            }
        }
        val buildState = { path: String -> path.startsWith(".mvn/") }

        assertEquals(listOf(" M .mvn/tracked", "?? notes.txt"), ChangeDetection.status(git, buildState))
        assertEquals(3, ChangeDetection.status(git)?.size)
    }

    @Test
    fun `an untracked Kotlin session file leaves the tree clean, a tracked file under kotlin state does not`() {
        val status = { lines: List<String> -> ChangeDetection.Runner { if (it.first() == "status") lines else null } }

        assertEquals(emptyList(), ChangeDetection.status(status(listOf("?? .kotlin/sessions/kotlin-compiler-1.salive"))))
        assertEquals(emptyList(), ChangeDetection.status(status(listOf("?? app/.kotlin/sessions/kotlin-compiler-2.salive"))))
        assertEquals(listOf(" M .kotlin/tracked.txt"), ChangeDetection.status(status(listOf(" M .kotlin/tracked.txt"))))
    }

    @Test
    fun `an untracked file of Kotlin's own state is no change, a tracked one is`() {
        // Kotlin's compiler daemon writes `.kotlin/sessions/*.salive` while any build runs; where
        // `.gitignore` does not cover `.kotlin/`, counting it would force every selecting run.
        val repo = java.nio.file.Files.createTempDirectory("yoriwake-kotlin-state").toFile()
        try {
            fun git(vararg args: String) = ProcessBuilder("git", *args)
                .directory(repo).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
            git("init")
            File(repo, "lib/.kotlin").mkdirs()
            File(repo, "lib/.kotlin/tracked.txt").writeText("a")
            git("add", ".")
            git("-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "base")
            File(repo, "lib/.kotlin/tracked.txt").writeText("b")
            File(repo, ".kotlin/sessions").mkdirs()
            File(repo, ".kotlin/sessions/kotlin-compiler-1.salive").writeText("")
            File(repo, "buildSrc/.kotlin/errors").mkdirs()
            File(repo, "buildSrc/.kotlin/errors/errors-1.log").writeText("x")
            File(repo, "notes.kotlin").writeText("n")

            assertEquals(
                listOf("lib/.kotlin/tracked.txt", "notes.kotlin"),
                ChangeDetection.changedPaths(providers, repo, "HEAD")?.sorted(),
            )
        } finally {
            repo.deleteRecursively()
        }
    }

    @Test
    fun `git's answer for untracked files leaves an unignored Kotlin state directory out`() {
        // The configuration cache re-checks this answer; files the Kotlin plugin writes during a
        // build must not change it.
        val repo = java.nio.file.Files.createTempDirectory("yoriwake-kotlin-untracked").toFile()
        try {
            fun git(vararg args: String) = ProcessBuilder("git", *args)
                .directory(repo).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
            git("init")
            File(repo, "kept.txt").writeText("k")
            File(repo, ".kotlin/sessions").mkdirs()
            File(repo, ".kotlin/sessions/kotlin-compiler-1.salive").writeText("")
            File(repo, "lib/.kotlin/errors").mkdirs()
            File(repo, "lib/.kotlin/errors/errors-1.log").writeText("x")
            File(repo, "notes.kotlin").writeText("n")

            assertEquals(
                listOf("kept.txt", "notes.kotlin"),
                ChangeDetection.untrackedPaths(ChangeDetection.directRunner(repo))?.sorted(),
            )
        } finally {
            repo.deleteRecursively()
        }
    }

    @Test
    fun `an untracked file below a build directory is no change, one tracked now or at the base is`(@TempDir repo: File) {
        fun git(vararg args: String) = check(
            ProcessBuilder(listOf("git", "-c", "user.email=t@e.com", "-c", "user.name=t") + args)
                .directory(repo).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor() == 0,
        )
        fun write(path: String, text: String) = File(repo, path).apply { parentFile.mkdirs() }.writeText(text)
        git("init")
        write("lib/target/edited.txt", "a")
        write("lib/target/dropped.txt", "a")
        git("add", ".")
        git("commit", "-m", "base")
        write("lib/target/edited.txt", "b")
        git("rm", "--cached", "lib/target/dropped.txt")
        write("lib/target/classes/dev/Größe.class", "x")
        write("lib/target/maven-archiver/pom.properties", "x")
        write("lib/targets/kept.txt", "x")
        write("lib/src/test/resources/lib/target/kept.txt", "x")
        val runner = ChangeDetection.directRunner(repo)

        assertEquals(
            listOf("lib/src/test/resources/lib/target/kept.txt", "lib/target/dropped.txt", "lib/target/edited.txt", "lib/targets/kept.txt"),
            ChangeDetection.changedPaths(runner, repo, "HEAD", listOf("lib/target"))?.sorted(),
        )
        assertEquals(true, ChangeDetection.changedPaths(runner, repo, "HEAD")?.contains("lib/target/maven-archiver/pom.properties"))
    }

    @Test
    fun `a file git has never seen is part of the change set`() {
        // `git diff` cannot see an untracked file, and an empty change set would run almost nothing.
        val repo = java.nio.file.Files.createTempDirectory("yoriwake-untracked").toFile()
        try {
            fun git(vararg args: String) = ProcessBuilder("git", *args)
                .directory(repo).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
            git("init")
            File(repo, "src/main/kotlin/com/acme").mkdirs()
            File(repo, "src/main/kotlin/com/acme/Old.kt").writeText("class Old")
            git("add", ".")
            git("-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "base")
            File(repo, "src/main/kotlin/com/acme/New.kt").writeText("class New")

            val paths = ChangeDetection.changedPaths(providers, repo, "HEAD")

            assertEquals(listOf("src/main/kotlin/com/acme/New.kt"), paths)
            assertEquals(setOf("com.acme.New"), ChangeDetection.split(paths!!).classPrefixes)
        } finally {
            repo.deleteRecursively()
        }
    }

    private fun sourceTree(vararg files: Pair<String, String>): File {
        val root = java.nio.file.Files.createTempDirectory("yoriwake-decl").toFile()
        files.forEach { (path, content) ->
            File(root, path).apply { parentFile.mkdirs() }.writeText(content)
        }
        return root
    }

    @Test
    fun `a file declaring a differently named type contributes that type`() {
        // From the path alone this file would be com.acme.Foo, a name nothing in the map or the
        // loaded set will ever match.
        val root = sourceTree(
            "src/main/kotlin/com/acme/Foo.kt" to "package com.acme\n\nclass Bar { val n = 1 }\n"
        )
        try {
            val change = ChangeDetection.split(listOf("src/main/kotlin/com/acme/Foo.kt"), root)

            assertTrue(change.classPrefixes.contains("com.acme.Bar"), "got ${change.classPrefixes}")
            // The path-derived name stays: it covers the FooKt class for top-level declarations.
            assertTrue(change.classPrefixes.contains("com.acme.Foo"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `enum, fun interface and typealias are all contributed`() {
        // A missed declaration costs a skipped test: a name nothing matches reads as "never loaded".
        val root = sourceTree(
            "src/main/kotlin/com/acme/Types.kt" to
                "package com.acme\n\nenum class Status { A }\nfun interface Handler { fun run() }\n" +
                "typealias Alias = String\n"
        )
        try {
            val prefixes = ChangeDetection.split(listOf("src/main/kotlin/com/acme/Types.kt"), root)
                .classPrefixes

            assertTrue(prefixes.contains("com.acme.Status"), "got $prefixes")
            assertTrue(prefixes.contains("com.acme.Handler"), "got $prefixes")
            assertTrue(prefixes.contains("com.acme.Alias"), "got $prefixes")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `a Java enum is contributed`() {
        val root = sourceTree(
            "src/main/java/com/acme/Kind.java" to "package com.acme;\npublic enum Kind { A, B }\n"
        )
        try {
            assertTrue(
                ChangeDetection.split(listOf("src/main/java/com/acme/Kind.java"), root)
                    .classPrefixes.contains("com.acme.Kind")
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `every class and trait a Groovy file declares is contributed`() {
        val root = sourceTree(
            "src/main/groovy/com/acme/Shapes.groovy" to
                "package com.acme\n\nclass A { int one() { 1 } }\nclass B { int two() { 2 } }\n" +
                "trait T { int three() { 3 } }\n"
        )
        try {
            val prefixes = ChangeDetection.split(listOf("src/main/groovy/com/acme/Shapes.groovy"), root)
                .classPrefixes

            assertEquals(setOf("com.acme.Shapes", "com.acme.A", "com.acme.B", "com.acme.T"), prefixes)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `a Groovy trait is a normal prefix, whatever shares its line`() {
        // Its members run in its helper classes, and groovyc writes no compile-time constant for
        // its fields, so nothing of it is copied into a caller.
        val root = sourceTree(
            "src/main/groovy/com/acme/Tripler.groovy" to
                "package com.acme\ntrait Tripler { static final int K = 3; int thrice(int n) { n * K } }\n"
        )
        try {
            val change = ChangeDetection.split(listOf("src/main/groovy/com/acme/Tripler.groovy"), root)

            assertEquals(setOf("com.acme.Tripler"), change.classPrefixes)
            assertTrue(change.unmappablePaths.isEmpty(), "got ${change.unmappablePaths}")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `a Groovy string of any form never hides a declaration after it`() {
        // The raw-string walk knows only Kotlin's and Java's delimiters. A triple double quote inside
        // a Groovy triple-single-quoted, slashy or dollar-slashy string would pair with the next one
        // and swallow the classes between them.
        val q = "\"".repeat(3)
        val root = sourceTree(
            "src/main/groovy/com/acme/Strings.groovy" to
                "package com.acme\n\nclass A {\n    def single = '''\n$q\n'''\n}\nclass B { }\n" +
                "class C {\n    def slashy = /$q/\n    def dollar = $/\n$q\n/$\n}\nclass D { }\n" +
                "def last = '''$q'''\n"
        )
        try {
            val prefixes = ChangeDetection.split(listOf("src/main/groovy/com/acme/Strings.groovy"), root)
                .classPrefixes

            for (name in listOf("A", "B", "C", "D")) {
                assertTrue("com.acme.$name" in prefixes, "$name is lost; got $prefixes")
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `a file of only constants is unmappable, because its values are inlined`() {
        // javac inlines static final primitives and Strings into every dependent, so the holder may
        // never be loaded while its dependents change. Only a full run is safe.
        val root = sourceTree(
            "src/main/java/com/acme/Limits.java" to
                "package com.acme;\npublic interface Limits {\n    int MAX = 7;\n}\n"
        )
        try {
            val change = ChangeDetection.split(listOf("src/main/java/com/acme/Limits.java"), root)

            assertEquals(listOf("src/main/java/com/acme/Limits.java"), change.unmappablePaths)
            assertTrue(change.classPrefixes.isEmpty(), "got ${change.classPrefixes}")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `an interface with a default method is a normal prefix`() {
        val root = sourceTree(
            "src/main/java/com/acme/Greeter.java" to
                "package com.acme;\npublic interface Greeter {\n    default String hi() { return \"hi\"; }\n}\n"
        )
        try {
            val change = ChangeDetection.split(listOf("src/main/java/com/acme/Greeter.java"), root)

            assertTrue(change.unmappablePaths.isEmpty(), "got ${change.unmappablePaths}")
            assertTrue(change.classPrefixes.contains("com.acme.Greeter"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `a package-private Java type is contributed`() {
        val root = sourceTree(
            "src/main/java/com/acme/Api.java" to
                "package com.acme;\npublic class Api {}\nclass Helper {}\n"
        )
        try {
            val prefixes = ChangeDetection.split(listOf("src/main/java/com/acme/Api.java"), root)
                .classPrefixes

            assertTrue(prefixes.containsAll(listOf("com.acme.Api", "com.acme.Helper")), "got $prefixes")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `a deleted file falls back to the path, rather than losing the change`() {
        // Unreadable is the ordinary case for a deleted or moved file. The path-derived prefix still
        // stands, and a prefix nothing matches forces a full run rather than skipping one.
        val root = sourceTree("keep.txt" to "x")
        try {
            val change = ChangeDetection.split(listOf("src/main/kotlin/com/acme/Gone.kt"), root)

            assertEquals(setOf("com.acme.Gone"), change.classPrefixes)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `a moved file reports both the path it left and the path it arrived at`() {
        // With rename detection on, git names only the destination, and the tests covering the class
        // that vanished from the old path are never selected.
        val repo = java.nio.file.Files.createTempDirectory("yoriwake-rename").toFile()
        try {
            fun git(vararg args: String) = ProcessBuilder("git", *args)
                .directory(repo).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
            git("init")
            File(repo, "src/main/kotlin/com/acme").mkdirs()
            File(repo, "src/main/kotlin/com/acme/Old.kt").writeText("class Old { val n = 1 }")
            git("add", ".")
            git("-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "base")
            git("mv", "src/main/kotlin/com/acme/Old.kt", "src/main/kotlin/com/acme/New.kt")

            val paths = ChangeDetection.changedPaths(providers, repo, "HEAD").orEmpty()

            assertEquals(
                setOf("src/main/kotlin/com/acme/Old.kt", "src/main/kotlin/com/acme/New.kt"),
                paths.toSet(),
            )
        } finally {
            repo.deleteRecursively()
        }
    }

    @Test
    fun `a base that git would read as an option is refused`() {
        // git diff --output=<path> writes files. Refused rather than ignored, so a declined base
        // never silently becomes HEAD.
        val repo = java.nio.file.Files.createTempDirectory("yoriwake-dash").toFile()
        try {
            assertFailsWith<IllegalArgumentException> {
                ChangeDetection.changedPaths(providers, repo, "--output=pwned.txt")
            }
        } finally {
            repo.deleteRecursively()
        }
    }

    @Test
    fun `the default base is the merge base with the branch it came from`() {
        // HEAD would compare against the working tree only, so committed work would look unchanged.
        val repo = java.nio.file.Files.createTempDirectory("yoriwake-base").toFile()
        try {
            fun git(vararg args: String) = ProcessBuilder("git", *args)
                .directory(repo).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
            git("init", "--initial-branch=main")
            File(repo, "src/main/kotlin/com/acme").mkdirs()
            File(repo, "src/main/kotlin/com/acme/A.kt").writeText("class A")
            git("add", ".")
            git("-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "base")
            val mainTip = ProcessBuilder("git", "rev-parse", "HEAD")
                .directory(repo).start().inputStream.bufferedReader().readText().trim()

            git("checkout", "-b", "feature")
            File(repo, "src/main/kotlin/com/acme/B.kt").writeText("class B")
            git("add", ".")
            git("-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "work")

            val base = ChangeDetection.defaultBase(providers, repo)

            assertEquals(mainTip, base?.ref)
            assertEquals(
                setOf("com.acme.B"),
                ChangeDetection.split(
                    ChangeDetection.changedPaths(providers, repo, base!!.ref).orEmpty()
                ).classPrefixes,
            )
        } finally {
            repo.deleteRecursively()
        }
    }

    @Test
    fun `a CI-shaped checkout of a project whose default branch is not main resolves no base`() {
        // The shape `actions/checkout` produces: a detached HEAD, no upstream, no origin/HEAD. The
        // name list only rescues a default branch it knows.
        //
        // Every git exit code is checked: a failed setup would leave an empty directory where both
        // assertions pass vacuously.
        val origin = java.nio.file.Files.createTempDirectory("yoriwake-origin").toFile()
        val clone = java.nio.file.Files.createTempDirectory("yoriwake-ci").toFile()
        try {
            fun git(dir: File, vararg args: String) {
                val code = ProcessBuilder("git", *args)
                    .directory(dir).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
                check(code == 0) { "git ${args.joinToString(" ")} failed with $code" }
            }
            git(origin, "init", "--initial-branch=trunk")
            File(origin, "src/main/kotlin/com/acme").mkdirs()
            File(origin, "src/main/kotlin/com/acme/A.kt").writeText("class A")
            git(origin, "add", ".")
            git(origin, "-c", "user.email=t@e.com", "-c", "user.name=t", "-c", "commit.gpgsign=false",
                "commit", "-m", "base")

            clone.deleteRecursively()
            val cloned = ProcessBuilder("git", "clone", origin.absolutePath, clone.absolutePath)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
            check(cloned == 0) { "git clone failed with $cloned" }
            git(clone, "remote", "set-head", "origin", "--delete")
            val head = ProcessBuilder("git", "rev-parse", "HEAD")
                .directory(clone).start().inputStream.bufferedReader().readText().trim()
            check(head.isNotEmpty()) { "no HEAD in the clone" }
            git(clone, "checkout", "--detach", head)

            assertEquals(null, ChangeDetection.defaultBase(providers, clone))

            // That an empty change set forces a full run is pinned in ChangeSelectionTest.
        } finally {
            origin.deleteRecursively()
            clone.deleteRecursively()
        }
    }

    @Test
    fun `a build under a subdirectory of the repo gets paths rebased onto its own root`() {
        // `git diff --name-only` reports paths relative to the repository root even when run from a
        // subdirectory; everything downstream resolves them against the Gradle root.
        // `git ls-files --others` prints cwd-relative paths instead, so only the diff list is rebased.
        val repo = java.nio.file.Files.createTempDirectory("yoriwake-monorepo").toFile()
        try {
            fun git(vararg args: String) {
                val code = ProcessBuilder("git", *args)
                    .directory(repo).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
                check(code == 0) { "git ${args.joinToString(" ")} failed with $code" }
            }
            git("init", "--initial-branch=main")
            val build = File(repo, "backend")
            File(build, "src/main/kotlin/com/acme").mkdirs()
            File(build, "src/main/kotlin/com/acme/A.kt").writeText("class A")
            File(repo, "unrelated").mkdirs()
            File(repo, "unrelated/Outside.kt").writeText("class Outside")
            git("add", ".")
            git("-c", "user.email=t@e.com", "-c", "user.name=t", "-c", "commit.gpgsign=false",
                "commit", "-m", "base")
            File(build, "src/main/kotlin/com/acme/A.kt").writeText("class A { fun f() = 1 }")
            File(repo, "unrelated/Outside.kt").writeText("class Outside { fun g() = 2 }")

            // The Gradle root is `backend`, not the repository root.
            val paths = ChangeDetection.changedPaths(providers, build, "HEAD").orEmpty()

            // Rebased onto the build, so `split` can resolve the file and read its declared types.
            assertContains(paths, "src/main/kotlin/com/acme/A.kt")
            // Outside the build: kept verbatim, so it stays unmappable and forces a full run.
            assertContains(paths, "unrelated/Outside.kt")
        } finally {
            repo.deleteRecursively()
        }
    }

    @Test
    fun `no resolvable branch base yields null so the caller can fall back`() {
        val repo = java.nio.file.Files.createTempDirectory("yoriwake-nobase").toFile()
        try {
            ProcessBuilder("git", "init").directory(repo).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()

            assertEquals(null, ChangeDetection.defaultBase(providers, repo))
        } finally {
            repo.deleteRecursively()
        }
    }

    @Test
    fun `git failure yields null rather than an empty change set`() {
        // Empty means "nothing changed", which the selector acts on by running almost nothing.
        // "git could not tell us" must force a full run instead, so the two cannot share a value.
        val notARepo = java.nio.file.Files.createTempDirectory("yoriwake-not-a-repo").toFile()
        try {
            assertEquals(null, ChangeDetection.changedPaths(providers, notARepo, "HEAD"))
        } finally {
            notARepo.delete()
        }
    }

    @Test
    fun `a type whose declaration carries an annotation on the same line is still named`(
        @TempDir dir: File,
    ) {
        // A type no prefix names is one no rule can reason about: it can neither force nor be
        // vouched for.
        val file = File(dir, "src/main/kotlin/com/acme/Ids.kt").apply { parentFile.mkdirs() }
        file.writeText(
            """
            package com.acme

            @JvmInline
            value class Wrapped(val raw: String)

            @Deprecated("moved") class Legacy
            """.trimIndent()
        )

        val change = ChangeDetection.split(listOf("src/main/kotlin/com/acme/Ids.kt"), dir)

        assertContains(change.classPrefixes, "com.acme.Wrapped")
        assertContains(change.classPrefixes, "com.acme.Legacy")
    }

    @Test
    fun `an edit in a submodule nested in one whose gitmodules ignores it reports the outer submodule`(@TempDir dir: File) {
        val outer = File(dir, "outer")
        val lib = File(outer, "lib")
        // A name and a path with a space, as `git submodule add <url> "third party"` gives.
        val inner = File(lib, "third party").apply { mkdirs() }
        fun commit(repo: File) {
            git(repo, "add", ".")
            git(repo, "-c", "user.email=t@e.com", "-c", "user.name=t", "-c", "commit.gpgsign=false", "commit", "-m", "c")
        }
        File(inner, "mode.txt").writeText("strict")
        git(inner, "init")
        commit(inner)
        File(lib, ".gitmodules").writeText("[submodule \"third party\"]\n\tpath = third party\n\turl = ./third\n\tignore = all\n")
        git(lib, "init")
        commit(lib)
        File(outer, ".gitmodules").writeText("[submodule \"lib\"]\n\tpath = lib\n\turl = ./lib\n")
        git(outer, "init")
        commit(outer)

        File(inner, "mode.txt").writeText("lenient")
        val git = ChangeDetection.directRunner(outer)

        assertEquals(listOf("lib"), ChangeDetection.trackedPaths(git, outer, "HEAD"))
        assertEquals(listOf(" M lib"), ChangeDetection.status(git))

        // A gitlink `.gitmodules` does not name must not cost the answer.
        val stray = File(outer, "stray").apply { mkdirs() }
        File(stray, "f.txt").writeText("x")
        git(stray, "init")
        commit(stray)
        commit(outer)
        File(inner, "mode.txt").writeText("strict again")

        assertEquals(listOf("lib"), ChangeDetection.trackedPaths(git, outer, "HEAD"))
    }

    private fun git(dir: File, vararg args: String) {
        val exit = ProcessBuilder("git", *args).directory(dir).redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
        assertEquals(0, exit, "git ${args.joinToString(" ")}")
    }

    /** A runner that answers every command with its own words, null for [failing] ones, and counts them. */
    private class Counting(val failing: Set<String> = emptySet()) : ChangeDetection.Runner {
        val asked = mutableListOf<String>()
        override fun run(arguments: List<String>): List<String>? {
            val command = arguments.joinToString(" ")
            asked += command
            return if (command in failing) null else listOf(command)
        }
    }

    @Test
    fun `an invocation asks the top level and a git path once, and HEAD and status each time`(@TempDir dir: File) {
        val counting = Counting()
        val git = ChangeDetection.memoisingRunner(dir, java.util.concurrent.ConcurrentHashMap(), counting)
        val asked = listOf(
            listOf("rev-parse", "--show-toplevel"), listOf("rev-parse", "--git-path", "logs/HEAD"),
            listOf("rev-parse", "HEAD"), listOf("status", "--porcelain", "--untracked-files=all", "--ignore-submodules=none"),
            listOf("ls-files", "--others", "--exclude-standard"), listOf("diff", "--name-only", "HEAD"),
        )

        repeat(2) { asked.forEach { assertEquals(listOf(it.joinToString(" ")), git.run(it)) } }

        assertEquals(1, counting.asked.count { it == "rev-parse --show-toplevel" })
        assertEquals(1, counting.asked.count { it == "rev-parse --git-path logs/HEAD" })
        assertEquals(2, counting.asked.count { it == "rev-parse HEAD" })
        assertEquals(2, counting.asked.count { it.startsWith("status ") })
        assertEquals(2, counting.asked.count { it.startsWith("ls-files ") })
        assertEquals(2, counting.asked.count { it.startsWith("diff ") })
    }

    @Test
    fun `a merge base is kept only between two commits named by id`(@TempDir dir: File) {
        val counting = Counting()
        val git = ChangeDetection.memoisingRunner(dir, java.util.concurrent.ConcurrentHashMap(), counting)
        val a = "a".repeat(40)
        val b = "b".repeat(40)

        repeat(2) {
            git.run(listOf("merge-base", "--end-of-options", a, b))
            git.run(listOf("merge-base", "--end-of-options", a, "main"))
            git.run(listOf("merge-base", "HEAD", "@{upstream}"))
        }

        assertEquals(1, counting.asked.count { it == "merge-base --end-of-options $a $b" })
        assertEquals(2, counting.asked.count { it == "merge-base --end-of-options $a main" })
        assertEquals(2, counting.asked.count { it == "merge-base HEAD @{upstream}" })
    }

    @Test
    fun `a question git could not answer is asked again`(@TempDir dir: File) {
        val counting = Counting(failing = setOf("rev-parse --show-toplevel"))
        val git = ChangeDetection.memoisingRunner(dir, java.util.concurrent.ConcurrentHashMap(), counting)

        repeat(2) { assertEquals(null, git.run(listOf("rev-parse", "--show-toplevel"))) }

        assertEquals(2, counting.asked.size)
    }

    @Test
    fun `two build roots keep their own answers`(@TempDir dir: File) {
        val memo = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
        val first = Counting()
        val second = Counting()

        ChangeDetection.memoisingRunner(File(dir, "a"), memo, first).run(listOf("rev-parse", "--show-toplevel"))
        ChangeDetection.memoisingRunner(File(dir, "b"), memo, second).run(listOf("rev-parse", "--show-toplevel"))

        assertEquals(1, first.asked.size)
        assertEquals(1, second.asked.size)
    }

    @Test
    fun `a dotted Kotlin file name maps to the class Kotlin names it`() {
        // Platform.jvm.kt compiles its top-level functions to Platform_jvmKt; the dotted name
        // matches no class, and a prefix no class answers to forces a full run.
        val prefixes = ChangeDetection.split(listOf("src/jvmMain/kotlin/dev/shared/Platform.jvm.kt")).classPrefixes

        assertEquals(setOf("dev.shared.Platform_jvm"), prefixes)
    }

    @Test
    fun `a dotted Kotlin file still contributes the classes it declares`() {
        val root = sourceTree("src/main/kotlin/a/Foo.android.kt" to "package a\n\nclass Foo { val n = 1 }\n")
        try {
            val prefixes = ChangeDetection.split(listOf("src/main/kotlin/a/Foo.android.kt"), root).classPrefixes

            assertEquals(setOf("a.Foo_android", "a.Foo"), prefixes)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `a dot in a Java file name is left as it is`() {
        assertEquals(setOf("a.Foo.bar"), ChangeDetection.split(listOf("src/main/java/a/Foo.bar.java")).classPrefixes)
        assertEquals(setOf("a.B"), ChangeDetection.split(listOf("src/main/kotlin/a/B.kt")).classPrefixes)
    }

    private fun inlineOnly(content: String): Set<String> {
        val root = sourceTree("src/main/kotlin/a/Inlines.kt" to content)
        try {
            return ChangeDetection.split(listOf("src/main/kotlin/a/Inlines.kt"), root).inlineOnly
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `a file of only inline functions is read as one`() {
        assertEquals(
            setOf("a.Inlines"),
            inlineOnly(
                "@file:Suppress(\"NOTHING_TO_INLINE\")\npackage a\n\nimport kotlin.math.max\n\n" +
                    "/** Four times. */\ninline fun quad(n: Int) = n * 4\n\n" +
                    "@PublishedApi\ninternal inline fun <reified T> named(): String {\n" +
                    "    val name = T::class.simpleName\n    return \"\$name\"\n}\n\n" +
                    "inline fun twice(\n    n: Int,\n): Int = max(n, n) * 2\n"
            ),
        )
    }

    @Test
    fun `a file that declares anything beside its inline functions is not`() {
        val head = "package a\n\ninline fun quad(n: Int) = n * 4\n"
        listOf(
            "fun plain(n: Int) = n + 1\n",
            "fun String.shout() = uppercase()\n",
            "fun <T> List<T>.second(): T = this[1]\n",
            "val cache = mutableMapOf<String, Int>()\n",
            "inline class Id(val v: Int)\n",
            "@JvmInline value class Id(val v: Int)\n",
            "class Foo\n",
            "@Deprecated(\"old\") class Old(val v: Int)\n",
            "typealias Name = String\n",
            "expect inline fun platform(): String\n",
            "inline val size get() = 1\n",
            "inline fun one() = 1; fun two() = 2\n",
            "inline fun three() =\n    3\n",
        ).forEach { extra ->
            assertEquals(emptySet(), inlineOnly(head + extra), "read as inline-only with: $extra")
        }
    }

    @Test
    fun `an inline function inside a raw string or a comment is not read as code`() {
        // The sample is text: the file holds a plain function and nothing inline.
        assertEquals(
            emptySet(),
            inlineOnly("package a\n\nfun plain() = \"\"\"\ninline fun sample() = 1\n\"\"\"\n"),
        )
        // Nor does a declaration inside one count against an inline function that returns it.
        assertEquals(
            setOf("a.Inlines"),
            inlineOnly("package a\n\ninline fun sample() = \"\"\"\nval x = 1\n\"\"\"\n"),
        )
        // And a plain function in a comment does not hide the inline one.
        assertEquals(
            setOf("a.Inlines"),
            inlineOnly("package a\n\n// fun plain() = 1\n/* val x = 2 */\ninline fun quad(n: Int) = n * 4\n"),
        )
    }

    @Test
    fun `a Kotlin file moved and edited is paired with the path it moved from`(@TempDir repo: File) {
        fun git(vararg args: String) = ProcessBuilder("git", *args)
            .directory(repo).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
        val body = (1..20).joinToString("\n") { "fun f$it(n: Int): Int = n + $it" }
        File(repo, "lib/src/main/kotlin/pkg").mkdirs()
        File(repo, "settings.gradle.kts").writeText("")
        File(repo, "lib/src/main/kotlin/pkg/Foo.kt").writeText("package pkg\n$body\n")
        File(repo, "lib/src/main/kotlin/pkg/Gone.kt").writeText("package pkg\nclass Gone\n")
        git("init")
        git("add", ".")
        git("-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "base")
        git("mv", "lib/src/main/kotlin/pkg/Foo.kt", "lib/src/main/kotlin/pkg/FooMoved.kt")
        File(repo, "lib/src/main/kotlin/pkg/FooMoved.kt").appendText("fun added(): Int = 0\n")
        // Added beside a deleted file it shares nothing with: no move.
        git("rm", "-q", "lib/src/main/kotlin/pkg/Gone.kt")
        File(repo, "lib/src/main/kotlin/pkg/Other.kt").writeText("package other\nobject Unrelated { val x = listOf(1, 2, 3) }\n")
        git("add", ".")

        val runner = ChangeDetection.directRunner(repo)

        assertEquals(
            mapOf("lib/src/main/kotlin/pkg/FooMoved.kt" to "lib/src/main/kotlin/pkg/Foo.kt"),
            ChangeDetection.movedKotlinSources(runner, repo, "HEAD"),
        )
        // From a build rooted below the repository, as trackedPaths names them.
        assertEquals(
            mapOf("src/main/kotlin/pkg/FooMoved.kt" to "src/main/kotlin/pkg/Foo.kt"),
            ChangeDetection.movedKotlinSources(ChangeDetection.directRunner(File(repo, "lib")), File(repo, "lib"), "HEAD"),
        )
    }

    @Test
    fun `git failing to list moves pairs nothing`() {
        assertEquals(emptyMap(), ChangeDetection.movedKotlinSources({ null }, File("."), "HEAD"))
    }

    @Test
    fun `a source under a further compile root is named by its path below that root`() {
        val roots = listOf("src/main/java11", "src/test/java11")
        val change = ChangeDetection.split(
            listOf("src/main/java11/a/Overlay.java", "src/test/java11/a/OverlayTest.java", "src/main/java11/a/notes.txt"),
            null, roots,
        )
        assertEquals(setOf("a.Overlay", "a.OverlayTest"), change.classPrefixes)
        assertEquals(listOf("src/main/java11/a/notes.txt"), change.unmappablePaths)
        assertEquals("a.Overlay", ChangeDetection.pathName("src/main/java11/a/Overlay.java", roots))
    }

    @Test
    fun `the longest of two nested compile roots names the source`() {
        val change = ChangeDetection.split(listOf("gen/src/a/B.java"), null, listOf("gen", "gen/src"))
        assertEquals(setOf("a.B"), change.classPrefixes)
    }

    @Test
    fun `a source under a resource directory or an uncompiled java11 directory stays unmappable`() {
        val paths = listOf("src/test/resources/a/Fixture.java", "src/main/java11/a/Overlay.java")
        assertEquals(paths, ChangeDetection.split(paths).unmappablePaths)
        assertEquals(paths, ChangeDetection.split(paths, null, listOf("src/main/java9")).unmappablePaths)
    }

    @Test
    fun `a file of only inline functions under a further compile root is still read as one`(@TempDir root: File) {
        File(root, "src/main/kotlin11/a/Inlines.kt").apply { parentFile.mkdirs() }.writeText("package a\n\ninline fun twice(n: Int) = n * 2\n")
        assertEquals(setOf("a.Inlines"), ChangeDetection.split(listOf("src/main/kotlin11/a/Inlines.kt"), root, listOf("src/main/kotlin11")).inlineOnly)
    }

    @Test
    fun `module-info under a further compile root is judged as under src main java`(@TempDir root: File) {
        val text = "module a { requires java.base; }\n"
        listOf("src/main/java", "src/main/java11").forEach { File(root, "$it/module-info.java").apply { parentFile.mkdirs() }.writeText(text) }
        val plain = ChangeDetection.split(listOf("src/main/java/module-info.java"), root)
        val overlay = ChangeDetection.split(listOf("src/main/java11/module-info.java"), root, listOf("src/main/java11"))
        assertEquals(plain.classPrefixes, overlay.classPrefixes)
        assertEquals(plain.unmappablePaths.size, overlay.unmappablePaths.size)
        assertEquals(plain.codeLess.values.toList(), overlay.codeLess.values.toList())
    }

    @Test
    fun `a file a base tracked is not untracked once it leaves the index, and git failing says nothing`() {
        // `gone` was tracked at the first base, `stamped` only at the second; both are on disk still.
        fun git(fails: String? = null) = ChangeDetection.Runner { arguments ->
            when {
                fails != null && fails in arguments -> null
                "ls-files" in arguments -> listOf(".idea/gone.xml", ".idea/stamped.xml", ".idea/workspace.xml")
                "diff" in arguments -> if ("base" in arguments) listOf(".idea/gone.xml") else listOf(".idea/stamped.xml")
                else -> null
            }
        }
        val root = File(".")

        assertEquals(setOf(".idea/workspace.xml"), ChangeDetection.untrackedSince(git(), root, listOf("base", "stamp")))
        assertEquals(null, ChangeDetection.untrackedSince(git(fails = "ls-files"), root, listOf("base")))
        assertEquals(null, ChangeDetection.untrackedSince(git(fails = "stamp"), root, listOf("base", "stamp")))
    }
}

/**
 * Declarations inside code samples are data, not declarations.
 *
 * Tests often hold Kotlin samples in raw strings. A class that exists only there is covered by
 * nothing, so naming it in the change set would needlessly force a full run.
 */
class RawStringDeclarationsTest {

    /** Three double quotes, built rather than written, so this file can talk about raw strings. */
    private val q = "\"".repeat(3)

    private fun typesOf(dir: File, source: String): Set<String> {
        val path = "m/src/test/kotlin/dev/sample/Spec.kt"
        File(dir, path).parentFile.mkdirs()
        File(dir, path).writeText(source)
        return ChangeDetection.split(listOf(path), dir).classPrefixes
    }

    @Test
    fun `a class declared inside a raw string is not a declared type`(@TempDir dir: File) {
        val types = typesOf(
            dir,
            "package dev.sample\nclass Spec {\n    val code = $q\n        class Foo\n" +
                "        class Bar\n    $q\n}\n",
        )

        assertTrue("dev.sample.Spec" in types, "the real declaration must survive; got $types")
        assertFalse("dev.sample.Foo" in types, "Foo exists only inside a code sample; got $types")
        assertFalse("dev.sample.Bar" in types, "Bar exists only inside a code sample; got $types")
    }

    @Test
    fun `a declaration after a raw string is still found`(@TempDir dir: File) {
        val types = typesOf(
            dir,
            "package dev.sample\nval code = $q\n    class Foo\n$q\nclass Real\n",
        )

        assertTrue("dev.sample.Real" in types, "got $types")
        assertFalse("dev.sample.Foo" in types, "got $types")
    }

    @Test
    fun `an unbalanced delimiter suppresses nothing`(@TempDir dir: File) {
        // A wrongly suppressed declaration is a silently skipped test, so an unparseable file keeps
        // every candidate.
        val types = typesOf(dir, "package dev.sample\nval code = $q\nclass Foo\n")

        assertTrue("dev.sample.Foo" in types, "an unparsable file must keep every candidate; got $types")
    }

    @Test
    fun `a triple quote in a comment does not mis-pair the real delimiters`(@TempDir dir: File) {
        // Pairing three-quote runs in order, ignoring comments, would shift by one here and
        // swallow `class Real` while keeping the phantom `Foo`.
        val types = typesOf(
            dir,
            "package dev.sample\n" +
                "// a raw string starts with " + q + "\n" +
                "val sample = " + q + "\n    class Foo\n" + q + "\n" +
                "class Real\n" +
                "// and it ends with " + q + "\n" +
                "class AlsoReal\n",
        )

        assertTrue("dev.sample.Real" in types, "a real class must survive; got $types")
        assertTrue("dev.sample.AlsoReal" in types, "a real class must survive; got $types")
        assertFalse("dev.sample.Foo" in types, "Foo is only a code sample; got $types")
    }

    @Test
    fun `a triple quote in a block comment is not a delimiter`(@TempDir dir: File) {
        val types = typesOf(
            dir,
            "package dev.sample\n/* KDoc mentioning " + q + " here */\nclass Real\n",
        )

        assertTrue("dev.sample.Real" in types, "got $types")
    }

    @Test
    fun `an unbalanced block comment suppresses nothing`(@TempDir dir: File) {
        // A comment that never closes means everything after it was read as code. Suppressing on
        // that reading is how a real declaration is lost, so the answer is to suppress nothing.
        val types = typesOf(dir, "package dev.sample\n/* never closed " + q + "\nclass Real\n")

        assertTrue("dev.sample.Real" in types, "got $types")
    }

    @Test
    fun `a declaration on the line after a closing delimiter survives`(@TempDir dir: File) {
        // A range ending one character too late would swallow the next line.
        val types = typesOf(
            dir,
            "package dev.sample\nval a = " + q + "\nclass Foo\n" + q + "\nclass Real\n",
        )

        assertTrue("dev.sample.Real" in types, "got $types")
        assertFalse("dev.sample.Foo" in types, "got $types")
    }

    @Test
    fun `a raw string whose content ends in a quote is consumed whole`(@TempDir dir: File) {
        // The terminator is the last three quotes of a run; stopping at the first shifts every
        // later pairing.
        val types = typesOf(
            dir,
            "package dev.sample\nval a = " + q + "abc\"" + q + "\nclass Real\n" +
                "val b = " + q + "\nclass Foo\n" + q + "\n",
        )

        assertTrue("dev.sample.Real" in types, "got $types")
        assertFalse("dev.sample.Foo" in types, "got $types")
    }

    @Test
    fun `an empty raw string swallows no neighbouring code`(@TempDir dir: File) {
        val types = typesOf(dir, "package dev.sample\nval a = " + q + q + "\nclass Real\n")

        assertTrue("dev.sample.Real" in types, "got $types")
    }

    @Test
    fun `a file with no raw strings keeps every declaration`(@TempDir dir: File) {
        val types = typesOf(dir, "package dev.sample\nclass One\nclass Two\ninterface Three\n")

        assertTrue("dev.sample.One" in types, "got $types")
        assertTrue("dev.sample.Two" in types, "got $types")
        assertTrue("dev.sample.Three" in types, "got $types")
    }

    @Test
    fun `a package statement inside a code sample is not the file's package`(@TempDir dir: File) {
        val types = typesOf(
            dir,
            "val a = " + q + "\npackage wrong.place\nclass Foo\n" + q + "\nclass Real\n",
        )

        assertTrue("Real" in types, "the real class is in the default package here; got $types")
        assertFalse("wrong.place.Real" in types, "got $types")
    }

    @Test
    fun `two separate raw strings are both suppressed`(@TempDir dir: File) {
        val types = typesOf(
            dir,
            "package dev.sample\nval a = $q\nclass Foo\n$q\nclass Middle\nval b = $q\nclass Bar\n$q\n",
        )

        assertTrue("dev.sample.Middle" in types, "got $types")
        assertFalse("dev.sample.Foo" in types, "got $types")
        assertFalse("dev.sample.Bar" in types, "got $types")
    }

    @Test
    fun `an attached HEAD names its branch`(@TempDir dir: File) {
        branchRepo(dir)
        repoGit(dir, "checkout", "-q", "-b", "feature/x")

        assertEquals(ChangeDetection.CheckedOut.Branch("feature/x"), ChangeDetection.checkedOut(raw(dir)))
    }

    @Test
    fun `a detached HEAD lists the local and remote-tracking branches that contain it`(@TempDir dir: File) {
        branchRepo(dir)
        repoGit(dir, "remote", "add", "origin", "../nowhere")
        repoGit(dir, "update-ref", "refs/remotes/origin/main", "HEAD")
        commitIn(dir, "ahead")
        repoGit(dir, "update-ref", "refs/remotes/origin/main", "HEAD")
        repoGit(dir, "checkout", "-q", "--detach", "HEAD~1")

        val head = ChangeDetection.checkedOut(raw(dir))

        assertEquals(
            ChangeDetection.CheckedOut.Detached(
                listOf(ChangeDetection.BranchRef("main", "main"), ChangeDetection.BranchRef("origin/main", "main")),
            ),
            head,
        )
    }

    @Test
    fun `a pull request's merge ref is not a branch, and a tag is never read`(@TempDir dir: File) {
        branchRepo(dir)
        repoGit(dir, "remote", "add", "origin", "../nowhere")
        repoGit(dir, "checkout", "-q", "--detach")
        commitIn(dir, "merge commit")
        repoGit(dir, "update-ref", "refs/remotes/pull/1/merge", "HEAD")
        repoGit(dir, "tag", "v1")

        assertEquals(ChangeDetection.CheckedOut.Detached(emptyList()), ChangeDetection.checkedOut(raw(dir)))
    }

    @Test
    fun `git that cannot answer is a failure, never a detached HEAD`() {
        val head = ChangeDetection.checkedOut { null }

        val failed = head as ChangeDetection.CheckedOut.Failed
        assertContains(failed.reason, "git")
    }

    @Test
    fun `a detached HEAD whose later git calls cannot answer is a failure naming the command`() {
        fun detachedThen(failing: String): (List<String>) -> String? = { args ->
            when {
                args.first() == failing -> null
                args.first() == "rev-parse" -> "HEAD"
                args.first() == "for-each-ref" -> "refs/heads/main"
                else -> "origin"
            }
        }

        for ((failing, command) in listOf("for-each-ref" to "git for-each-ref", "remote" to "git remote")) {
            val head = ChangeDetection.checkedOut(detachedThen(failing))

            val failed = head as ChangeDetection.CheckedOut.Failed
            assertContains(failed.reason, command)
        }
    }

    @Test
    fun `an unexpected answer for the symbolic name is a failure, never a detached HEAD`() {
        val head = ChangeDetection.checkedOut { args -> if (args.first() == "rev-parse") "refs/tags/v1" else "" }

        val failed = head as ChangeDetection.CheckedOut.Failed
        assertContains(failed.reason, "git rev-parse --symbolic-full-name HEAD")
        assertContains(failed.reason, "refs/tags/v1")
    }

    private fun raw(dir: File): (List<String>) -> String? = { ChangeDetection.rawGit(dir, it) }

    private fun branchRepo(dir: File) {
        repoGit(dir, "init", "-q", "-b", "main")
        commitIn(dir, "base")
    }

    private fun commitIn(dir: File, message: String) =
        repoGit(dir, "-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-q", "--allow-empty", "-m", message)

    private fun repoGit(dir: File, vararg args: String) {
        val exit = ProcessBuilder("git", *args).directory(dir).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
        assertEquals(0, exit, "git ${args.joinToString(" ")}")
    }

}
