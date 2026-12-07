package dev.demorobolectric;

import static org.junit.Assert.assertEquals;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

@RunWith(RobolectricTestRunner.class)
public class GreeterRobolectricTest {
    @Test
    public void greetsByName() {
        assertEquals("Hello, Ada!", new Greeter(RuntimeEnvironment.getApplication()).greet("Ada"));
    }
}
