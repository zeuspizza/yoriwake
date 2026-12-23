package app;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class JvmTest {
    @Test
    void value() {
        assertEquals(1, new jvm.Jvm().one());
    }
}
