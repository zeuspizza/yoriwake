package io.github.zeuspizza.yoriwake.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The plugin names the same classes from the same answers: its {@code ChangedCodeTest} reads this file too. */
class UncoveredTest {

    @Test
    @SuppressWarnings("unchecked")
    void aClassIsNamedOnlyWhenNoAnswerSpeaksAgainstIt() throws IOException {
        try (InputStream file = UncoveredTest.class.getResourceAsStream("/uncovered-cases.json")) {
            for (Object each : (List<Object>) Json.parse(new String(file.readAllBytes(), StandardCharsets.UTF_8))) {
                Map<String, Object> one = (Map<String, Object>) each;
                assertEquals(one.get("uncovered"), new ArrayList<>(Uncovered.of((List<Map<String, Object>>) one.get("answers")).keySet()),
                        (String) one.get("case"));
            }
        }
    }
}
