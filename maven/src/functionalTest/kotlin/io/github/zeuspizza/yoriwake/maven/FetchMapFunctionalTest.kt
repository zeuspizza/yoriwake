package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `mvn package -DskipTests yoriwake:fetch-map` in a new git worktree, over a reactor whose modules need each other's classes. */
class FetchMapFunctionalTest : SelectionFunctionalFixture() {

    /** What says a build runs on a CI machine, where nothing is copied, taken away. */
    private val local = listOf(
        "CI", "GITHUB_ACTIONS", "GITLAB_CI", "JENKINS_URL", "TEAMCITY_VERSION", "BUILDKITE", "CIRCLECI", "TF_BUILD", "BITBUCKET_BUILD_NUMBER",
    ).associateWith { "" }

    private fun run(at: File, vararg arguments: String) = FunctionalMaven.run(maven, at, *arguments, environment = local).succeeded().output

    private fun fetch(at: File, vararg arguments: String) = run(at, "package", "-DskipTests", "yoriwake:fetch-map", *arguments)

    private fun recorded(dir: File): File = committed(dir.canonicalFile).also { run(it, "verify") }

    private fun worktree(main: File, name: String): File = File(main.parentFile, name).also {
        // Git for Windows converts by default: the worktree would then hold other line endings than the files written here.
        git(main, "config", "core.autocrlf", "false")
        git(main, "worktree", "add", "-q", "-b", name, it.path)
    }

    private fun maps(at: File) = File(at, ".yoriwake/yoriwake").listFiles().orEmpty().filter(File::isDirectory).filter { File(it, "map-digest").isFile }

    @Test
    fun `a new worktree's first selecting run selects from the copies`(@TempDir dir: File) {
        val main = recorded(dir)
        val here = worktree(main, "y")

        val fetched = fetch(here)
        assertContains(fetched, "[yoriwake] lib surefire:test (default-test): fetch-copied")
        assertContains(fetched, "[yoriwake] app surefire:test (default-test): fetch-copied")

        editGreeter(here)
        val selected = run(here, "verify", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
        assertContains(selectingLine(selected, "lib"), "1 changed classes")
        assertContains(selected, "narrowing")
        assertContains(selected, "skipped=")
        assertFalse("running everything" in selected, selected)
    }

    @Test
    fun `a goal asked beside the tests, with no classes or of a map being written installs nothing`(@TempDir dir: File) {
        val main = recorded(dir)
        val here = worktree(main, "y")
        assertContains(run(here, "test", "yoriwake:fetch-map", "-pl", "lib"), "fetch-tests-in-build")

        val uncompiled = run(worktree(main, "x"), "compile", "yoriwake:fetch-map", "-pl", "lib")
        assertContains(uncompiled, "the tests are not compiled here")

        val other = worktree(main, "z")
        // The first of the two recorded beside its goal.
        (maps(main) + maps(here)).forEach { File(it, "schema-version").delete() }
        assertContains(fetch(other, "-pl", "lib"), "fetch-worktree-writing")
        assertTrue(maps(other).isEmpty())
    }

    @Test
    fun `a local file only the sibling has runs every test, and a file git was told to overlook keeps the map away`(@TempDir dir: File) {
        val main = committed(dir.canonicalFile)
        File(main, ".gitignore").appendText("local.properties\n")
        git(main, "commit", "-q", "-am", "an ignored file")
        File(main, "local.properties").writeText("a=b")
        run(main, "verify", "-pl", "lib")
        val here = worktree(main, "y")
        assertContains(fetch(here, "-pl", "lib"), "1 local file(s) are not what the map's worktree held: local.properties")
        editGreeter(here)
        assertContains(run(here, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1"), "full-run=")

        val other = worktree(main, "z")
        git(other, "update-index", "--skip-worktree", "lib/pom.xml")
        val refused = fetch(other, "-pl", "lib")
        assertContains(refused, "fetch-checkout-differs")
        assertContains(refused, "lib/pom.xml is marked skip-worktree")
        assertTrue(maps(other).isEmpty())
    }

    @Test
    fun `another zone gets no copy, and a run without a map names the goal`(@TempDir dir: File) {
        val main = recorded(dir)
        val here = worktree(main, "y")
        val zone = FunctionalMaven.run(
            maven, here, "package", "-DskipTests", "yoriwake:fetch-map", "-pl", "lib", environment = local + ("TZ" to "Asia/Tokyo"),
        ).succeeded().output
        assertContains(zone, "fetch-environment-differs")
        assertTrue(maps(here).isEmpty())
        val other = worktree(main, "z")
        val first = run(other, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD")
        assertContains(first, "`mvn package -DskipTests yoriwake:fetch-map` before the first test run copies it")
    }
}
