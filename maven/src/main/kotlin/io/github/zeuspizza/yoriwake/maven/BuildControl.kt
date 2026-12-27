package io.github.zeuspizza.yoriwake.maven

// Which Surefire and Failsafe switches steer only the build, kept apart so a unit test can load them
// without Maven on its class path.

/**
 * The parameters by which Surefire and Failsafe decide how to treat a failure and what to report,
 * each with the user properties that set it. The test JVM is handed those properties, but no test
 * runs differently by them, so a CI flag the recording build did not have does not run every test,
 * and neither does a POM edit that sets one; written out in the plugin's configuration, a parameter
 * is compared with the rest of it. Not here, because they are compared: a property that changes
 * which tests run (`test`, `surefire.runLastFailed`); a skip switch, which a test may read itself to
 * leave part of its work out and still pass; and `failIfNoTests`, by which a build fails for running
 * no test, and which yoriwake turns off only where it may have left them out.
 */
internal val BUILD_CONTROL: Map<String, Set<String>> = mapOf(
    "testFailureIgnore" to setOf("maven.test.failure.ignore"),
    "skipAfterFailureCount" to setOf("surefire.skipAfterFailureCount", "failsafe.skipAfterFailureCount"),
    "rerunFailingTestsCount" to setOf("surefire.rerunFailingTestsCount", "failsafe.rerunFailingTestsCount"),
    "failOnFlakeCount" to setOf("surefire.failOnFlakeCount", "failsafe.failOnFlakeCount"),
    "failIfNoSpecifiedTests" to setOf("surefire.failIfNoSpecifiedTests", "failsafe.failIfNoSpecifiedTests"),
    // Failsafe's older name for the same switch, a parameter of its own.
    "failIfNoSpecifiedTestsDeprecated" to setOf("it.failIfNoSpecifiedTests"),
    "printSummary" to setOf("surefire.printSummary", "failsafe.printSummary"),
    "reportFormat" to setOf("surefire.reportFormat", "failsafe.reportFormat"),
    "useFile" to setOf("surefire.useFile", "failsafe.useFile"),
    "reportNameSuffix" to setOf("surefire.reportNameSuffix"),
    "trimStackTrace" to setOf("trimStackTrace"),
    "stackTraceFilterPrefixes" to setOf("surefire.stackTraceFilterPrefixes"),
    "stackTraceMaxFrames" to setOf("surefire.stackTraceMaxFrames"),
    "redirectTestOutputToFile" to setOf("maven.test.redirectTestOutputToFile"),
    "disableXmlReport" to setOf("disableXmlReport"),
    "enableOutErrElements" to setOf("enableOutErrElements"),
    "enablePropertiesElement" to setOf("enablePropertiesElement"),
    "reportTestTimestamp" to setOf("reportTestTimestamp"),
)

/**
 * The user properties of [BUILD_CONTROL], and the switch of Apache's build cache, which its extension
 * reads in Maven's own JVM and the done check sets.
 */
internal val BUILD_CONTROL_PROPERTIES: Set<String> = BUILD_CONTROL.values.flatten().toSet() + "maven.build.cache.enabled"
