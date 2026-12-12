package io.github.zeuspizza.yoriwake.mcp.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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

    @Test
    void aStopReachesEveryBuildTheReplayMadeAndOneMadeAfterIt(@TempDir File dir) {
        Runner runner = new Runner(new Runner.Options(), new PrintStream(OutputStream.nullOutputStream()));
        GradleBuild recording = (GradleBuild) runner.newBuild(dir, new File(dir, "cache"));

        runner.interrupted();
        GradleBuild later = (GradleBuild) runner.newBuild(dir, new File(dir, "cache"));

        for (GradleBuild build : List.of(recording, later)) {
            IOException stopped = assertThrows(IOException.class, () -> build.run(List.of("help")));
            assertEquals("the replay stopped", stopped.getMessage());
        }
    }
}
