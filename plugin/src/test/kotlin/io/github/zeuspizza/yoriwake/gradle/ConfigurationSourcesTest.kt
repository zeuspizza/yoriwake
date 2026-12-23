package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.bytecode.InstrumentationScope
import io.github.zeuspizza.yoriwake.gradle.wiring.PackageRootsSource
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** What the configuration-time value sources hand the configuration cache to compare. */
class ConfigurationSourcesTest {

    @Test
    fun `package roots read back as they were, none and the default package apart`() {
        listOf(emptySet(), setOf("dev.a"), setOf("dev.a", "org.b"), setOf(InstrumentationScope.DEFAULT_PACKAGE), setOf("dev.a", InstrumentationScope.DEFAULT_PACKAGE))
            .forEach { assertEquals(it, PackageRootsSource.decode(PackageRootsSource.encode(it))) }
    }
}
