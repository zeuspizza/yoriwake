package io.github.zeuspizza.yoriwake.gradle.fixtures

import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test

/** A Kotlin test class whose private constant compiles to a private `ConstantValue` field of its own. */
class KotlinTestWithPrivateConstant {
    @Disabled("a fixture read as bytecode, not a test of anything")
    @Test
    fun declared() = check(LENGTH * 2 == 20000)

    private companion object {
        private const val LENGTH = 10000
    }
}
