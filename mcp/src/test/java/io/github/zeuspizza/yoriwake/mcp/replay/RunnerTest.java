package io.github.zeuspizza.yoriwake.mcp.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class RunnerTest {

    @Test
    void aBuildMayRunFiveTimesStepZeroAndAtLeastHalfAnHourUnlessALimitIsAskedFor() {
        long minute = 60_000L;
        assertEquals(0, Runner.deadline(null, 0), "before step 0 is measured there is no limit");
        assertEquals(30 * minute, Runner.deadline(null, minute));
        assertEquals(50 * minute, Runner.deadline(null, 10 * minute));
        assertEquals(7 * minute, Runner.deadline(7, 10 * minute));
        assertEquals(0, Runner.deadline(0, 10 * minute), "0 lifts the limit");
    }
}
