package io.github.zeuspizza.yoriwake.gradle.wiring

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters

/**
 * The environment a budgeted recording's test task starts its JVMs with, held in memory for its
 * [IsolatedCompanion] for the length of the build. Handed over as the task runs: a task's environment
 * read while the build is configured is fixed there with every variable of that moment, a secret and
 * yoriwake's own key among them, and the configuration cache stores it.
 */
internal abstract class IsolatedEnvironment : BuildService<BuildServiceParameters.None> {

    // By map directory: a task path repeats across the builds of a composite, which may share this.
    private val handedOver = ConcurrentHashMap<File, Map<String, Any?>>()

    fun handOver(mapDir: File, environment: Map<String, Any?>) {
        handedOver[mapDir] = environment.toMap()
    }

    /** What was handed over for [mapDir], once. */
    fun take(mapDir: File): Map<String, Any?>? = handedOver.remove(mapDir)

    companion object {

        /**
         * One per build and copy of the plugin: a build can load the plugin through several
         * classloaders, and Gradle answers a name already registered with that service, whatever
         * class it is of.
         */
        fun of(project: Project): Provider<IsolatedEnvironment> = project.gradle.sharedServices.registerIfAbsent(
            "yoriwakeIsolatedEnvironment-" + Integer.toHexString(System.identityHashCode(IsolatedEnvironment::class.java)),
            IsolatedEnvironment::class.java,
        ) {}
    }
}
