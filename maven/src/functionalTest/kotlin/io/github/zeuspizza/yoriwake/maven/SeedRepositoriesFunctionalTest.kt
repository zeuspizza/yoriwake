package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A Maven older than 3.9 ignores `maven.repo.local.tail`, so it gets the read-only local
 * repositories as repositories of its own instead; a newer one reads them as the tail.
 */
class SeedRepositoriesFunctionalTest {

    private val tail = listOf(File("/seeds/one"), File("/seeds/two"))

    @Test
    fun `a Maven that ignores the tail reads each seed as a repository, plugins included`() {
        val settings = FunctionalMaven.settingsXml(FunctionalMaven.BELOW_FLOOR, tail)

        for (dir in tail) {
            val url = "<url>${dir.toURI()}</url>"
            assertTrue(settings.split(url).size == 3, "expected $url as a repository and a plugin repository:\n$settings")
        }
        assertTrue(settings.indexOf(tail[0].toURI().toString()) < settings.indexOf("repo.maven.apache.org"), settings)
    }

    @Test
    fun `a Maven that reads the tail gets no seed repository`() {
        for (version in FunctionalMaven.MATRIX) {
            val settings = FunctionalMaven.settingsXml(version, tail)

            assertFalse("yoriwake-seed" in settings, "Maven $version:\n$settings")
            assertContains(settings, "repo.maven.apache.org")
        }
    }

    @Test
    fun `the tail arrived with the floor`() {
        assertFalse(FunctionalMaven.readsTail("3.8.8"))
        assertTrue(FunctionalMaven.readsTail("3.9.0"))
        assertTrue(FunctionalMaven.readsTail("3.10.0"))
        assertTrue(FunctionalMaven.readsTail("4.0.0-rc-7"))
    }
}
