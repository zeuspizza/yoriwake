package io.github.zeuspizza.yoriwake.gradle.fixtures;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

/** A test class whose private constant is stored in a field, where an object can carry it out. */
public class TestClassWithCachedConstant {
    private static final int LENGTH = 10000;
    int length = LENGTH;

    @Disabled("a fixture read as bytecode, not a test of anything")
    @Test
    void declared() {
        Assertions.assertEquals(20000, LENGTH * 2);
    }
}
