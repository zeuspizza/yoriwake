package io.github.zeuspizza.yoriwake.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class MainTest {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private int run(List<Entry> entries, String... args) {
        return Main.run(entries, args, new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private String out() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return err.toString(StandardCharsets.UTF_8);
    }

    @Test
    void theProcessStreamsWriteUtf8WhateverThePlatformEncoding() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        Main.utf8(bytes).print("Gr\u00fc\u00dfe");
        assertEquals("Gr\u00fc\u00dfe", bytes.toString(StandardCharsets.UTF_8));
    }

    @Test
    void noArgumentListsEveryEntryOnStdoutAndSucceeds() {
        assertEquals(0, run(Main.ENTRIES));
        assertTrue(out().contains("version") && out().contains(new VersionEntry().summary()), out());
        assertEquals("", err());
    }

    @Test
    void anUnknownEntryListsTheEntriesOnStderrAndExitsTwo() {
        assertEquals(2, run(Main.ENTRIES, "nope"));
        assertEquals("", out());
        assertTrue(err().contains("nope") && err().contains(new VersionEntry().summary()), err());
    }

    @Test
    void versionPrintsOneLineAndSucceeds() {
        assertEquals(0, run(Main.ENTRIES, "version"));
        assertEquals(1, out().lines().count(), out());
        assertEquals("", err());
    }

    @Test
    void anEntrysReturnCodeIsTheExitCodeAndItGetsTheRemainingArguments() {
        List<String> received = new ArrayList<>();
        Entry fails = new Entry() {
            @Override
            public String name() {
                return "fails";
            }

            @Override
            public String summary() {
                return "Fails.";
            }

            @Override
            public int run(String[] args, PrintStream out, PrintStream err) {
                received.addAll(Arrays.asList(args));
                return 7;
            }
        };
        assertEquals(7, run(List.of(fails), "fails", "a", "b"));
        assertEquals(List.of("a", "b"), received);
    }
}
