package io.github.zeuspizza.yoriwake.maven

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BuildControlTest {

    @Test
    fun `a parameter's properties carry its name`() {
        // The two whose property the plugins name otherwise.
        val otherwise = mapOf("testFailureIgnore" to "ignore", "failIfNoSpecifiedTestsDeprecated" to "failIfNoSpecifiedTests")
        for ((parameter, properties) in BUILD_CONTROL) {
            for (property in properties) assertEquals(otherwise[parameter] ?: parameter, property.substringAfterLast('.'))
        }
    }

    @Test
    fun `a switch for treating failures or for the report is no change`() {
        for (property in listOf("maven.test.failure.ignore", "surefire.rerunFailingTestsCount", "failsafe.printSummary", "trimStackTrace", "maven.build.cache.enabled")) {
            assertTrue(property in BUILD_CONTROL_PROPERTIES, property)
        }
    }

    @Test
    fun `what changes the tests that run, or that a test may read to skip its work, is compared`() {
        for (property in listOf("test", "surefire.runLastFailed", "skipTests", "skipITs", "failIfNoTests", "forkCount")) {
            assertFalse(property in BUILD_CONTROL_PROPERTIES, property)
        }
    }
}
