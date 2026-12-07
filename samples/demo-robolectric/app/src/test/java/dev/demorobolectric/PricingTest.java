package dev.demorobolectric;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** Plain JUnit 4, no sandbox: the control the Robolectric tests are compared with. */
public class PricingTest {
    @Test
    public void smallOrderPaysFullPrice() {
        assertEquals(300, Pricing.totalCents(100, 3));
    }

    @Test
    public void tenOrMoreGetsTenPercentOff() {
        assertEquals(900, Pricing.totalCents(100, 10));
    }
}
