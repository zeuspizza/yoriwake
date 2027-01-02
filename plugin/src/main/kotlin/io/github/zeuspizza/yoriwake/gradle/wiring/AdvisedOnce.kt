package io.github.zeuspizza.yoriwake.gradle.wiring

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters

/**
 * Lets one task of a build print the advice on tests that share a JVM, and one name each changed source
 * that was not compiled. A service, because tasks share no object once the configuration cache has stored
 * them, and each build starts anew.
 */
internal abstract class AdvisedOnce : BuildService<BuildServiceParameters.None> {

    private val advised = AtomicBoolean(false)

    /** True for the first task to ask in this build. */
    fun first(): Boolean = advised.compareAndSet(false, true)

    private val named = ConcurrentHashMap.newKeySet<String>()

    /** True for the first task to name [source] in this build. */
    fun firstToName(source: String): Boolean = named.add(source)

    companion object {

        /** One per build and copy of the plugin, as [IsolatedArguments.of]: each build of a composite has its own. */
        fun of(project: Project): Provider<AdvisedOnce> = project.gradle.sharedServices.registerIfAbsent(
            "yoriwakeAdvisedOnce-" + Integer.toHexString(System.identityHashCode(AdvisedOnce::class.java)),
            AdvisedOnce::class.java,
        ) {}
    }
}
