package io.github.zeuspizza.yoriwake.mcp.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ReplayEntryTest {

    private static String refused(String... args) {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit = new ReplayEntry().run(args, new PrintStream(OutputStream.nullOutputStream()), new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals(2, exit);
        return err.toString(StandardCharsets.UTF_8);
    }

    @Test
    void aBuildTimeoutThatIsNotAWholeNumberOfMinutesIsRefusedBeforeAnyBuild() {
        assertTrue(refused("--project", ".", "--output", "out", "--build-timeout", "-1").contains("--build-timeout takes minutes, 0 for no limit"));
        assertTrue(refused("--project", ".", "--output", "out", "--build-timeout", "soon").contains("--build-timeout takes a whole number, not soon"));
    }
}
