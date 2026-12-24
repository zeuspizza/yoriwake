package io.github.zeuspizza.yoriwake.mcp.doctor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WizardTest {

    private static final String A1 = "yoriwake { narrowDependencies = true }";
    private static final String A2 = "yoriwake { narrowLineOnlyChanges = true }";
    private static final String OPTIMISTIC = "-Pyoriwake.mode=optimistic  (beside -Pyoriwake.select, on the selecting job)";
    private static final String BUDGET = "-Pyoriwake.isolatedCaptureBudget=2x  (on the recording job)";

    /** A map-root doctor.json in the shape yoriwakeDoctor writes, with both questions. */
    private static File doctorJson(File dir, boolean questions) throws IOException {
        String q = !questions ? "[]" : "[\n      {\"token\": \"replay-optimistic\", \"question\": \"would you accept 1 missed of 3 failures for 33.3% fewer tests?\","
                + " \"yes\": [\"" + OPTIMISTIC + "\"], \"no\": []},\n"
                + "      {\"token\": \"replay-recording\", \"question\": \"row B adds isolatedCaptureBudget=2x: does your recording job afford it?\","
                + " \"yes\": [\"" + BUDGET + "\"], \"no\": []}\n    ]";
        String json = "{\n  \"version\": 3,\n  \"replay\": {\n    \"state\": \"recommended\",\n    \"findings\": [],\n"
                + "    \"recommended\": [\n"
                + "      {\"token\": \"opt-in\", \"severity\": \"narrows\", \"source\": \"replay\", \"sentence\": \"narrowDependencies narrows: a cost\","
                + " \"remedy\": null, \"details\": [], \"line\": \"" + A1.replace("\"", "\\\"") + "\"},\n"
                + "      {\"token\": \"opt-in\", \"severity\": \"narrows\", \"source\": \"replay\", \"sentence\": \"narrowLineOnlyChanges narrows: a cost\","
                + " \"remedy\": null, \"details\": [], \"line\": \"" + A2.replace("\"", "\\\"") + "\"}\n    ],\n"
                + "    \"questions\": " + q + "\n  }\n}\n";
        File file = new File(dir, "doctor.json");
        Files.write(file.toPath(), json.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static final class Scripted implements Wizard.Console {
        final Deque<String> answers;
        final List<String> prompts = new ArrayList<>();

        Scripted(String... answers) {
            this.answers = new ArrayDeque<>(Arrays.asList(answers));
        }

        @Override
        public String readLine(String prompt) {
            prompts.add(prompt);
            return answers.poll();
        }
    }

    private static String run(Wizard wizard, File file) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int exit = wizard.run(new String[] {"--interactive", file.getPath()}, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(OutputStream.nullOutputStream()));
        assertEquals(0, exit);
        return out.toString(StandardCharsets.UTF_8);
    }

    private static List<String> printedLines(String output) {
        List<String> lines = new ArrayList<>();
        boolean in = false;
        for (String line : output.split("\\R")) {
            if (line.equals("The lines to add:")) {
                in = true;
            } else if (in && line.startsWith("  ")) {
                lines.add(line.substring(2));
            } else {
                in = false;
            }
        }
        return lines;
    }

    @Test
    void everyCombinationOfAnswersGivesTheRecommendedLinesAndEachAnswersOwnLines(@TempDir File dir) throws IOException {
        File file = doctorJson(dir, true);
        for (boolean optimistic : new boolean[] {true, false}) {
            for (boolean budget : new boolean[] {true, false}) {
                String output = run(new Wizard(new Scripted(optimistic ? "y" : "n", budget ? "yes" : "no", "n")), file);

                List<String> expected = new ArrayList<>(List.of(A1, A2));
                if (optimistic) {
                    expected.add(OPTIMISTIC);
                }
                if (budget) {
                    expected.add(BUDGET);
                }
                assertEquals(expected, printedLines(output), output);
                assertTrue(output.contains("Nothing written."), output);
            }
        }
    }

    @Test
    void withoutATerminalTheQuestionsArePrintedAndNothingIsRead(@TempDir File dir) throws IOException {
        String output = run(new Wizard(null), doctorJson(dir, true));

        assertTrue(output.contains("No terminal is attached"), output);
        assertTrue(output.contains("would you accept 1 missed of 3 failures"), output);
        assertTrue(output.contains("yes: " + OPTIMISTIC), output);
        assertTrue(output.contains("no: nothing to add"), output);
        assertEquals(List.of(A1, A2), printedLines(output));
    }

    @Test
    void aFinalYesWritesOnlyThePrintedLinesToANewFile(@TempDir File dir) throws IOException {
        File target = new File(dir, "yoriwake-settings.txt");

        String output = run(new Wizard(new Scripted("n", "y", "y", target.getPath())), doctorJson(dir, true));

        assertEquals(List.of(A1, A2, BUDGET), Files.readAllLines(target.toPath()));
        assertEquals(printedLines(output), Files.readAllLines(target.toPath()));
    }

    @Test
    void aFinalNoWritesNothing(@TempDir File dir) throws IOException {
        Scripted console = new Scripted("y", "y", "n");

        run(new Wizard(console), doctorJson(dir, true));

        assertEquals(List.of("doctor.json"), Arrays.asList(dir.list()));
        assertFalse(console.prompts.stream().anyMatch(p -> p.startsWith("File")));
    }

    @Test
    void anExistingFileIsNeverOverwritten(@TempDir File dir) throws IOException {
        File script = new File(dir, "build.gradle.kts");
        Files.write(script.toPath(), "plugins { java }\n".getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        int exit = new Wizard(new Scripted("n", "n", "y", script.getPath()))
                .run(new String[] {"--interactive", doctorJson(dir, true).getPath()}, new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(OutputStream.nullOutputStream()));

        assertEquals(1, exit);
        assertEquals(List.of("plugins { java }"), Files.readAllLines(script.toPath()));
    }

    @Test
    void withoutQuestionsThereIsNothingToAskAndTheRecommendedLinesArePrinted(@TempDir File dir) throws IOException {
        Scripted console = new Scripted();

        String output = run(new Wizard(console), doctorJson(dir, false));

        assertTrue(output.contains("Nothing to ask."), output);
        assertEquals(List.of(A1, A2), printedLines(output));
        assertTrue(console.prompts.isEmpty());
    }

    private static int exit(Wizard wizard, String... args) {
        return wizard.run(args, new PrintStream(OutputStream.nullOutputStream()), new PrintStream(OutputStream.nullOutputStream()));
    }

    @Test
    void aWrongInvocationOrAFileWithoutAReplayAnswerFails(@TempDir File dir) throws IOException {
        File noReplay = new File(dir, "task-doctor.json");
        Files.write(noReplay.toPath(), "{\"version\": 3, \"findings\": []}".getBytes(StandardCharsets.UTF_8));

        assertEquals(2, exit(new Wizard(null)));
        assertEquals(2, exit(new Wizard(null), "--interactive"));
        assertEquals(1, exit(new Wizard(null), "--interactive", new File(dir, "missing.json").getPath()));
        assertEquals(1, exit(new Wizard(null), "--interactive", noReplay.getPath()));
    }

    @Test
    void anEndOfInputMidwayWritesNothing(@TempDir File dir) throws IOException {
        String output = run(new Wizard(new Scripted("y")), doctorJson(dir, true));

        assertTrue(output.contains("No answer; nothing written."), output);
        assertEquals(List.of("doctor.json"), Arrays.asList(dir.list()));
    }

    @Test
    void anAnswerOtherThanYesOrNoIsAskedAgain(@TempDir File dir) throws IOException {
        Scripted console = new Scripted("maybe", "y", "n", "n");

        String output = run(new Wizard(console), doctorJson(dir, true));

        assertTrue(output.contains("Answer y or n."), output);
        assertEquals(List.of(A1, A2, OPTIMISTIC), printedLines(output));
    }

    @Test
    void anEmptyFileNameWritesNothing(@TempDir File dir) throws IOException {
        String output = run(new Wizard(new Scripted("n", "n", "y", "  ")), doctorJson(dir, true));

        assertTrue(output.contains("Nothing written."), output);
        assertEquals(List.of("doctor.json"), Arrays.asList(dir.list()));
    }

    private static final String NODE = "yoriwake { pathIgnoreNodeStrict = true }";

    /** A map-root doctor.json with no question, one task-level and one build-level closing setting. */
    private static File closesJson(File dir, int version) throws IOException {
        String json = "{\n  \"version\": " + version + ",\n  \"replay\": {\"state\": \"no-table\", \"findings\": [],"
                + " \"recommended\": [], \"questions\": []},\n  \"closes\": [\n"
                + "    {\"token\": \"closes-gap\", \"severity\": \"info\", \"source\": \"static\","
                + " \"sentence\": \"pathIgnoreNodeStrict closes a gap: a node test is skipped\", \"remedy\": \"a cost\","
                + " \"details\": [\"web-ui/ is a Node project the defaults leave out\"], \"line\": \"" + NODE.replace("\"", "\\\"") + "\","
                + " \"setting\": \"pathIgnoreNodeStrict\", \"gap\": \"node-script-reads\"},\n"
                + "    {\"token\": \"closes-gap\", \"severity\": \"info\", \"source\": \"static\","
                + " \"sentence\": \"trustedMaps closes a gap: a crafted map\", \"remedy\": \"a trusted list\","
                + " \"details\": [\"ci.yml restores the map on pull requests with no trusted list\"], \"line\": null,"
                + " \"setting\": \"trustedMaps\", \"gap\": \"restored-map-unvetted\"}\n  ]\n}\n";
        File file = new File(dir, "doctor.json");
        Files.write(file.toPath(), json.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    @Test
    void aGapIsOfferedAndItsLineAddedOnYes(@TempDir File dir) throws IOException {
        Scripted console = new Scripted("y", "n");

        String output = run(new Wizard(console), closesJson(dir, 3));

        assertTrue(console.prompts.get(0).startsWith("Close this gap? pathIgnoreNodeStrict closes a gap"), console.prompts.toString());
        assertTrue(output.contains("A setting that closes a gap: trustedMaps closes a gap"), output);
        assertTrue(output.contains("a trusted list"), output);
        assertEquals(List.of(NODE), printedLines(output));
    }

    @Test
    void aGapDeclinedAddsNoLine(@TempDir File dir) throws IOException {
        String output = run(new Wizard(new Scripted("n")), closesJson(dir, 3));

        assertTrue(output.contains("No line to add"), output);
    }

    @Test
    void withoutATerminalEveryGapIsListed(@TempDir File dir) throws IOException {
        String output = run(new Wizard(null), closesJson(dir, 3));

        assertTrue(output.contains("pathIgnoreNodeStrict closes a gap") && output.contains("trustedMaps closes a gap"), output);
        assertTrue(output.contains("line: " + NODE), output);
        assertFalse(output.contains("The questions"), output);
    }

    private static final String NESTED = "yoriwake { pathIgnoreDefaults = false }";
    private static final String STRICT = "yoriwake.strict=true";

    /** [closesJson] with a second covered setting, and the root's `strict` covering both. */
    private static File strictJson(File dir) throws IOException {
        String json = new String(Files.readAllBytes(closesJson(dir, 3).toPath()), StandardCharsets.UTF_8)
                .replace("\n  ]\n}\n", ",\n    {\"token\": \"closes-gap\", \"severity\": \"info\", \"source\": \"static\","
                        + " \"sentence\": \"pathIgnoreDefaults closes a gap: a nested build\", \"remedy\": \"a cost\","
                        + " \"details\": [], \"line\": \"" + NESTED.replace("\"", "\\\"") + "\","
                        + " \"setting\": \"pathIgnoreDefaults\", \"gap\": \"nested-build-run\"}\n  ],\n"
                        + "  \"strict\": {\"line\": \"" + STRICT + "\", \"place\": \"the root gradle.properties\", \"covers\": [\"pathIgnoreNodeStrict\", \"pathIgnoreDefaults\"]}\n}\n");
        File file = new File(dir, "doctor.json");
        Files.write(file.toPath(), json.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    @Test
    void strictIsAskedFirstAndAYesSkipsTheSettingsItCovers(@TempDir File dir) throws IOException {
        Scripted console = new Scripted("y", "n");

        String output = run(new Wizard(console), strictJson(dir));

        assertTrue(console.prompts.get(0).startsWith("Turn on strict?"), console.prompts.toString());
        assertTrue(output.contains("It turns on pathIgnoreNodeStrict, pathIgnoreDefaults where the build does not set them itself"), output);
        assertTrue(output.contains("Its line goes in the root gradle.properties"), output);
        assertFalse(console.prompts.stream().anyMatch(p -> p.startsWith("Close this gap?")), console.prompts.toString());
        assertTrue(output.contains("strict turns on pathIgnoreDefaults unless the build sets it itself"), output);
        assertTrue(output.contains("A setting that closes a gap: trustedMaps closes a gap"), output);
        assertEquals(List.of(STRICT), printedLines(output));
    }

    @Test
    void aNoToStrictAsksEachSettingItCovers(@TempDir File dir) throws IOException {
        Scripted console = new Scripted("n", "y", "n", "n");

        String output = run(new Wizard(console), strictJson(dir));

        assertTrue(console.prompts.get(1).startsWith("Close this gap? pathIgnoreNodeStrict"), console.prompts.toString());
        assertTrue(console.prompts.get(2).startsWith("Close this gap? pathIgnoreDefaults"), console.prompts.toString());
        assertEquals(List.of(NODE), printedLines(output));
    }

    @Test
    void withoutATerminalStrictIsListedFirst(@TempDir File dir) throws IOException {
        String output = run(new Wizard(null), strictJson(dir));

        int strict = output.indexOf("One line, in the root gradle.properties, turns on every setting that closes a known gap");
        assertTrue(strict >= 0 && strict < output.indexOf("pathIgnoreNodeStrict closes a gap") && output.contains(STRICT), output);
    }

    @Test
    void anotherReleasesFileIsRefused(@TempDir File dir) throws IOException {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit = new Wizard(null).run(new String[] {"--interactive", closesJson(dir, 2).getPath()},
                new PrintStream(OutputStream.nullOutputStream()), new PrintStream(err, true, StandardCharsets.UTF_8));

        assertEquals(1, exit);
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("run the doctor of this release again"));
    }

    @Test
    void aGapsHistoryIsPrintedBeforeItsQuestion(@TempDir File dir) throws IOException {
        File file = closesJson(dir, 3);
        String json = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).replace(
                "\"gap\": \"node-script-reads\"}",
                "\"gap\": \"node-script-reads\", \"history\": {\"advice\": \"enable\","
                        + " \"lines\": [\"came up in 2 of 6 commits (last 6 commits)\", \"advice: enable: it came up\"]}}");
        Files.write(file.toPath(), json.getBytes(StandardCharsets.UTF_8));
        Scripted console = new Scripted("n");

        String output = run(new Wizard(console), file);

        int history = output.indexOf("  history: came up in 2 of 6 commits (last 6 commits)");
        assertTrue(history >= 0, output);
        assertTrue(output.contains("  history: advice: enable: it came up"), output);
        assertTrue(console.prompts.get(0).startsWith("Close this gap?"), console.prompts.toString());
    }

    @Test
    void aListedGapsHistoryIsPrintedWithoutATerminal(@TempDir File dir) throws IOException {
        File file = closesJson(dir, 3);
        String json = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).replace(
                "\"gap\": \"restored-map-unvetted\"}",
                "\"gap\": \"restored-map-unvetted\", \"history\": {\"lines\": [\"not checked per commit: restored maps\"]}}");
        Files.write(file.toPath(), json.getBytes(StandardCharsets.UTF_8));

        String output = run(new Wizard(null), file);

        assertTrue(output.contains("  history: not checked per commit: restored maps"), output);
    }

    @Test
    void strictsHistoryIsPrintedBeforeItsQuestion(@TempDir File dir) throws IOException {
        File file = strictJson(dir);
        String json = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)
                .replace("\"place\": ", "\"history\": \"history: the gaps it closes came up 3 times in 6 commits\", \"place\": ");
        Files.write(file.toPath(), json.getBytes(StandardCharsets.UTF_8));
        Scripted console = new Scripted("y", "n");

        String output = run(new Wizard(console), file);

        assertTrue(output.contains("  history: the gaps it closes came up 3 times in 6 commits"), output);
        assertTrue(console.prompts.get(0).startsWith("Turn on strict?"), console.prompts.toString());
    }
}
