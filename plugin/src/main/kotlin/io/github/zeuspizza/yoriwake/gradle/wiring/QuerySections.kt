package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.report.QueryHtml
import io.github.zeuspizza.yoriwake.gradle.report.QueryReport
import io.github.zeuspizza.yoriwake.gradle.report.RelatedRender
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import org.gradle.api.Project
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters

/**
 * What each test task's query leaves for its project's page or list. A service rather than a file: it ends
 * with its build, so nothing can show what an earlier build, or another one running now, answered.
 */
internal abstract class QuerySections : BuildService<BuildServiceParameters.None>, AutoCloseable {

    private val sections = ConcurrentHashMap<String, QueryHtml.Section>()

    fun leave(section: QueryHtml.Section) {
        sections[section.task] = section
    }

    /** What this build answered for [task], or that it did not. */
    fun of(task: String): QueryHtml.Section = sections[task] ?: QueryHtml.Section.notAnswered(task)

    private val answers = ConcurrentHashMap<String, Pair<QueryReport.Answer, String?>>()

    private val listings = ConcurrentLinkedQueue<Listing>()

    /** What a project's list leaves to the end of the build, where it is said once for all projects. */
    class Listing(
        /** The test tasks that may run a test, as the command names them. */
        val toRun: Collection<String>,
        /** What is said beside the lists, which every project may know. */
        val notes: Collection<String>,
        val command: (Collection<String>) -> String,
    )

    /** Keeps a test task's [answer], and what narrows its run beside the build's own definition of it. */
    fun leave(answer: QueryReport.Answer, filter: String?) {
        answers[answer.task] = answer to filter
    }

    /** What this build answered for [task] and what filters it, or null. */
    fun answerOf(task: String): Pair<QueryReport.Answer, String?>? = answers[task]

    fun leave(listing: Listing) {
        listings += listing
    }

    /** Names the one command once every project has listed its tests: a command for each would be a build for each. */
    override fun close() {
        // The base and the switches are the build's, so any project's command is every project's.
        val any = listings.firstOrNull() ?: return
        val log = Logging.getLogger(QuerySections::class.java)
        listings.flatMap { it.notes }.toSortedSet().forEach(log::quiet)
        val toRun = listings.flatMap { it.toRun }.toSortedSet()
        log.quiet(if (toRun.isEmpty()) "[yoriwake] ${RelatedRender.NOTHING}" else RelatedRender.RUN + any.command(toRun))
    }

    companion object {

        /** One per build, copy of the plugin and [asker], as two of them may ask in one build. See [AdvisedOnce.of]. */
        fun of(project: Project, asker: String): Provider<QuerySections> = project.gradle.sharedServices.registerIfAbsent(
            "${asker}Sections-" + Integer.toHexString(System.identityHashCode(QuerySections::class.java)),
            QuerySections::class.java,
        ) {}
    }
}
