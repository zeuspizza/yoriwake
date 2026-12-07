package dev.demorobolectric;

import static org.junit.Assert.assertEquals;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.Test;
import org.junit.runner.RunWith;

/** AndroidX's runner, which delegates to Robolectric's on the JVM. */
@RunWith(AndroidJUnit4.class)
public class GreeterAndroidJUnit4Test {
    @Test
    public void greetsByName() {
        assertEquals("Hello, Grace!", new Greeter(ApplicationProvider.getApplicationContext()).greet("Grace"));
    }
}
