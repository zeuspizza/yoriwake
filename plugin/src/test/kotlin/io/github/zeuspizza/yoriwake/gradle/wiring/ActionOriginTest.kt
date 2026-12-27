package io.github.zeuspizza.yoriwake.gradle.wiring

import org.gradle.api.Action
import org.gradle.api.Task
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.gradle.api.tasks.testing.Test as TestTask

class ActionOriginTest {

    private class Written : Action<Task> {
        override fun execute(task: Task) = Unit
    }

    private val here = ActionOriginTest::class.java.name

    private fun testTask(dir: File, jacoco: Boolean = false): TestTask {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        project.pluginManager.apply("java")
        if (jacoco) project.pluginManager.apply("jacoco")
        return project.tasks.getByName("test") as TestTask
    }

    private fun named(test: TestTask, jacocoOn: Boolean = false, listeners: Boolean = false) =
        untrustedActionNamed(test, jacocoOn, test.project.rootDir, listeners)

    @Test
    fun `a listener counts only where asked for, and behind an action`(@TempDir dir: File) {
        val test = testTask(dir).apply { beforeSuite(object : groovy.lang.Closure<Any?>(this) {}) }
        assertNull(named(test))
        assertEquals("listener beforeSuite {}", named(test, listeners = true))
        assertEquals("Execute doFirst {} action, from class $here\$Written", named(test.apply { doFirst(Written()) }, listeners = true))
    }

    @Test
    fun `an unnamed action is given with the class that holds its code`(@TempDir dir: File) {
        assertNull(named(testTask(dir)))
        assertEquals(
            "Execute doFirst {} action, from class $here\$Written",
            named(testTask(dir).apply { doFirst(Written()) }),
        )
        assertEquals(
            "Execute doLast {} action, from class $here\$Written",
            named(testTask(dir).apply { doLast(Written()) }),
        )
        assertEquals(
            "Execute doFirst {} action, from class $here",
            named(testTask(dir).apply { doFirst { println("x") } }),
        )
    }

    @Test
    fun `an action with a name of its own keeps it alone`(@TempDir dir: File) {
        assertEquals("Execute prepare", named(testTask(dir).apply { doFirst("prepare", Written()) }))
    }

    // `doFirst` puts an action before those already there, so the build's is met first and takes the
    // place counted for JaCoCo's, whose own is then the one too many.
    @Test
    fun `with JaCoCo on, the build's unnamed action is named and not JaCoCo's`(@TempDir dir: File) {
        assertNull(named(testTask(dir, jacoco = true), jacocoOn = true))
        assertEquals(
            "Execute doFirst {} action, from class $here\$Written",
            named(testTask(dir, jacoco = true).apply { doFirst(Written()) }, jacocoOn = true),
        )
    }

    @Test
    fun `a generated class is named by the class a person wrote`() {
        assertEquals("Build_gradle", ActionOrigin.classBehind("Build_gradle\$3\$1"))
        assertEquals("com.acme.FooPlugin", ActionOrigin.classBehind("com.acme.FooPlugin\$\$Lambda/0x0000000801234567"))
        assertEquals("com.acme.FooPlugin", ActionOrigin.classBehind("com.acme.FooPlugin\$\$Lambda\$14/0x1f"))
        assertEquals("com.acme.FooPlugin", ActionOrigin.classBehind("com.acme.FooPlugin\$apply\$1\$2"))
        assertEquals("build_4x7", ActionOrigin.classBehind("build_4x7\$_run_closure1\$_closure2"))
        assertEquals("com.acme.FooPlugin\$Clean", ActionOrigin.classBehind("com.acme.FooPlugin\$Clean_Decorated"))
    }

    // A URL can hold a user or a token, and a place outside the build is this machine's.
    @Test
    fun `a script is named by its path in the build, and by its file's name elsewhere`(@TempDir dir: File) {
        val root = File(dir, "root")
        fun shown(display: String) = ActionOrigin.withoutPlace(display, root)

        assertEquals("build file 'app/build.gradle'", shown("build file '${File(root, "app/build.gradle")}'"))
        assertEquals("build file 'app/build.gradle'", shown("build file 'app/build.gradle'"))
        assertEquals("initialization script 'ci.gradle'", shown("initialization script '${File(dir, "home/ci.gradle")}'"))
        assertEquals("script 'conventions.gradle'", shown("script 'https://user:pass@example.com/x/conventions.gradle?token=abc#1'"))
        assertEquals("script 'a URL'", shown("script 'https://user:pass@example.com?script=x'"))
        assertEquals("script 'a URL'", shown("script 'https://example.com/scripts/0a1b2c'"))
        assertEquals("script 'a URL'", shown("script 'https://example.com/scripts/'"))
        assertEquals("script 'x.gradle'", shown("script 'https://example.com/x.gradle;token=abc'"))
        assertEquals("script 'ci.gradle'", shown("script '../.gradle/init.d/ci.gradle'"))
        assertEquals("plugin 'com.acme.foo'", shown("plugin 'com.acme.foo'"))
    }
}
