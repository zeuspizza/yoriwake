package io.github.zeuspizza.yoriwake.gradle

/**
 * The property names the shared logic names in what it tells the user; each front end reads them
 * and spells them as its host does (`-P` on Gradle, `-D` on Maven).
 */
internal object SettingNames {
    const val SELECT = "yoriwake.select"
    const val OBSERVE = "yoriwake.observe"
    const val COMPLEMENT = "yoriwake.complement"
    const val FULL_RUN = "yoriwake.fullRun"
    const val BASE = "yoriwake.base"
    const val MODE = "yoriwake.mode"
    const val TRUSTED_MAPS = "yoriwake.trustedMaps"
    const val ISOLATED_CAPTURE = "yoriwake.isolatedCapture"
    const val ISOLATED_CAPTURE_FORKS = "yoriwake.isolatedCaptureForks"
    const val ISOLATED_CAPTURE_BUDGET = "yoriwake.isolatedCaptureBudget"
    const val RECORD_SEQUENTIALLY = "yoriwake.recordSequentially"
    const val NARROW_DEPENDENCIES = "yoriwake.narrowDependencies"
    const val NARROW_LINE_ONLY_CHANGES = "yoriwake.narrowLineOnlyChanges"
    const val MEASURE_TOLL = "yoriwake.audit.measureToll"
    const val INSTRUMENTED_SECONDS = "yoriwake.audit.instrumentedSeconds"
    const val UNINSTRUMENTED_SECONDS = "yoriwake.audit.uninstrumentedSeconds"
    const val REPLAY = "yoriwake.replay"
    const val LOADED_CLASSES_STRICT = "yoriwake.loadedClassesStrict"
    const val NORMALIZATION_STRICT = "yoriwake.normalizationStrict"
    const val NATIVE_REVIEWED_STRICT = "yoriwake.nativeReviewedStrict"
    const val EDITED_TEST_CLASS_STRICT = "yoriwake.editedTestClassStrict"
    const val OTHER_MODULES_STRICT = "yoriwake.otherModulesStrict"
    const val IDE_STATE_STRICT = "yoriwake.ideStateStrict"
    const val LINE_ENDINGS_STRICT = "yoriwake.lineEndingsStrict"
    const val JAVA_AGENT_STRICT = "yoriwake.javaAgentStrict"
    const val NESTED_LAUNCHER_STRICT = "yoriwake.nestedLauncherStrict"
    const val WRAPPED_ACTIONS_STRICT = "yoriwake.wrappedActionsStrict"
    const val BUILD_OUTPUT_STRICT = "yoriwake.buildOutputStrict"
    const val ALIAS_READS_STRICT = "yoriwake.aliasReadsStrict"
    const val JVM_ARGUMENTS_STRICT = "yoriwake.jvmArgumentsStrict"
    const val ZONE_AND_LOCALE_STRICT = "yoriwake.zoneAndLocaleStrict"
    const val ENVIRONMENT_READS_STRICT = "yoriwake.environmentReadsStrict"
    const val COMPLEMENT_STAMP_STRICT = "yoriwake.complementStampStrict"
    const val DO_FIRST_ENVIRONMENT_STRICT = "yoriwake.doFirstEnvironmentStrict"
    const val STRICT = "yoriwake.strict"
    const val TEST_WRITTEN_PATHS_UNREAD = "yoriwake.testWrittenPathsUnread"
}
