package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import java.io.File

/**
 * What each test task of one run answers, in a directory whoever started the run names and no other
 * run knows: what lies there is of that run, with no older answer among it. The bundled jar's done
 * check starts its run so.
 */
internal object RunAnswers {

    /** The directory, as a property of the build. Read as the run ends, and by nothing that decides what runs. */
    const val PROPERTY = "yoriwake.internal.runAnswers"

    /** Beside [PROPERTY] on Gradle, and the same on every check: read as the build is configured, it lets a configuration be reused. */
    const val CHECKING = "yoriwake.internal.doneCheck"

    /** The tasks Gradle skipped, a line each: the path in the build tree, a tab, and its word for why. */
    const val SKIPPED_FILE = "skipped.tsv"

    fun skipped(dir: File, taskPath: String, why: String) {
        dir.mkdirs()
        File(dir, SKIPPED_FILE).appendText("$taskPath\t$why\n")
    }

    /** Why a task has no run to tell of. */
    enum class Why(val token: String) {
        NO_TEST_CLASSES("no-test-classes"),

        /** The build itself switches it off. */
        SKIPPED("skipped"),

        /** A property of this one run switched it off. */
        SWITCHED_OFF("switched-off"),

        /** Its tests ran, and yoriwake had no part in it. */
        DECLINED("declined"),

        /** So, and under what narrowed this one run. */
        FILTERED("filtered"),
    }

    /** Copies [lastRun], the task's `last-run.json`, to [name]`.json` in [dir]. */
    fun ran(dir: File, name: String, lastRun: File) = write(dir, name, lastRun.readText())

    /** [by] is the decline's token, or the filter or switch as it was given; [failuresIgnored] whether a failing test leaves the build green. */
    fun notRun(dir: File, name: String, task: String, why: Why, by: String? = null, failuresIgnored: Boolean = false) = write(
        dir, name,
        "{ \"version\": 1, \"task\": ${Json.string(task)}, \"ran\": false, \"why\": ${Json.string(why.token)}, \"by\": ${Json.string(by)}, \"failuresIgnored\": $failuresIgnored }\n",
    )

    private fun write(dir: File, name: String, json: String) {
        dir.mkdirs()
        writeAtomically(File(dir, "$name.json"), json)
    }
}
