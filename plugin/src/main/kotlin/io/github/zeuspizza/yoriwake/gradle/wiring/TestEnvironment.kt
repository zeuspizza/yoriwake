package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters

/**
 * The environment a recording's test JVMs start with, held in memory until its decode knows which of
 * its variables the tests read, under `environmentReadsStrict`. Nothing of the others is ever written:
 * a file of their digests beside the map's salt, or a task field the configuration cache stores, would
 * hold every secret of the build.
 */
internal abstract class TestEnvironment : BuildService<BuildServiceParameters.None> {

    // By map directory: a task path repeats across the builds of a composite, which may share this.
    private val handedOver = ConcurrentHashMap<File, EnvironmentFingerprint.Handed>()

    fun handOver(mapDir: File, handed: EnvironmentFingerprint.Handed) {
        handedOver[mapDir] = handed
    }

    /** Adds to what was handed over for [mapDir] the [view] once the build's own `doFirst` actions have run. */
    fun afterActions(mapDir: File, view: EnvironmentFingerprint.View) {
        handedOver.computeIfPresent(mapDir) { _, handed -> EnvironmentFingerprint.Handed(handed.view, handed.rules, view) }
    }

    /** What was handed over for [mapDir], once. */
    fun take(mapDir: File): EnvironmentFingerprint.Handed? = handedOver.remove(mapDir)

    companion object {

        /** One per build and copy of the plugin, as [IsolatedEnvironment.of]. */
        fun of(project: Project): Provider<TestEnvironment> = project.gradle.sharedServices.registerIfAbsent(
            "yoriwakeTestEnvironment-" + Integer.toHexString(System.identityHashCode(TestEnvironment::class.java)),
            TestEnvironment::class.java,
        ) {}
    }
}
