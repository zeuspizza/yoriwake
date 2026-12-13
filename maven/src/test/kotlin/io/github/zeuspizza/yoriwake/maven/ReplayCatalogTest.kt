package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** Which settings the replay on Maven can find a reactor already turns on. */
class ReplayCatalogTest {

    @Test
    fun `every setting Maven has that the replay judges has an already-on reader or is named as having none`() {
        val judged = SettingsCatalog.ENTRIES.filter { it.judged && it.onMaven }
        val unread = judged.filter { it !in ReplayAlreadyOn.READ && it !in ReplayAlreadyOn.NOT_READ }.map { it.name }
        assertEquals(emptyList(), unread)
        assertEquals(emptyList(), (ReplayAlreadyOn.READ + ReplayAlreadyOn.NOT_READ).filterNot { it in judged }.map { it.name })
    }

    @Test
    fun `a judged setting Maven does not have is listed with why`() {
        val missing = SettingsCatalog.ENTRIES.filter { it.judged && !it.onMaven && it.mavenReplayNote == null }.map { it.name }
        assertEquals(emptyList(), missing)
    }
}
