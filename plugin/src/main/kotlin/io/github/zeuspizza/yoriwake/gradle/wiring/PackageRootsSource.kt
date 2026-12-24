package io.github.zeuspizza.yoriwake.gradle.wiring

import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * [JacocoScoping.deriveRoots] at configuration time. A value source, so the configuration cache keys
 * on the packages the sources declare and not on the files that declare them: it is asked again on
 * every reusing build, and only an edit that adds or removes a package configures the build again.
 */
internal abstract class PackageRootsSource : ValueSource<String, PackageRootsSource.Parameters> {

    interface Parameters : ValueSourceParameters {
        val sourceDirs: ListProperty<String>
        /** Those of [sourceDirs] whose packages the compiled classes also tell. */
        val compiled: ListProperty<String>
        val buildDirs: ListProperty<String>
    }

    override fun obtain(): String {
        val sourceDirs = parameters.sourceDirs.get()
        var opened = 0
        val roots = JacocoScoping.deriveRoots(
            sourceDirs.map(::File), parameters.compiled.get().mapTo(mutableSetOf(), ::File), parameters.buildDirs.get().map(::File),
        ) { opened += it }
        lastOpened[sourceDirs] = opened
        return encode(roots)
    }

    companion object {
        /**
         * How many files the last reading of each list of directories opened. Beside the value, not in
         * it: a new source file would otherwise cost the entry.
         */
        private val lastOpened = ConcurrentHashMap<List<String>, Int>()

        /** The count for [sourceDirs], given once. */
        fun takeOpened(sourceDirs: List<String>): Int = lastOpened.remove(sourceDirs) ?: 0

        /** One line per root, each ended, so no root and the default package read apart. */
        fun encode(roots: Set<String>): String = roots.sorted().joinToString("") { "$it\n" }

        fun decode(value: String): Set<String> = value.split('\n').dropLast(1).toSet()
    }
}
