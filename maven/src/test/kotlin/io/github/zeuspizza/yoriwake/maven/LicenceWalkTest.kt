package io.github.zeuspizza.yoriwake.maven

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LicenceWalkTest {

    private val mycila = "com.mycila:license-maven-plugin"

    private fun named(vararg sets: LicenceFileSet) = licencePluginsListingState(mapOf(mycila to sets.toList()))

    @Test
    fun `a licence plugin that walks the tree with no includes or excludes is named`() {
        assertEquals(listOf(mycila), named(LicenceFileSet(emptyList(), emptyList())))
    }

    @Test
    fun `excludes that name the state directory are not named`() {
        assertEquals(emptyList(), named(LicenceFileSet(emptyList(), listOf("**/*.md", ".yoriwake/**"))))
    }

    @Test
    fun `excludes of something else are still named`() {
        assertEquals(listOf(mycila), named(LicenceFileSet(emptyList(), listOf("**/*.md"))))
    }

    @Test
    fun `includes that reach no state file are not named, and those that reach one are`() {
        for (includes in listOf(listOf("src/**/*.java"), listOf("**/*.java", "pom.xml"), listOf("src/"))) {
            assertEquals(emptyList(), named(LicenceFileSet(includes, emptyList())), "$includes")
        }
        for (includes in listOf(listOf("**/*.txt"), listOf("**/*.properties"), listOf("**/*"), listOf(".yoriwake/**"), listOf("**"))) {
            assertEquals(listOf(mycila), named(LicenceFileSet(includes, emptyList())), "$includes")
        }
    }

    @Test
    fun `a set that excludes the state directory does not silence another that lists it`() {
        val excluding = LicenceFileSet(emptyList(), listOf(".yoriwake/**"))
        assertEquals(listOf(mycila), named(excluding, LicenceFileSet(listOf("**/*.txt"), emptyList())))
        assertEquals(emptyList(), named(excluding, LicenceFileSet(listOf("**/*.java"), emptyList())))
    }

    @Test
    fun `RAT lists hidden directories up to 0_16 only`() {
        for (version in listOf("0.12", "0.13", "0.15", "0.15-SNAPSHOT", "0.16")) assertTrue(ratListsHidden(version), version)
        for (version in listOf("0.16.1", "0.17", "0.18", "1.0", null)) assertFalse(ratListsHidden(version), "$version")
    }

    @Test
    fun `RAT refuses the state directory until a file it reads leaves it out`() {
        assertTrue(ratRefusesState("0.15", null, emptyList()))
        assertTrue(ratRefusesState("0.15", "target/\n", listOf("**/*.md\n")))
        assertFalse(ratRefusesState("0.15", "target/\n.yoriwake/\n", emptyList()))
        assertFalse(ratRefusesState("0.15", null, listOf("**/*.md\n.yoriwake/**\n")))
        assertFalse(ratRefusesState("0.15", null, listOf("**/.*/**\n")))
        assertFalse(ratRefusesState("0.16.1", null, emptyList()))
    }

    @Test
    fun `excludes that leave out every hidden directory are not named`() {
        for (exclude in listOf("**/.*/**", ".*/**", "**")) assertEquals(emptyList(), named(LicenceFileSet(emptyList(), listOf(exclude))), exclude)
        assertEquals(listOf(mycila), named(LicenceFileSet(emptyList(), listOf(".*/*"))))
    }

    @Test
    fun `an ignore file that holds the state directory is recognised`() {
        for (line in listOf(".yoriwake/", "/.yoriwake/", "**/.yoriwake/", " .yoriwake/** ")) assertTrue(ignoresState("target/\n$line\n"), line)
        for (text in listOf("target/\n", "# .yoriwake/\n", "!.yoriwake/\n", ".yoriwake/agent/\n", ".yoriwake\n", "/.yoriwake\n", ".yoriwake/*\n", "")) assertFalse(ignoresState(text), text)
    }

    @Test
    fun `a plugin not known to walk the tree is not named`() {
        val all = listOf(LicenceFileSet(emptyList(), emptyList()))
        assertEquals(emptyList(), licencePluginsListingState(mapOf("com.acme:header-maven-plugin" to all, "org.apache.maven.plugins:maven-jar-plugin" to all)))
    }
}
