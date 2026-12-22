package dev.demo.app;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class PriceTest {
    @Test
    public void cents() {
        assertEquals(300, new Price().cents(3));
    }
}
