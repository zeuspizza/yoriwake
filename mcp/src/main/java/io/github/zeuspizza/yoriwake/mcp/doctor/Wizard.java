package io.github.zeuspizza.yoriwake.mcp.doctor;

import io.github.zeuspizza.yoriwake.mcp.Entry;
import io.github.zeuspizza.yoriwake.mcp.Json;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * `doctor --interactive`: asks the questions `yoriwakeDoctor` left open, then whether to add each
 * setting that closes a gap, one at a time, and prints the configuration the answers give. Every
 * configuration line comes from {@code doctor.json} as the doctor wrote it: the recommended lines,
 * then each answer's lines, so it can recommend nothing the printed form does not. It writes only to
 * a new file the user names, after a final yes.
 */
public final class Wizard implements Entry {

    /** Where answers come from; null when no terminal is attached. */
    public interface Console {
        /** The line typed after {@code prompt}, or null at the end of input. */
        String readLine(String prompt);
    }

    /** The root {@code doctor.json}'s version this wizard reads; the doctor's {@code PAYLOAD_VERSION}. */
    static final int PAYLOAD_VERSION = 2;

    private final Console console;

    /** On the process's terminal, when it has one. */
    public Wizard() {
        this(System.console() == null ? null : prompt -> System.console().readLine("%s", prompt));
    }

    Wizard(Console console) {
        this.console = console;
    }

    @Override
    public String name() {
        return "doctor";
    }

    @Override
    public String summary() {
        return "Asks the questions yoriwakeDoctor left open and prints the settings the answers give.";
    }

