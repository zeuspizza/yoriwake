package it;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class LibIntegrationTest {
    @Test
    void value() {
        assertEquals(1, new lib.Lib().one());
    }
}
