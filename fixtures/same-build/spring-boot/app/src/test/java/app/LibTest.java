package app;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class LibTest {
    @Test
    void value() {
        assertEquals(1, new lib.Lib().one());
    }
}