    @Override
    public int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length != 2 || !"--interactive".equals(args[0])) {
            err.println("Usage: doctor --interactive <the doctor.json yoriwakeDoctor wrote in the map root>");
            return 2;
        }
        File file = new File(args[1]);
        Map<?, ?> root;
        Map<?, ?> replay;
        try {
            Object json = Json.parse(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            root = json instanceof Map ? (Map<?, ?>) json : null;
            replay = root != null && root.get("replay") instanceof Map ? (Map<?, ?>) root.get("replay") : null;
        } catch (IOException | RuntimeException e) {
            err.println("[yoriwake] doctor: could not read " + file + ": " + e.getMessage());
            return 1;
        }
        Object version = root == null ? null : root.get("version");
        if (root != null && !(version instanceof Number && ((Number) version).intValue() == PAYLOAD_VERSION)) {
            err.println("[yoriwake] doctor: " + file + " was written by another release (version " + version
                + "); run the doctor of this release again");
            return 1;
        }
        if (replay == null) {
            err.println("[yoriwake] doctor: " + file + " holds no replay answer; run ./gradlew yoriwakeDoctor first");
            return 1;
        }
        List<String> recommended = new ArrayList<>();
        for (Object finding : list(replay.get("recommended"))) {
            Map<?, ?> f = (Map<?, ?>) finding;
            if (f.get("sentence") instanceof String) {
                out.println(f.get("sentence"));
            }
            if (f.get("line") instanceof String) {
                recommended.add((String) f.get("line"));
            }
        }
        List<Object> questions = list(replay.get("questions"));
        List<Map<?, ?>> closes = new ArrayList<>();
        for (Object c : list(root.get("closes"))) {
            if (c instanceof Map) {
                closes.add((Map<?, ?>) c);
            }
        }
        // The one line that turns on every setting it covers, asked before them; absent in a file without one.
        Map<?, ?> strict = root.get("strict") instanceof Map ? (Map<?, ?>) root.get("strict") : null;
        String strictLine = strict != null && strict.get("line") instanceof String ? (String) strict.get("line") : null;
        List<String> covers = strictLine == null ? new ArrayList<>() : strings(strict.get("covers"));
        String strictPlace = strict != null && strict.get("place") instanceof String ? (String) strict.get("place") : "the build";
        String strictTurnsOn = "It turns on " + String.join(", ", covers) + " where the build does not set them itself, and"
                + " every other setting that closes a known gap, each at its cost, later releases' included";
        boolean closable = closes.stream().anyMatch(c -> c.get("line") instanceof String);
        if (questions.isEmpty() && !closable) {
            out.println("Nothing to ask.");
            closes.forEach(c -> listed(out, c));
            print(out, recommended);
            return 0;
        }
        if (console == null) {
            out.println(questions.isEmpty() ? "No terminal is attached, so nothing is asked."
                    : "No terminal is attached, so nothing is asked. The questions, with what each answer adds:");
            for (Object q : questions) {
                Map<?, ?> question = (Map<?, ?>) q;
                out.println("  " + question.get("question"));
                out.println("    yes: " + joined(strings(question.get("yes"))));
                out.println("    no: " + joined(strings(question.get("no"))));
            }
            if (strictLine != null) {
                out.println("One line, in " + strictPlace + ", turns on every setting that closes a known gap: " + strictLine);
                out.println("  " + strictTurnsOn + ".");
            }
            closes.forEach(c -> listed(out, c));
            print(out, recommended);
            return 0;
        }
        List<String> configuration = new ArrayList<>(recommended);
        for (Object q : questions) {
            Map<?, ?> question = (Map<?, ?>) q;
            Boolean yes = ask(question.get("question") + " [y/n] ", out);
            if (yes == null) {
                out.println("No answer; nothing written.");
                return 0;
            }
            configuration.addAll(strings(question.get(yes ? "yes" : "no")));
        }
        boolean strictOn = false;
        if (strictLine != null) {
            out.println(strictTurnsOn + ". Its line goes in " + strictPlace + ".");
            if (strict.get("history") instanceof String) {
                out.println("  " + strict.get("history"));
            }
            Boolean yes = ask("Turn on strict? [y/n] ", out);
            if (yes == null) {
                out.println("No answer; nothing written.");
                return 0;
            }
            if (yes) {
                configuration.add(strictLine);
                strictOn = true;
            }
        }
        for (Map<?, ?> c : closes) {
            if (strictOn && covers.contains(c.get("setting"))) {
                // strict leaves a value the build sets itself alone: say so rather than ask again.
                out.println("strict turns on " + c.get("setting") + " unless the build sets it itself; if it does, remove that.");
                continue;
            }
            if (!(c.get("line") instanceof String)) {
                listed(out, c);
                continue;
            }
            for (String detail : strings(c.get("details"))) {
                out.println("  " + detail);
            }
            if (c.get("remedy") instanceof String) {
                out.println("  costs: " + c.get("remedy"));
            }
            history(out, c);
            Boolean yes = ask("Close this gap? " + c.get("sentence") + " [y/n] ", out);
            if (yes == null) {
                out.println("No answer; nothing written.");
                return 0;
            }
            if (yes) {
                configuration.add((String) c.get("line"));
            }
        }
        print(out, configuration);
        if (configuration.isEmpty()) {
            return 0;
        }
        Boolean write = ask("Write these lines to a file? [y/n] ", out);
        if (write == null || !write) {
            out.println("Nothing written.");
            return 0;
        }
        String name = console.readLine("File (a new one; your build script is never edited): ");
        if (name == null || name.trim().isEmpty()) {
            out.println("Nothing written.");
            return 0;
        }
        File target = new File(name.trim());
        if (target.exists()) {
            out.println(target + " exists; nothing written. Name a new file.");
            return 1;
        }
        try {
            Files.write(target.toPath(), (String.join("\n", configuration) + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            err.println("[yoriwake] doctor: could not write " + target + ": " + e.getMessage());
            return 1;
        }
        out.println("Written to " + target + ".");
        return 0;
    }

    /** True for yes, false for no, null at the end of input; asks again on anything else. */
    private Boolean ask(String prompt, PrintStream out) {
        while (true) {
            String answer = console.readLine(prompt);
            if (answer == null) {
                return null;
            }
            String a = answer.trim().toLowerCase(Locale.ROOT);
            if (a.equals("y") || a.equals("yes")) {
                return true;
            }
            if (a.equals("n") || a.equals("no")) {
                return false;
            }
            out.println("Answer y or n.");
        }
    }

    /** A closing setting the wizard does not ask about: its sentence, evidence and what to do, adding no line. */
    private static void listed(PrintStream out, Map<?, ?> c) {
        out.println("A setting that closes a gap: " + c.get("sentence"));
        for (String detail : strings(c.get("details"))) {
            out.println("  " + detail);
        }
        if (c.get("remedy") instanceof String) {
            out.println("  costs: " + c.get("remedy"));
        }
        history(out, c);
        if (c.get("line") instanceof String) {
            out.println("  line: " + c.get("line"));
        }
    }

    /** A close's history from {@code --gap-history}, when the doctor gave one: how often its case came up, what it costs. */
    private static void history(PrintStream out, Map<?, ?> c) {
        if (c.get("history") instanceof Map) {
            for (String line : strings(((Map<?, ?>) c.get("history")).get("lines"))) {
                out.println("  history: " + line);
            }
        }
    }

    private static void print(PrintStream out, List<String> lines) {
        if (lines.isEmpty()) {
            out.println("No line to add: keep the defaults.");
            return;
        }
        out.println("The lines to add:");
        lines.forEach(line -> out.println("  " + line));
    }

    private static String joined(List<String> lines) {
        return lines.isEmpty() ? "nothing to add" : String.join("; ", lines);
    }

    private static List<Object> list(Object value) {
        return value instanceof List ? new ArrayList<>((List<?>) value) : new ArrayList<>();
    }

    private static List<String> strings(Object value) {
        List<String> strings = new ArrayList<>();
        for (Object o : list(value)) {
            if (o instanceof String) {
                strings.add((String) o);
            }
        }
        return strings;
    }
}
