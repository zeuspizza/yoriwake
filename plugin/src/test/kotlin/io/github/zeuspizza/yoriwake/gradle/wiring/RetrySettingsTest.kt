package io.github.zeuspizza.yoriwake.gradle.wiring

import org.gradle.api.tasks.testing.Test as TestTask
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** A test task whose own type has a `retry`, on a Gradle whose test tasks have none. */
abstract class OwnRetryTask : TestTask() {
    @org.gradle.api.tasks.Internal
    fun getRetry() = Settings()

    class Settings {
        fun getMaxRetries() = 3
        fun getMaxFailures() = 0
        fun getFailOnPassedAfterRetry() = true
    }
}

/** Which retry the build has, where Gradle has none of its own; one that has is driven by the functional tests. */
class RetrySettingsTest {

    @Test
    fun `a build's own test type with a retry of its own is no retry`(@TempDir dir: File) {
        val test = ProjectBuilder.builder().withProjectDir(dir).build().tasks.register("test", OwnRetryTask::class.java).get()

        assertFalse(retries(test))
        assertFalse(failsOnRetryPass(test))
        assertEquals(0, retriesAllBelow(test))
    }
}
