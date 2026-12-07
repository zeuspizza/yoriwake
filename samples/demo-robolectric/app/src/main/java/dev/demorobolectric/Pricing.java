package dev.demorobolectric;

/** No Android API: the same class tested with and without Robolectric. */
public final class Pricing {
    private Pricing() {}

    public static int totalCents(int unitCents, int quantity) {
        int total = unitCents * quantity;
        return quantity >= 10 ? total - total / 10 : total;
    }
}
