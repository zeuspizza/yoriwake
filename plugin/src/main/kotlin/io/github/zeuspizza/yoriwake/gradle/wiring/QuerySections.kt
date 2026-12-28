package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.report.QueryHtml
import java.util.concurrent.ConcurrentHashMap
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters

/**
 * What each test task's query leaves for its project's page. A service rather than a file: it ends with
 * its build, so no page can show what an earlier build, or another one running now, answered.
 */
internal abstract class QuerySections : BuildService<BuildServiceParameters.None> {

    private val sections = ConcurrentHashMap<String, QueryHtml.Section>()

    fun leave(section: QueryHtml.Section) {
        sections[section.task] = section
    }

    /** What this build answered for [task], or that it did not. */
    fun of(task: String): QueryHtml.Section = sections[task] ?: QueryHtml.Section.notAnswered(task)

    companion object {

        /** One per build and copy of the plugin, as [AdvisedOnce.of]. */
        fun of(project: Project): Provider<QuerySections> = project.gradle.sharedServices.registerIfAbsent(
            "yoriwakeQuerySections-" + Integer.toHexString(System.identityHashCode(QuerySections::class.java)),
            QuerySections::class.java,
        ) {}
    }
}
