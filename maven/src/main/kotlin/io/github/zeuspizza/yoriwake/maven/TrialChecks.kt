package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import java.io.File

/** The trial goal's checks before any build, which need nothing of Maven. */
internal object TrialChecks {

    private val TOKEN = ScopeOutcome.NotApplied.Kind.MAVEN_VERSION.token

    /**
     * Why the trial's build would wire nothing on Maven [version], in the lifecycle's words: below
     * the floor, or [preReleaseRefused]. Null when it would wire.
     */
    fun refusal(version: String, preReleaseRefused: Boolean): String? = when {
        belowFloor(version) -> "$TOKEN: Maven $version is older than ${YoriwakeLifecycle.MAVEN_FLOOR}; yoriwake would do nothing in the trial's build"
        preReleaseRefused -> "$TOKEN: Maven $version is not a release; yoriwake would do nothing in the trial's build"
        else -> null
    }

    private fun belowFloor(version: String): Boolean {
        fun parts(v: String): List<Int>? = v.split('.', '-').take(3).map { it.toIntOrNull() ?: return null }
        val have = parts(version) ?: return false
        val floor = parts(YoriwakeLifecycle.MAVEN_FLOOR) ?: return false
        for (i in 0 until 3) {
            val a = have.getOrElse(i) { 0 }
            val b = floor.getOrElse(i) { 0 }
            if (a != b) return a < b
        }
        return false
    }

    /** Whether [file] lies under [dir]. */
    fun inside(file: File, dir: File): Boolean = file.toPath().startsWith(dir.toPath())
}
