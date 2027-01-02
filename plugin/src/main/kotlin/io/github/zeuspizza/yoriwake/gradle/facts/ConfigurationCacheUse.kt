package io.github.zeuspizza.yoriwake.gradle.facts

import org.gradle.api.Project
import org.gradle.api.configuration.BuildFeatures
import javax.inject.Inject

/** Whether the build runs without the configuration cache, so that no value read while it is configured is stored. Isolated Projects turns it on too. */
internal fun keepsNoEntry(project: Project): Boolean = project.objects.newInstance(Features::class.java).features.let { features ->
    listOf(features.configurationCache, features.isolatedProjects).none { it.requested.getOrElse(false) }
}

/** What Gradle injects only into an object it creates. */
internal abstract class Features @Inject constructor(val features: BuildFeatures)
