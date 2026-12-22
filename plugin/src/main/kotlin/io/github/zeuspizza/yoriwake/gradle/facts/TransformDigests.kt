package io.github.zeuspizza.yoriwake.gradle.facts

import io.github.zeuspizza.yoriwake.gradle.change.DigestMemo
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.tasks.testing.Test

/**
 * The digests of transformed jars this build has read, shared by the actions of its `Test` tasks.
 *
 * Apart from [BuildMemo], since a task declares its use of this one and Gradle may end a service
 * once the last task that declares it has run.
 */
internal abstract class TransformDigests : BuildService<BuildServiceParameters.None> {
    val memo = DigestMemo()

    companion object {
        /** For [test]'s actions; null when a copy of the plugin in another class loader registered it, and each table then reads for itself. */
        fun usedBy(test: Test, project: Project): Provider<TransformDigests>? = runCatching {
            project.gradle.sharedServices.registerIfAbsent(NAME, TransformDigests::class.java) {}
                // Asked of the class object: the declared type makes the compiler take an `is` for a null check.
                .takeIf { TransformDigests::class.java.isInstance(anyOf(it)) }
                // Declared, as Gradle deprecates an undeclared use where a build previews its stable configuration cache.
                ?.also(test::usesService)
        }.getOrNull()

        private fun anyOf(provider: Provider<*>): Any? = provider.orNull

        private const val NAME = "yoriwakeTransformDigests"
    }
}

/** The running build's digests, or null where none are kept. */
internal fun Provider<TransformDigests>?.memo(): DigestMemo? = this?.let { runCatching { it.orNull }.getOrNull() }?.memo
