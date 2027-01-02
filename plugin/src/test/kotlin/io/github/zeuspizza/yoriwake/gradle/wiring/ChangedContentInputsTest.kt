package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathFacts
import org.gradle.api.tasks.testing.Test as TestTask
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals

/** Which changed paths a test task counts by content, whose next edit then runs it again. */
class ChangedContentInputsTest {

    @TempDir
    lateinit var dir: File

    /** Whether the tests of `:libs:beta`, at `libs/beta` for git and at [spelled] for the build, count [path] so. */
    private fun counts(path: String, spelled: String, vararg others: Pair<String, String>): Boolean {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val test = project.tasks.register("contentTest", TestTask::class.java).get()
        val facts = ClasspathFacts(
            rootDir = project.rootDir, moduleDirs = mapOf("libs" to ":libs", spelled to ":libs:beta", *others), buildDirs = emptyMap(),
            declared = project.provider { emptySet() }, compileTime = project.files(), ownPath = ":libs:beta", testOutputs = project.files(), classpath = project.files(),
        )
        val inputs = mutableSetOf<String>()
        changedContentInputs(
            project, test, listOf(path), emptyList(), null, emptyList(), emptyList(), everyPath = false, projectDir = spelled,
            ideStateStrict = false, mapDir = File(dir, "map"), bases = emptyList(), facts = facts, buildMemo = null,
        ) { name, _ -> inputs += name }
        return "yoriwake.changedContent" in inputs
    }

    @Test
    fun `a class source of the project's own counts when the build spells its directory in another letter case`() {
        val own = "libs/beta/src/main/java/dev/A.java"
        assertEquals(true, counts(own, "libs/beta"))
        assertEquals(true, counts(own, "Libs/Beta"))
        assertEquals(false, counts("libs/src/main/java/dev/A.java", "Libs/Beta"), "another module's")
    }

    /** Where case is told apart, `other` beside a module `Other` is no module's. */
    @Test
    fun `a class source of no module by the build's own spelling counts`() {
        val path = "other/src/main/java/dev/A.java"
        assertEquals(true, counts(path, "libs/beta", "Other" to ":other"))
        assertEquals(false, counts(path, "libs/beta", "other" to ":other"))
    }
}
