package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.report.UnmatchedDeclarations
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A declared dependency that matches no file protects nothing, so it is reported; one that matches
 * a file the repository tracks, or holds untracked and not ignored, is not.
 */
class UnmatchedDeclarationsTest {

    /** A git that lists [files] whatever it is asked, and records what it was asked. */
    private class Listing(private vararg val files: String) : (List<String>) -> String? {
        val asked = mutableListOf<List<String>>()
        override fun invoke(arguments: List<String>): String? {
            asked += arguments
            return files.joinToString("\u0000", postfix = "\u0000")
        }
    }

    @Test
    fun `a glob a listed file matches is not reported, a misspelt one is`() {
        val git = Listing("docker/compose.yaml", "src/main/resources/db/migration/V1.sql")

        val unmatched = UnmatchedDeclarations.unmatched(
            listOf("docker/compose.yaml", "docker/compose.yml", "src/main/resources/db/migrations/**"), git = git,
        )

        assertEquals(setOf("docker/compose.yml", "src/main/resources/db/migrations/**"), unmatched.keys)
    }

    @Test
    fun `the listing is narrowed to each glob's literal directory`() {
        val git = Listing()

        UnmatchedDeclarations.unmatched(listOf("docker/compose.yml", "docker/*.sql", "a/b/**/c.txt"), git = git)

        assertEquals(
            listOf("ls-files", "-z", "--cached", "--others", "--exclude-standard", "--", ":(literal)docker", ":(literal)a/b"),
            git.asked.first(),
        )
    }

    @Test
    fun `a glob starting with a wildcard is answered from the whole root`() {
        val git = Listing("deploy/compose.yml")

        assertEquals(emptyMap(), UnmatchedDeclarations.unmatched(listOf("**/compose.yml"), git = git))
        assertEquals(".", git.asked.single().last())
    }

    @Test
    fun `a double star over no file at all is reported`() {
        assertEquals(setOf("empty/**"), UnmatchedDeclarations.unmatched(listOf("empty/**"), git = Listing()).keys)
    }

    @Test
    fun `git that cannot answer reports nothing`() {
        assertEquals(emptyMap(), UnmatchedDeclarations.unmatched(listOf("docker/compose.yml")) { null })
    }

    @Test
    fun `an untracked file counts, an ignored one does not`(@TempDir dir: File) {
        fun git(vararg arguments: String) = ProcessBuilder(listOf("git") + arguments).directory(dir)
            .redirectErrorStream(true).start().waitFor()
        git("init", "-q")
        File(dir, ".gitignore").writeText("build/\n")
        File(dir, "docker").mkdirs()
        File(dir, "docker/compose.yml").writeText("services: {}\n")
        File(dir, "build/fixtures").mkdirs()
        File(dir, "build/fixtures/data.json").writeText("{}\n")

        val unmatched = UnmatchedDeclarations.unmatched(listOf("docker/compose.yml", "build/fixtures/*.json")) {
            ChangeDetection.rawGit(dir, it)
        }

        assertEquals(setOf("build/fixtures/*.json"), unmatched.keys)
    }

    @Test
    fun `an untracked file below a build directory does not count, a tracked one there does`(@TempDir dir: File) {
        fun git(vararg arguments: String) = check(
            ProcessBuilder(listOf("git") + arguments).directory(dir).redirectErrorStream(true).start().waitFor() == 0,
        )
        git("init", "-q")
        for (path in listOf("lib/target/data.json", "lib/target/kept/data.json", "lib/targets/data.json")) {
            File(dir, path).apply { parentFile.mkdirs() }.writeText("{}\n")
        }
        git("add", "lib/target/kept/data.json")

        val unmatched = UnmatchedDeclarations.unmatched(
            listOf("lib/target/data.json", "lib/target/kept/*.json", "lib/targets/*.json", "lib/**/kept/data.json"), listOf("lib/target"),
        ) { ChangeDetection.rawGit(dir, it) }

        assertEquals(setOf("lib/target/data.json"), unmatched.keys)
    }

