package dev.demo.lib;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class GreeterTest {
    @Test
    public void greets() {
        assertEquals("Hello, Ada", new Greeter().greet("Ada"));
    }
}
