package dev.demorobolectric;

import static org.junit.Assert.assertEquals;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

/** The plain class again, now run inside the sandbox. */
@RunWith(RobolectricTestRunner.class)
public class PricingRobolectricTest {
    @Test
    public void discountInsideTheSandbox() {
        assertEquals(1800, Pricing.totalCents(200, 10));
    }
}
