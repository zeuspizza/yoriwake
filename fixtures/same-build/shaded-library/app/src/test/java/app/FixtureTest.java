package app;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class FixtureTest {
    @Test
    void value() {
        assertEquals(1, fixtures.Expected.one());
    }
}
