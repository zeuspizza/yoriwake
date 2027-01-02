package io.github.zeuspizza.yoriwake.mcp;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The modules a done check found changed while the Maven profile that adds them was off. It remembers their
 * files until a check that built them says yes: the check's own run records the other modules' maps anew,
 * after which the maps' commits no longer tell that nothing tested this one.
 */
final class UnbuiltModules {

    static final String FILE = "unbuilt-modules.json";

    /** What is known of one module; its files are told by {@link ModuleFiles#digest}. */
    private static final class Entry {
        /** The commits it was found changed against, and as which it is unchanged; none once it was tested, or where nothing told. */
        final Set<String> since = new TreeSet<>();
        /** Its files each time a check found them untested, and no later check tested them. */
        final Set<String> untested = new TreeSet<>();
        /** Its files each time a check that built it said yes. */
        final Set<String> tested = new TreeSet<>();
        /** Its build directories, which the build names only while it builds the module. */
        final Set<String> output = new TreeSet<>();

        private Map<String, Set<String>> fields() {
            return Map.of("since", since, "untested", untested, "tested", tested, "buildOutput", output);
        }

        Map<String, Object> structured() {
            Map<String, Object> structured = new TreeMap<>();
            fields().forEach((name, values) -> structured.put(name, new ArrayList<>(values)));
            return structured;
        }

        /** Null when {@code value} is not what {@link #structured} gives. */
        static Entry read(Object value) {
            Entry entry = new Entry();
            for (Map.Entry<String, Set<String>> field : entry.fields().entrySet()) {
                Object values = value instanceof Map ? ((Map<?, ?>) value).get(field.getKey()) : null;
                if (!(values instanceof List) || !((List<?>) values).stream().allMatch(String.class::isInstance)) {
                    return null;
                }
                ((List<?>) values).forEach(each -> field.getValue().add((String) each));
            }
            return entry;
        }
    }

    private final File file;
    private final Map<String, Entry> entries = new TreeMap<>();
    /** The files of the modules this build builds, as they were before its tests ran. */
    private final Map<String, Set<String>> building = new HashMap<>();
    private String written;

    private UnbuiltModules(File file) {
        this.file = file;
    }

    /** What earlier checks left in {@code directory}. Refused where it cannot be read, as it may name a module. */
    static UnbuiltModules in(File directory) throws BuildQuery.Failure {
        UnbuiltModules modules = new UnbuiltModules(new File(directory, FILE));
        if (modules.file.exists()) {
            Map<String, Object> kept = StoredTree.readFile(modules.file);
            if (kept == null || !(kept.get("modules") instanceof Map)) {
                throw unreadable(modules.file);
            }
            for (Map.Entry<?, ?> each : ((Map<?, ?>) kept.get("modules")).entrySet()) {
                Entry entry = Entry.read(each.getValue());
                if (entry == null) {
                    throw unreadable(modules.file);
                }
                modules.entries.put(String.valueOf(each.getKey()), entry);
            }
        }
        modules.written = Json.write(modules.structured());
        return modules;
    }

    private static BuildQuery.Failure unreadable(File file) {
        return new BuildQuery.Failure("the modules earlier checks found untested cannot be read from " + file);
    }

    /**
     * Sorts those of {@code asked}'s unbuilt modules that no test ran for since they changed into
     * {@link BuildQuery.Answers#changedUnbuilt} and {@link BuildQuery.Answers#unknownUnbuilt}, and writes them
     * down. {@code now} are the files below {@code root}, {@code mapCommits} the commits the maps were recorded
     * at. To be called before the tests run: a run that is killed may have moved those commits already.
     */
    void judge(File root, TreeState now, BuildQuery.Answers asked, Set<String> mapCommits) throws IOException, BuildQuery.Failure {
        if (asked.profileModules.isEmpty() && entries.isEmpty()) {
            return;
        }
        ModuleFiles files = new ModuleFiles(root);
        Set<File> built = new HashSet<>();
        for (String directory : asked.directories) {
            built.add(new File(directory).getCanonicalFile());
        }
        for (Map.Entry<String, Entry> each : entries.entrySet()) {
            String module = each.getKey();
            if (!asked.profileModules.contains(module) && built.contains(new File(root, module).getCanonicalFile())) {
                building.put(module, tested(root, module, asked, files));
            }
        }

        Comparison compared = new Comparison(root, now, asked, mapCommits, built);
        for (String module : asked.profileModules) {
            String at = compared.at.get(module);
            Entry entry = entries.get(module);
            if (entry != null) {
                String content = files.digest(at, output(asked, entry));
                if (entry.tested.contains(content)) {
                    continue;
                }
                if (!entry.untested.contains(content)) {
                    // Undone, so it is as it was before anybody found it changed; not by a change of this branch's own.
                    if (!entry.since.isEmpty() && compared.changedAgainst(at, entry.since).isEmpty() && compared.changedAgainst(at, compared.bases.commits).isEmpty()) {
                        continue;
                    }
                    // Other files than those found untested, and the default branch's: judged as if it were the first time.
                    if (compared.published(at)) {
                        entry = null;
                    }
                }
                if (entry != null) {
                    entry.untested.add(content);
                    (entry.since.isEmpty() && entry.tested.isEmpty() ? asked.unknownUnbuilt : asked.changedUnbuilt).add(module);
                    continue;
                }
            }
            Set<String> against = compared.changedAgainst(at, compared.commits);
            boolean changed = !against.isEmpty() || compared.edited.contains(at);
            if (!changed && !compared.nothingTells()) {
                continue;
            }
            (changed ? asked.changedUnbuilt : asked.unknownUnbuilt).add(module);
            // A change pulled from the default branch is not remembered: it is a no only until every map is newer.
            if (!compared.published(at)) {
                Entry found = entries.computeIfAbsent(module, name -> new Entry());
                found.since.addAll(against);
                found.untested.add(files.digest(at, output(asked, found)));
            }
        }
        try {
            write();
        } catch (IOException unwritten) {
            throw new BuildQuery.Failure("the modules whose tests do not run could not be written to " + file + ": " + unwritten.getMessage());
        }
    }

