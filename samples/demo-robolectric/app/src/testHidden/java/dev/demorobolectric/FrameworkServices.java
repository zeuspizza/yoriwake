package dev.demorobolectric;

import android.app.IActivityManager;

/**
 * A test helper, not a test, whose signature names a type only the sandbox has. JUnit 4's runner
 * never loads it; the JUnit Platform's vintage engine reads every class's members as it discovers
 * tests, outside the sandbox, where the type does not exist.
 */
public final class FrameworkServices {
    private FrameworkServices() {}

    public static IActivityManager activityManager() {
        return null;
    }
}
