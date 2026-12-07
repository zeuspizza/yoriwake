package dev.demorobolectric;

import static org.junit.Assert.assertEquals;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

@RunWith(RobolectricTestRunner.class)
public class NoteStoreTest {
    @Test
    public void countsWhatWasAdded() {
        NoteStore store = new NoteStore(RuntimeEnvironment.getApplication());
        store.add("first");
        store.add("second");
        assertEquals(2, store.count());
    }
}
