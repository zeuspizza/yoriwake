package app

import kotlin.test.Test
import kotlin.test.assertEquals

class LibTest {
    @Test
    fun value() = assertEquals(1, lib.Lib().one())
}
