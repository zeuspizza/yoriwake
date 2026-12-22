package dev.demo.app;

import static org.junit.Assert.assertEquals;

import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(OwnRunner.class)
public class TaxTest {
    @Test
    public void percent() {
        assertEquals(20, new Tax().percent());
    }
}
