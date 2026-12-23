package dev.demo.app;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class BasketTest {
    @Test
    public void pairs() {
        assertEquals(6, new Basket().pairs(3));
    }
}
