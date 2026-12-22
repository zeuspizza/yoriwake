package dev.demo.lib;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class CounterTest {
    @Test
    public void doubles() {
        assertEquals(4, new Counter().twice(2));
    }
}
