package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertFalse

/** What an earlier build left in a clone that is used again, and hides a change from git, leaves no test out. */
class ReusedCloneFunctionalTest : SelectionFunctionalFixture() {

    @Test
    fun `an edit a replaced commit hides and one git was told to overlook run their tests, and no other`(@TempDir dir: File) {
        val project = committed(dir)
        val notes = File(project, "notes.txt").apply { writeText("one\n") }
        git(project, "add", "notes.txt")
        git(project, "commit", "-q", "-m", "notes")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        val recorded = git(project, "rev-parse", "HEAD")
        // The commit the map was recorded at, shown as the next one, whose edit then is none.
        editGreeter(project)
        git(project, "replace", recorded, "HEAD")
        val mod = "modp/src/main/java/dev/demo/modp/Mod.java"
        git(project, "update-index", "--skip-worktree", mod)
        File(project, mod).edit { it.replaceFirst("{", "{ static int added() { return 1; }") }

        val output = FunctionalMaven.run(maven, project, "verify", "-Dyoriwake.select").succeeded().output

        assertContains(output, "Running dev.demo.lib.GreeterTest")
        assertContains(output, "Running dev.demo.app.AppTest")
        assertContains(output, "Running dev.demo.modp.ModTest")
        assertFalse("Running dev.demo.lib.CounterTest" in output, output)

        // A file no class or classpath tells of runs every test.
        git(project, "update-index", "--assume-unchanged", "notes.txt")
        notes.writeText("two\n")
        val all = FunctionalMaven.run(maven, project, "verify", "-Dyoriwake.select").succeeded().output
        assertContains(all, "notes.txt")
        assertContains(all, "Running dev.demo.lib.CounterTest")
    }
}
