package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** Which settings the replay on Maven can find a reactor already turns on. */
class ReplayCatalogTest {

    @Test
    fun `every setting Maven has that the replay judges has an already-on reader or is named as having none`() {
        val judged = SettingsCatalog.ENTRIES.filter { it.judged && it.onMaven }
        val unread = judged.filter { it !in ReplayMojo.READ_ALREADY_ON && it !in ReplayMojo.NOT_READ_ALREADY_ON }.map { it.name }
        assertEquals(emptyList(), unread)
        assertEquals(emptyList(), (ReplayMojo.READ_ALREADY_ON + ReplayMojo.NOT_READ_ALREADY_ON).filterNot { it in judged }.map { it.name })
    }

    @Test
    fun `a judged setting Maven does not have is listed with why`() {
        val missing = SettingsCatalog.ENTRIES.filter { it.judged && !it.onMaven && it.mavenReplayNote == null }.map { it.name }
        assertEquals(emptyList(), missing)
    }
}
