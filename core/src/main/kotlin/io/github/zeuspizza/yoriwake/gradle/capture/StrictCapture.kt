package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog

/**
 * The strict settings that only decide what a test JVM records. A recording under one says so in the
 * map's environment, and only a map that says so is selected from under it: one recorded without the
 * setting may lack what it would have recorded. A run without the setting uses either map.
 */
internal object StrictCapture {

    private val SETTINGS = listOf<SettingsCatalog.Entry<Boolean>>(
        SettingsCatalog.attributeReadsStrict,
        SettingsCatalog.jdkInternalsStrict,
    )

    /** The settings [values] turns on, by name. */
    fun names(values: SettingValues): List<String> = SETTINGS.filter { values[it] }.map { it.name }

    /** The settings on for a test JVM started with these system [properties], by name. */
    fun names(properties: Map<String, Any?>): List<String> = SETTINGS.filter { properties[it.agentProperty]?.toString() == "true" }.map { it.name }

    /** What a map recorded with the settings [names] on says of each. */
    fun components(names: List<String>): Map<String, String> = names.associate { EnvironmentFingerprint.STRICT + it to EnvironmentFingerprint.NOTHING_FOUND }
}
