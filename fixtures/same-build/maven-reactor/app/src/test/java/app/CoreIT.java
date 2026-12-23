package app;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class CoreIT {
    @Test
    void value() {
        assertEquals(1, new core.Core().one());
    }
}
