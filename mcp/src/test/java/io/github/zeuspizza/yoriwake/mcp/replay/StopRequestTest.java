package io.github.zeuspizza.yoriwake.mcp.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class StopRequestTest {

    private static int stopsAfter(String input) throws InterruptedException {
        AtomicInteger stops = new AtomicInteger();
        StopRequest.listen(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), stops::incrementAndGet).join(10_000);
        return stops.get();
    }

    @Test
    void aStopLineStopsTheReplayOnce() throws InterruptedException {
        assertEquals(1, stopsAfter("something else\nstop\nstop\n"));
        assertEquals(1, stopsAfter("stop\r\n"));
        assertEquals(1, stopsAfter("  stop  \n"));
        assertEquals(1, stopsAfter("stop"));
    }

    @Test
    void theEndOfTheInputOrAnyOtherLineAsksNothing() throws InterruptedException {
        assertEquals(0, stopsAfter(""));
        assertEquals(0, stopsAfter("stopping\n"));
    }
}
