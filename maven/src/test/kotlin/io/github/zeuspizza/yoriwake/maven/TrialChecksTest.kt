package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the trial refuses before any build, on the Maven running it. */
class TrialChecksTest {

    @Test
    fun `a Maven below the floor, or a pre-release not allowed, is refused in the lifecycle's words`() {
        assertContains(TrialChecks.refusal("3.8.8", false)!!, "maven-version: Maven 3.8.8 is older than 3.9.0")
        assertContains(TrialChecks.refusal("4.0.0-rc-7", true)!!, "maven-version: Maven 4.0.0-rc-7 is not a release")
        assertNull(TrialChecks.refusal("4.0.0-rc-7", false))
        assertNull(TrialChecks.refusal("3.9.0", false))
        assertNull(TrialChecks.refusal("3.10.0", false))
    }

    @Test
    fun `an output is inside the tree only under its top level`() {
        val top = File("/repo")
        assertTrue(TrialChecks.inside(File("/repo/target/yoriwake-trial"), top))
        assertFalse(TrialChecks.inside(File("/repository/x"), top))
        assertEquals(false, TrialChecks.inside(File("/elsewhere"), top))
    }
}
