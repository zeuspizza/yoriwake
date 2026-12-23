package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.capture.ExtendedStamp
import io.github.zeuspizza.yoriwake.gradle.capture.NamedText
import io.github.zeuspizza.yoriwake.gradle.capture.SelectionRecord
import io.github.zeuspizza.yoriwake.gradle.capture.ValueDigests
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.TrackedText
import java.io.File

/**
 * A selection record's stamp on Maven: what decides what an execution's tests exercised, read where
 * the execution starts, so a selecting run and its complement read the same fields at the same point.
 *
 * The execution's map id stands for Gradle's task path, the reactor root relative to the git top for
 * its build root, and the module's coordinates for its project path. The configuration digest covers
 * what Surefire hands its tests: their system properties, the host's own argLine (without yoriwake's
 * agent and the run-kind properties) and the include, exclude and group filters.
 */
internal object MavenStamp {

    fun observe(
        /** The invocation's git, run at [root]. */
        git: ChangeDetection.Runner,
        root: File,
        task: String,
        buildPath: String,
        classpath: List<File>,
        localRepository: File,
        /** The read-only repositories Maven resolves from after [localRepository]; see [tails]. */
        tails: List<File>,
        systemProperties: Map<String, String>,
        hostArguments: List<String>,
        filters: List<String>,
        /** The execution's one reading of which copies of tracked text files git wrote with `\r\n`. */
        text: TrackedText,
        /** See [SelectionRecord.Reading]. */
        readByPath: ((recorded: String?) -> String)? = null,
        /** Which values the record may not hold a guessable digest of, and what each was made from. */
        protection: ValueDigests.Protection = ValueDigests.Protection.NONE,
        origins: NamedText.Origins = NamedText.Origins.None,
        /** What `complementStampStrict` adds; null where it is off. */
        extended: ExtendedStamp.Source? = null,
    ): SelectionRecord.Reading {
        val top = git.run(listOf("rev-parse", "--show-toplevel"))?.firstOrNull()
        val buildRoot = top?.let { runCatching { root.canonicalFile.relativeTo(File(it).canonicalFile).invariantSeparatorsPath }.getOrNull() }
        return SelectionRecord.Reading(
            commit = ChangeDetection.head(git),
            clean = ChangeDetection.status(git) { Recording.isBuildState(it) }?.isEmpty() == true,
            task = task,
            // Unknown reads as a root no build has, so it never matches.
            buildRoot = buildRoot ?: "?${root.absolutePath}",
            buildPath = buildPath,
            configuration = SelectionRecord.configurationDigest(
                systemProperties,
                hostArguments.filter { !it.startsWith("-Dyoriwake.") },
                filters.sorted(),
                null,
                protection,
                origins,
            ),
            readByPath = readByPath,
            extended = extended,
        ) {
            // A jar resolved from a tail is named as its copy in the local repository would be: the
            // same repository at another location digests alike. Its content is still digested.
            SelectionRecord.classpathDigest(classpath, root, localRepository, text, readOnlyHomes = tails.associateWith { "" })
        }
    }

    /** The read-only tail repositories (`maven.repo.local.tail`, Maven 3.9+) a comma-separated [value] names. */
    fun tails(value: String?): List<File> =
        value.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty).map { File(it).absoluteFile.normalize() }
}
