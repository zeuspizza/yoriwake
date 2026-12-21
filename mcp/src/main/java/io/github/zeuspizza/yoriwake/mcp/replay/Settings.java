package io.github.zeuspizza.yoriwake.mcp.replay;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/**
 * The settings a per-setting replay measures: the plugin's own catalog, as {@code yoriwakeReplay}
 * passes it (each setting judged for this build or not, with why), narrowed to those asked for.
 * Every catalog setting ends up either measured or listed with its reason, never left out.
 */
final class Settings {

    /**
     * How a setting is measured: decided from the walk's maps, from a map of its own, or listed only;
     * a setting that closes a gap is decided from the walk's maps at its closing value, alone.
     */
    enum Kind { SELECTION, RECORDING, LISTED, CLOSING }

    static final String OPTIMISTIC = "optimistic";
    static final String BUDGET = "isolatedCaptureBudget";
    static final String DEFAULT_BUDGET = "2x";
    static final String DEFAULT = "default";
    static final String NOT_REQUESTED = "not requested";

    /** One setting: measured when {@link #reason} is null. */
    static final class Setting {
        final String name;
        final Kind kind;
        final String reason;

        Setting(String name, Kind kind, String reason) {
            this.name = name;
            this.kind = kind;
            this.reason = reason;
        }

        boolean measured() {
            return reason == null;
        }

        /** The {@code -P} flags a recording-time setting records with. */
        List<String> flags() {
            int value = name.indexOf('=');
            return List.of(value < 0 ? "-Pyoriwake." + name : "-Pyoriwake." + name.substring(0, value) + "=" + name.substring(value + 1));
        }
    }

    final List<Setting> all;

    private Settings(List<Setting> all) {
        this.all = all;
    }

    /**
     * The catalog in {@code catalog} ({@code name \t selection|recording|closing|listed \t judged \t reason}
     * per line), narrowed to {@code request} ({@code a,b,isolatedCaptureBudget=3x}; null for every
     * setting, the budget at 2x). A name the catalog does not hold is refused.
     */
    static Settings read(File catalog, String request) throws IOException {
        Map<String, String[]> entries = new LinkedHashMap<>();
        for (String line : Files.readAllLines(catalog.toPath(), StandardCharsets.UTF_8)) {
            String[] fields = line.split("\t", -1);
            if (fields.length >= 4 && !fields[0].isEmpty()) {
                entries.put(fields[0], fields);
            }
        }
        Map<String, List<String>> asked = new LinkedHashMap<>();
        if (request == null) {
            entries.keySet().forEach(name -> asked.put(name, new ArrayList<>(BUDGET.equals(name) ? List.of(DEFAULT_BUDGET) : List.of())));
        } else {
            for (String part : request.split(",")) {
                String one = part.trim();
                if (one.isEmpty()) {
                    continue;
                }
                int eq = one.indexOf('=');
                String name = eq < 0 ? one : one.substring(0, eq);
                if (!entries.containsKey(name)) {
                    throw new IllegalArgumentException(name + " is not in this plugin version's settings: " + String.join(", ", entries.keySet()));
                }
                List<String> values = asked.computeIfAbsent(name, n -> new ArrayList<>());
                if (eq >= 0) {
                    if (!BUDGET.equals(name)) {
                        throw new IllegalArgumentException(name + " takes no value");
                    }
                    values.add(budget(one.substring(eq + 1)));
                } else if (BUDGET.equals(name)) {
                    values.add(DEFAULT_BUDGET);
                }
            }
        }
        List<Setting> all = new ArrayList<>();
        for (String[] entry : entries.values()) {
            String name = entry[0];
            Kind kind = Kind.valueOf(entry[1].toUpperCase(Locale.ROOT));
            String reason = kind == Kind.LISTED || !"true".equals(entry[2]) ? entry[3] : asked.containsKey(name) ? null : NOT_REQUESTED;
            List<String> values = asked.getOrDefault(name, List.of());
            if (BUDGET.equals(name) && !values.isEmpty()) {
                for (String value : new TreeSet<>(values)) {
                    all.add(new Setting(name + "=" + value, kind, reason));
                }
            } else {
                all.add(new Setting(name, kind, reason));
            }
        }
        return new Settings(all);
    }

    /** {@code 2}, {@code 2x} or {@code 1.5X} as {@code 2x} or {@code 1.5x}; more than 1, as the plugin takes it. */
    static String budget(String value) {
        String trimmed = value.trim().toLowerCase(Locale.ROOT);
        double parsed;
        try {
            parsed = Double.parseDouble(trimmed.endsWith("x") ? trimmed.substring(0, trimmed.length() - 1) : trimmed);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(value + " is not a budget: pass how many times a shared recording, such as 2x");
        }
        if (!(parsed > 1.0) || Double.isInfinite(parsed)) {
            throw new IllegalArgumentException(value + " is not a budget above 1x, which would record as the default does");
        }
        return (parsed == Math.floor(parsed) ? String.valueOf((long) parsed) : String.valueOf(parsed)) + "x";
    }

    List<Setting> measured(Kind kind) {
        List<Setting> measured = new ArrayList<>();
        all.stream().filter(s -> s.kind == kind && s.measured()).forEach(measured::add);
        return measured;
    }

    /** The measured selection-time flags a combined row may set: every one but optimistic, a bypass mode. */
    List<String> combinable() {
        List<String> flags = new ArrayList<>();
        measured(Kind.SELECTION).stream().map(s -> s.name).filter(n -> !OPTIMISTIC.equals(n)).forEach(flags::add);
        return flags;
    }

    /**
     * What the walk's query decides at every commit: the default, each measured selection-time
     * setting, and every set of the combinable ones, so a combined row can be picked at the end;
     * then each setting that closes a gap, alone.
     */
    List<String> walkVariants() {
        List<String> variants = mapVariants();
        if (measured(Kind.SELECTION).stream().anyMatch(s -> OPTIMISTIC.equals(s.name))) {
            variants.add(1, OPTIMISTIC);
        }
        measured(Kind.CLOSING).forEach(s -> variants.add(s.name));
        return variants;
    }

    /** What a query of a map recorded once decides: the default and every set of the combinable flags. */
    List<String> mapVariants() {
        List<String> flags = combinable();
        List<String> variants = new ArrayList<>();
        variants.add(DEFAULT);
        for (int mask = 1; mask < (1 << flags.size()); mask++) {
            List<String> set = new ArrayList<>();
            for (int i = 0; i < flags.size(); i++) {
                if ((mask & (1 << i)) != 0) {
                    set.add(flags.get(i));
                }
            }
            variants.add(variant(set));
        }
        return variants;
    }

    /** A set of flags by its name: sorted and joined by {@code +}, or {@code default} when empty. */
    static String variant(Collection<String> flags) {
        return flags.isEmpty() ? DEFAULT : String.join("+", new TreeSet<>(flags));
    }

    /** A variant's name as a query wrote it, in this class's spelling. */
    static String normalized(String name) {
        return DEFAULT.equals(name) ? name : variant(List.of(name.split("\\+")));
    }
}
