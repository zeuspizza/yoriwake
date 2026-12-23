package dev.demo.app;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class WelcomeTest {
    @Test
    public void welcomes() {
        assertEquals("Hello, app", new App().welcome());
    }
}
