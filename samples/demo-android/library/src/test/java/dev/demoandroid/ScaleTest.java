package dev.demoandroid;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.demoandroid.core.Scale;
import org.junit.jupiter.api.Test;

class ScaleTest {
    @Test
    void triple() {
        assertEquals(6, new Scale().triple(2));
    }
}
