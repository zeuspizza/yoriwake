package io.github.zeuspizza.yoriwake.gradle.fixtures;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

/** A test class whose constant no other class can hold a copy of. */
public class TestClassWithPrivateConstant {
    private static final int LENGTH = 10000;

    @Disabled("a fixture read as bytecode, not a test of anything")
    @Test
    void declared() {
        Assertions.assertEquals(20000, LENGTH * 2);
    }
}
