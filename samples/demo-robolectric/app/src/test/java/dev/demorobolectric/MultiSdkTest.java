package dev.demorobolectric;

import static org.junit.Assert.assertEquals;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** One method, run once per SDK, each run in its own sandbox. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {34, 36})
public class MultiSdkTest {
    @Test
    public void greetsOnEverySdk() {
        assertEquals("Hello, Linus!", new Greeter(RuntimeEnvironment.getApplication()).greet("Linus"));
    }
}
