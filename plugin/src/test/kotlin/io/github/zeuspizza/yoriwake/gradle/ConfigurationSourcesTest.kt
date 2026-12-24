package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.bytecode.InstrumentationScope
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.ChangedNamesSource
import io.github.zeuspizza.yoriwake.gradle.wiring.PackageRootsSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** What the configuration-time value sources hand the configuration cache to compare. */
class ConfigurationSourcesTest {

    @Test
    fun `package roots read back as they were, none and the default package apart`() {
        listOf(emptySet(), setOf("dev.a"), setOf("dev.a", "org.b"), setOf(InstrumentationScope.DEFAULT_PACKAGE), setOf("dev.a", InstrumentationScope.DEFAULT_PACKAGE))
            .forEach { assertEquals(it, PackageRootsSource.decode(PackageRootsSource.encode(it))) }
    }

    @Test
    fun `the names of a change set move with its declarations and not with a body`(@TempDir dir: File) {
        val path = "src/main/java/dev/A.java"
        fun names(text: String, vararg others: String): ChangedNamesSource.Names {
            File(dir, path).also { it.parentFile.mkdirs() }.writeText(text)
            val names = ChangedNamesSource.Names.of(ChangeDetection.split(listOf(path) + others, dir))
            return ChangedNamesSource.Names.decode(names.encode()).also { assertEquals(names, it) }
        }

        val first = names("package dev;\nclass A { int a() { return 1; } }\n")
        assertEquals(first, names("package dev;\nclass A { int a() { return 2; } }\n"))
        assertEquals(emptyList(), first.unmappable)
        assertNotEquals(first, names("package dev;\nclass A { int a() { return 1; } }\nclass B { }\n"))
        assertEquals(listOf(path), names("package dev;\ninterface A { int ONE = 1; }\n").unmappable)
        assertEquals(listOf("notes.txt", "x\ty"), names("package dev;\nclass A { int a() { return 1; } }\n", "notes.txt", "x\ty").unmappable)
    }
}
