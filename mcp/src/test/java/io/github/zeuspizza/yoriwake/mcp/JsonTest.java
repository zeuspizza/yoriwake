package io.github.zeuspizza.yoriwake.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** A request the reader gets wrong is answered wrongly; one it cannot read must be refused, not guessed. */
class JsonTest {

    @Test
    void readsNestedValuesEscapesAndNumbers() {
        Object parsed = Json.parse(" {\"a\": [1, -2.5e1, true, null, \"x\\\"y\\\\z\\n\\u00e9\\ud83d\\ude00\"], \"b\": {}} ");

        Map<?, ?> map = (Map<?, ?>) parsed;
        List<?> a = (List<?>) map.get("a");
        assertEquals(Arrays.asList(1L, -25.0, true, null, "x\"y\\z\né\uD83D\uDE00"), a);
        assertEquals(Map.of(), map.get("b"));
    }

    @Test
    void writesWhatItReads() {
        String text = "{\"s\":\"tab\\tquote\\\"line\\u2028\",\"n\":[1,2.5,{\"k\":false}]}";

        assertEquals(text, Json.write(Json.parse(text)));
    }

    @Test
    void refusesWhatIsNotOneValue() {
        for (String bad : Arrays.asList("", "{", "[1,]", "{\"a\" 1}", "\"open", "01", "1.", "tru", "{} {}", "\"\\x\"", "\"a\u0001\"")) {
            assertThrows(Json.ParseException.class, () -> Json.parse(bad), bad);
        }
    }

    @Test
    void refusesNestingDeepEnoughToExhaustTheStack() {
        assertThrows(Json.ParseException.class, () -> Json.parse("[".repeat(10_000)));
    }
}
