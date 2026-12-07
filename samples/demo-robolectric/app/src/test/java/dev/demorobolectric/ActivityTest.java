package dev.demorobolectric;

import static org.junit.Assert.assertEquals;

import android.widget.TextView;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public class ActivityTest {
    @Test
    public void showsTheGreeting() {
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).setup().get();
        TextView greeting = activity.findViewById(R.id.greeting);
        assertEquals("Hello, Robolectric!", greeting.getText().toString());
    }
}
