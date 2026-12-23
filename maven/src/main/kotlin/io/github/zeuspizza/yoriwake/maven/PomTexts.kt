package io.github.zeuspizza.yoriwake.maven

import org.apache.maven.model.io.xpp3.MavenXpp3Writer
import org.apache.maven.project.MavenProject
import java.io.StringWriter
import java.util.concurrent.ConcurrentHashMap

/**
 * Each module's POM and its parents' as written, before Maven replaced their expressions: the
 * effective model no longer says which property a value came from. Read once per module, those of
 * [projects] at once: a plugin such as flatten hands Maven another file for a module it has built.
 */
internal class PomTexts(projects: Collection<MavenProject> = emptyList()) {

    private val texts = ConcurrentHashMap<String, List<String>>()

    /** Each POM's own text: the modules share their parents. */
    private val each = ConcurrentHashMap<String, String>()

    init {
        projects.forEach(::of)
    }

    fun of(project: MavenProject): List<String> = texts.computeIfAbsent(project.id) {
        generateSequence(project) { it.parent }.map { pom -> each.computeIfAbsent(pom.id) { textOf(pom) } }.toList()
    }

    /**
     * A parent from a repository may have no file here, and a POM may be written in another language
     * than XML; Maven keeps the model of either. Empty when neither can be read.
     */
    private fun textOf(pom: MavenProject): String =
        runCatching { pom.file?.takeIf { it.isFile }?.readBytes()?.let(::xmlText) }.getOrNull()?.takeIf { parsedPom(it) != null }
            ?: runCatching { StringWriter().also { MavenXpp3Writer().write(it, pom.originalModel) }.toString() }.getOrDefault("")
}
