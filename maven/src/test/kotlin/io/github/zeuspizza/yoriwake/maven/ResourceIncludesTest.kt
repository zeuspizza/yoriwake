package io.github.zeuspizza.yoriwake.maven

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ResourceIncludesTest {

    @Test
    fun `a file at the root reaches no module under it`() {
        for (pattern in listOf("NOTICE", "LICENSE", ".artifacts")) assertFalse(includeReaches(pattern, "lib"), pattern)
    }

    @Test
    fun `a pattern that can select a file in the module reaches it`() {
        for (pattern in listOf("lib/**", "**/*.json", "**", "l*/", "LIB/x", "lib/*.txt", "l?b/**", "./lib/**", "lib\\**", "%ant[lib/**]")) {
            assertTrue(includeReaches(pattern, "lib"), pattern)
        }
    }

    @Test
    fun `a pattern naming the module's directory itself reaches it`() {
        assertTrue(includeReaches("lib", "lib"))
        assertTrue(includeReaches("a/b/c", "a/b"))
    }

    @Test
    fun `a pattern whose directories differ from the module's does not reach it`() {
        assertFalse(includeReaches("a/b/**", "a/c"))
        assertFalse(includeReaches("dubbo-*/NOTICE", "dubbo-plugin/dubbo-rest-openapi"))
        assertFalse(includeReaches("*.json", "lib"))
        assertFalse(includeReaches("app/**", "lib"))
    }

    @Test
    fun `a pattern reaching a nested module through its parent's directory reaches it`() {
        assertTrue(includeReaches("a/**", "a/b"))
        assertTrue(includeReaches("dubbo-*/**", "dubbo-plugin/dubbo-rest-openapi"))
    }

    @Test
    fun `a pattern that cannot be read as an Ant pattern reaches every module`() {
        for (pattern in listOf("%regex[.*]", "%regex[NOTICE]", "\${x}/**", "@{x}", "glob:NOTICE", "regex:N.*", "{lib,app}/**")) assertTrue(includeReaches(pattern, "lib"), pattern)
    }

    @Test
    fun `an include selects a directory in any letter case, an accent written as one character or two`() {
        for (dir in listOf("m\u00fcnchen", "mu\u0308nchen", "M\u00dcNCHEN")) assertTrue(includeReaches("m\u00fcnchen/**", dir), dir)
        assertTrue(includeReaches("m?nchen/**", "m\u00fcnchen"))
        assertTrue(includeReaches("stra\u00dfe/**", "STRASSE"))
        assertFalse(includeReaches("munchen/**", "m\u00fcnchen"))
    }
}