    /** What the modules are compared with, each commit once for all of them. */
    private static final class Comparison {
        private final File root;
        private final TreeState now;
        final TreeState.Bases bases;
        private final boolean mapped;
        private final Map<String, Set<String>> changedSince = new HashMap<>();
        final Set<String> commits;
        /** Those with a change that is not committed. */
        final Set<String> edited;
        /** Where each module's files are. */
        final Map<String, String> at = new TreeMap<>();

        Comparison(File root, TreeState now, BuildQuery.Answers asked, Set<String> mapCommits, Set<File> built) throws IOException {
            this.root = root;
            this.now = now;
            for (String module : asked.profileModules) {
                at.put(module, built.contains(new File(root, directoryOf(root, module)).getCanonicalFile()) ? module : directoryOf(root, module));
            }
            bases = at.isEmpty() ? new TreeState.Bases(Set.of(), true) : TreeState.basesOf(root);
            mapped = !mapCommits.isEmpty();
            commits = new TreeSet<>(mapCommits);
            commits.addAll(bases.commits);
            edited = now.changedIn(root, at.values(), List.of());
        }

        Set<String> changedAgainst(String place, Set<String> commits) throws IOException {
            Set<String> against = new TreeSet<>();
            for (String commit : commits) {
                Set<String> changed = changedSince.get(commit);
                if (changed == null) {
                    changed = now.changedIn(root, at.values(), Set.of(commit));
                    changedSince.put(commit, changed);
                }
                if (changed.contains(place)) {
                    against.add(commit);
                }
            }
            return against;
        }

        /** Whether it is as on every remote's default branch where this branch left it. */
        boolean published(String place) throws IOException {
            return bases.complete && !bases.commits.isEmpty() && changedAgainst(place, bases.commits).isEmpty();
        }

        boolean nothingTells() {
            return !mapped && (bases.commits.isEmpty() || !bases.complete);
        }
    }

    /** After a yes: the files this build's tests ran on are tested. */
    void settle() throws IOException {
        building.forEach((module, files) -> {
            Entry entry = entries.get(module);
            entry.since.clear();
            entry.untested.removeAll(files);
            entry.tested.addAll(files);
        });
        write();
    }

    /** The module's files, and those it is told by where another module has its directory. */
    private Set<String> tested(File root, String module, BuildQuery.Answers asked, ModuleFiles files) throws IOException {
        Entry entry = entries.get(module);
        String directory = directoryOf(root, module);
        entry.output.clear();
        asked.buildOutput.stream().filter(each -> each.startsWith(directory + "/")).forEach(entry.output::add);
        Set<String> tested = new TreeSet<>();
        tested.add(files.digest(directory, entry.output));
        tested.add(files.digest(module, entry.output));
        return tested;
    }

    /** A module may be named by its POM file; one beside the root's is told by that file alone. */
    private static String directoryOf(File root, String module) {
        int slash = module.lastIndexOf('/');
        return slash > 0 && new File(root, module).isFile() ? module.substring(0, slash) : module;
    }

    private static Set<String> output(BuildQuery.Answers asked, Entry entry) {
        Set<String> output = new TreeSet<>(asked.buildOutput);
        output.addAll(entry.output);
        return output;
    }

    private Map<String, Object> structured() {
        Map<String, Object> modules = new TreeMap<>();
        entries.forEach((module, entry) -> modules.put(module, entry.structured()));
        return BuildQuery.map("version", 1, "modules", modules);
    }

    private void write() throws IOException {
        String text = Json.write(structured());
        if (!text.equals(written)) {
            StoredTree.write(file, structured());
            written = text;
        }
    }
}
