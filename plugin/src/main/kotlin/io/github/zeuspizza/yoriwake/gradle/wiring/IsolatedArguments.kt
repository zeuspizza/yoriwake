package io.github.zeuspizza.yoriwake.gradle.wiring

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters

/**
 * The JVM arguments a budgeted recording's test task hands to its [IsolatedCompanion], held for the
 * length of the build. In memory only: they can carry a password, and a build killed before the
 * companion ran would leave a file of them behind. A service, because the two tasks share no object
 * once the configuration cache has stored them.
 */
internal abstract class IsolatedArguments : BuildService<BuildServiceParameters.None> {

    // By map directory: a task path repeats across the builds of a composite, which may share this.
    private val handedOver = ConcurrentHashMap<File, List<String>>()

    fun handOver(mapDir: File, arguments: List<String>) {
        handedOver[mapDir] = arguments
    }

    fun has(mapDir: File): Boolean = handedOver.containsKey(mapDir)

    /** What was handed over for [mapDir], once. */
    fun take(mapDir: File): List<String>? = handedOver.remove(mapDir)

    companion object {

        /**
         * One per build and copy of the plugin: a build can load the plugin through several
         * classloaders, and Gradle answers a name already registered with that service, whatever
         * class it is of.
         */
        fun of(project: Project): Provider<IsolatedArguments> = project.gradle.sharedServices.registerIfAbsent(
            "yoriwakeIsolatedArguments-" + Integer.toHexString(System.identityHashCode(IsolatedArguments::class.java)),
            IsolatedArguments::class.java,
        ) {}
    }
}
