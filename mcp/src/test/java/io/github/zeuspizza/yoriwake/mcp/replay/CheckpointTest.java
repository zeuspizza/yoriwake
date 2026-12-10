package io.github.zeuspizza.yoriwake.mcp.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CheckpointTest {

    private static Map<String, Object> key(String jdk) {
        Map<String, Object> key = new LinkedHashMap<>();
        key.put("chainFirst", "c0");
        key.put("commits", 4L);
        key.put("jdk", jdk);
        return key;
    }

    private static Map<String, Object> row(long step, String state) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("step", step);
        row.put("state", state);
        return row;
    }

    @Test
    void aResumeUnderTheSameKeyKeepsEveryFinishedRowAndAReRunStepReplacesItsEarlierRow(@TempDir File dir) throws Exception {
        try (Checkpoint first = Checkpoint.open(dir, key("21"), false)) {
            first.append(row(0, "baseline"));
            first.append(row(1, "judged"));
            first.append(row(2, "unresolved"));
        }
        try (Checkpoint resumed = Checkpoint.open(dir, key("21"), true)) {
            resumed.append(row(2, "judged"));
            List<Map<String, Object>> rows = resumed.rows();
            assertEquals(3, rows.size());
            assertEquals("judged", rows.get(2).get("state"));
        }
    }

    @Test
    void aResumeUnderAnotherJdkIsRefusedNamingIt(@TempDir File dir) throws Exception {
        Checkpoint.open(dir, key("21"), false).close();
        Checkpoint.Refused refused = assertThrows(Checkpoint.Refused.class, () -> Checkpoint.open(dir, key("17"), true));
        assertTrue(refused.getMessage().contains("jdk was 21, is 17"), refused.getMessage());
    }

    @Test
    void aSecondRunIsRefusedWhileTheFirstHoldsTheDirectory(@TempDir File dir) throws Exception {
        try (Checkpoint ignored = Checkpoint.open(dir, key("21"), false)) {
            Checkpoint.Refused refused = assertThrows(Checkpoint.Refused.class, () -> Checkpoint.open(dir, key("21"), true));
            assertTrue(refused.getMessage().contains("another replay is writing"), refused.getMessage());
        }
    }

    @Test
    void aResumeWithNothingToResumeIsRefused(@TempDir File dir) {
        assertThrows(Checkpoint.Refused.class, () -> Checkpoint.open(dir, key("21"), true));
    }
}
