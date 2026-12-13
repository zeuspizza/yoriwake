package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog

/**
 * Which judged settings the replay on Maven can find a reactor already turns on, apart from
 * [ReplayMojo]'s readers so a unit test reaches it without Maven's classes.
 */
internal object ReplayAlreadyOn {
    /** The settings [ReplayMojo.catalogLines] has a reader for. */
    val READ: Set<SettingsCatalog.Entry<*>> =
        setOf(SettingsCatalog.isolatedCapture, SettingsCatalog.narrowDependencies, SettingsCatalog.narrowLineOnlyChanges)

    /**
     * The judged settings Maven reads that are never reported already on: the mode is a choice of
     * each invocation, and a budget records shared on Maven.
     */
    val NOT_READ: Set<SettingsCatalog.Entry<*>> = setOf(SettingsCatalog.mode, SettingsCatalog.isolatedCaptureBudget)
}