    @Test
    fun `a glob below a submodule names the submodule, a submodule's own path is matched`(@TempDir dir: File) {
        fun git(vararg arguments: String) = check(
            ProcessBuilder(listOf("git") + arguments).directory(dir).redirectErrorStream(true).start().waitFor() == 0,
        )
        git("init", "-q")
        File(dir, "shared/docs").mkdirs()
        File(dir, "shared/docs/a.md").writeText("a\n")
        File(dir, "shared/specs").mkdirs()
        git("add", ".")
        // The index entry a submodule is, without cloning one.
        git("update-index", "--add", "--cacheinfo", "160000,${"1".repeat(40)},shared/specs")

        val entries = UnmatchedDeclarations.entries(
            listOf(
                "shared/specs/*.yaml" to "/shared/specs/*.yaml", "shared/specs/v1/api.yaml" to "specs/v1/api.yaml",
                "shared/specs" to "/shared/specs", "shared/specs/**" to "/shared/specs/**",
                "shared/specs-old/*.yaml" to "/shared/specs-old/*.yaml", "shared/docs/*.txt" to "/shared/docs/*.txt",
            ),
        ) { ChangeDetection.rawGit(dir, it) }

        assertEquals(
            listOf(
                UnmatchedDeclarations.Entry("/shared/specs/*.yaml", "shared/specs"),
                UnmatchedDeclarations.Entry("specs/v1/api.yaml", "shared/specs"),
                UnmatchedDeclarations.Entry("/shared/specs-old/*.yaml", null),
                UnmatchedDeclarations.Entry("/shared/docs/*.txt", null),
            ),
            entries,
        )
        val remedy = "matches no file in the repository, so it protects nothing; git lists the submodule 'shared/specs' " +
            "as one path, so name that path: '/shared/specs'."
        assertEquals(
            "[yoriwake] :app:test: dependsOn entry 'specs/v1/api.yaml' $remedy",
            UnmatchedDeclarations.entryLine(":app:test", entries[1]),
        )
        val tag = UnmatchedDeclarations.Tag("specs/*.yaml", "shared/specs/*.yaml", setOf("dev.OneTest"))
        assertEquals(
            "[yoriwake] :app:test: tag 'yoriwake-depends-on:specs/*.yaml' on dev.OneTest $remedy",
            UnmatchedDeclarations.tagLine(":app:test", tag, "shared/specs"),
        )
    }

    @Test
    fun `tags are merged across record parts, counted by class`(@TempDir dir: File) {
        fun part(name: String, vararg notes: String) = File(dir, "${AgentContract.DECISIONS_FILE}.$name${AgentContract.DECISIONS_PART_SUFFIX}")
            .writeText(notes.joinToString("") { "${AgentContract.NOTE_PREFIX}${AgentContract.DEPENDS_ON_TAG_NOTE}\t$it\n" })
        part("1-1", "db/**\tdev.OneTest\tapp/db/**", "/docker/compose.yml\tdev.OneTest")
        part("2-1", "db/**\tdev.TwoTest\tapp/db/**", "db/**\tdev.OneTest\tapp/db/**")

        val tags = UnmatchedDeclarations.tags(dir, "app")

        assertEquals(
            listOf(
                UnmatchedDeclarations.Tag("/docker/compose.yml", "docker/compose.yml", setOf("dev.OneTest")),
                UnmatchedDeclarations.Tag("db/**", "app/db/**", setOf("dev.OneTest", "dev.TwoTest")),
            ),
            tags,
        )
        assertEquals(
            "[yoriwake] :app:test: tag 'yoriwake-depends-on:db/**' on dev.OneTest (2 test classes) matches no file " +
                "in the repository, so it protects nothing; check its spelling.",
            UnmatchedDeclarations.tagLine(":app:test", tags!![1], null),
        )
    }

    @Test
    fun `no record parts means no run has seen the tags`(@TempDir dir: File) {
        assertNull(UnmatchedDeclarations.tags(dir, ""))
    }

    @Test
    fun `a scoped test pattern is unmatched only when no record part matched it`(@TempDir dir: File) {
        fun part(name: String, vararg notes: String) =
            File(dir, "${AgentContract.DECISIONS_FILE}.$name${AgentContract.DECISIONS_PART_SUFFIX}")
                .writeText(notes.joinToString("") { "${AgentContract.NOTE_PREFIX}${AgentContract.DEPENDS_ON_TESTS_NOTE}\t$it\n" })
        part("a", "db/**\tdev.AlphaTest\t1", "db/**\tdev.BetaTest\t0", "db/**\tdev.Typo\t0")
        part("b", "db/**\tdev.AlphaTest\t0", "db/**\tdev.BetaTest\t1", "db/**\tdev.Typo\t0", "db/**\tshort")

        assertEquals(listOf("db/**" to "dev.Typo"), UnmatchedDeclarations.scopedPatterns(dir))
    }
}
