package io.github.zeuspizza.yoriwake.maven

import java.io.File

/**
 * The demo project and helpers the Maven selection tests share, so those tests can live in more
 * than one class and CI can run them on different shards.
 */
abstract class SelectionFunctionalFixture {

    protected val maven = FunctionalMaven.MATRIX[1]

    protected fun File.edit(transform: (String) -> String) = writeText(transform(readText()))

    protected fun git(project: File, vararg arguments: String): String {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
        return output.trim()
    }

    /** The demo, committed as a Maven project is, with its build output ignored. */
    protected fun committed(dir: File): File = FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
        File(project, ".gitignore").writeText("target/\n")
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "demo")
    }

    /** The demo, committed and captured, so a selecting run has a dated map to select from. */
    protected fun captured(dir: File): File = committed(dir).also { project ->
        FunctionalMaven.run(maven, project, "verify").succeeded()
    }

    /** The selecting line of [module]'s Surefire execution, up to its end. */
    protected fun selectingLine(output: String, module: String): String =
        output.substringAfter("[yoriwake] $module surefire:test (default-test) selecting against ", "").substringBefore("\n")

    /** Puts [xml] into [module]'s POM, after its artifactId. */
    protected fun intoPom(project: File, module: String, xml: String) = File(project, "$module/pom.xml").edit {
        it.replace("<artifactId>$module</artifactId>", "<artifactId>$module</artifactId>\n  $xml")
    }

    protected fun editGreeter(project: File) {
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        git(project, "commit", "-q", "-am", "an edit")
    }
}
