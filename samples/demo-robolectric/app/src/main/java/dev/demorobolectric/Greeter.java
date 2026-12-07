package dev.demorobolectric;

import android.content.Context;

/** Reads a string resource, so it runs only where Android's resources exist. */
public final class Greeter {
    private final Context context;

    public Greeter(Context context) {
        this.context = context;
    }

    public String greet(String name) {
        return context.getString(R.string.greeting, name);
    }
}
