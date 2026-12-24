package io.github.zeuspizza.yoriwake.agent.select;

import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.COVERAGE_FILE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.EFFECTIVE_SCOPE_FILE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.FIRST_TOUCH_FILE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.LOADED_FILE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.LOADED_PROVENANCE_FILE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.LOADED_SCOPE_FILE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.MAP_SCHEMA_VERSION;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.MAP_SCHEMA_VERSION_FILE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.NAMED_TOUCH_FILE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.POSITIONS_FILE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RAW_DIR;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.SCOPE_FILE;

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import io.github.zeuspizza.yoriwake.agent.contract.Tsv;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Reads the decoded coverage map from inside the test JVM.
 *
 * <p>Plain text because the host's test JVM has no {@code org.jacoco.core}; the plugin decodes on
 * the daemon side.
 *
 * <p>Every failure is reported as unusable, never as an empty map: an empty map would mean "no test
 * covers anything" and select nothing, while unusable means "unknown" and runs everything.
 */
public final class MapReader {

    private MapReader() {}

    /** One test's entry in the map. */
    public static final class Entry {
        private final String testId;
        private final String outcome;
        private final long durationNanos;
        private final Set<String> coveredClasses;

        Entry(String testId, String outcome, long durationNanos, Set<String> coveredClasses) {
            this.testId = testId;
            this.outcome = outcome;
            this.durationNanos = durationNanos;
            this.coveredClasses = coveredClasses;
        }

        public String testId() {
            return testId;
        }

        public String outcome() {
            return outcome;
        }

        public long durationNanos() {
            return durationNanos;
        }

        public Set<String> coveredClasses() {
            return coveredClasses;
        }
    }

    /** Where a record ran: an opaque id for one test JVM, and the record's sequence in it. */
    public static final class Position {
        private final String jvm;
        private final int sequence;

        Position(String jvm, int sequence) {
            this.jvm = jvm;
            this.sequence = sequence;
        }

        public String jvm() {
            return jvm;
        }

        public int sequence() {
            return sequence;
        }
    }

    /** The first sequence at or before which a JVM loaded, read or executed a class. */
    public static final class FirstTouch {
        private final String jvm;
        private final int sequence;
        private final String className;

        FirstTouch(String jvm, int sequence, String className) {
            this.jvm = jvm;
            this.sequence = sequence;
            this.className = className;
        }

        public String jvm() {
            return jvm;
        }

        public int sequence() {
            return sequence;
        }

        /** A binary class name, or {@code *} for every class. */
        public String className() {
            return className;
        }
    }

    /**
     * Touch rows held as three ints each, their JVM ids and names shared. The touch files hold a
     * row per class per JVM, millions in a map captured one class per JVM, while only a few
     * thousand names recur: a {@link FirstTouch} per row did not fit a test JVM's heap.
     */
    static final class Touches extends AbstractList<FirstTouch> {
        private final List<String> names = new ArrayList<>();
        private final Map<String, Integer> indexes = new HashMap<>();
        private int[] rows = new int[3 * 1024];
        private int size;

        void add(String jvm, int sequence, String className) {
            if (3 * size + 3 > rows.length) {
                rows = Arrays.copyOf(rows, rows.length * 2);
            }
            rows[3 * size] = indexOf(jvm);
            rows[3 * size + 1] = sequence;
            rows[3 * size + 2] = indexOf(className);
            size++;
        }

        /** These touches with each class name as {@code spelled} gives it, sharing the rows: a map can hold millions. */
        Touches renamed(UnaryOperator<String> spelled) {
            Touches copy = new Touches();
            for (String name : names) {
                copy.names.add(spelled.apply(name));
            }
            copy.rows = rows;
            copy.size = size;
            return copy;
        }

        private int indexOf(String name) {
            Integer index = indexes.get(name);
            if (index == null) {
                index = names.size();
                names.add(name);
                indexes.put(name, index);
            }
            return index;
        }

        @Override
        public FirstTouch get(int index) {
            if (index < 0 || index >= size) {
                throw new IndexOutOfBoundsException("touch " + index + " of " + size);
            }
            return new FirstTouch(names.get(rows[3 * index]), rows[3 * index + 1], names.get(rows[3 * index + 2]));
        }

        @Override
        public int size() {
            return size;
        }
    }

    /**
     * The non-class files beneath the root each JVM read, from {@link
     * AgentContract#RESOURCE_TOUCH_FILE}: the first sequence at or before which each was read by
     * anything but the JDK's class loader, and which JVMs recorded their reads at all.
     */
    public static final class ResourceReads {
        private final Set<String> recorded;
        private final Set<String> sources;
        private final List<FirstTouch> reads;

        ResourceReads(Set<String> recorded, Set<String> sources, List<FirstTouch> reads) {
            this.recorded = recorded;
            this.sources = sources;
            this.reads = reads;
        }

        /** Whether this JVM's recorded reads include the source files it opened. */
        public boolean recordedSources(String jvm) {
            return sources.contains(jvm);
        }

        /** Whether this JVM's reads were recorded; one that was not read everything. */
        public boolean recorded(String jvm) {
            return recorded.contains(jvm);
        }

        /** Each read by its path relative to the root, or {@code *} for every file, as a touch's class. */
        public List<FirstTouch> reads() {
            return reads;
        }
    }

    /**
     * What each JVM reached of the library module jars, from {@link AgentContract#JAR_TOUCH_FILE} or
     * {@link AgentContract#MISS_TOUCH_FILE}, or of the line-only classes, from {@link
     * AgentContract#DEBUG_TOUCH_FILE}: the first sequence at or before which each module (or each
     * directory, for a lookup of an absent name, or each class) was touched, and which JVMs
     * recorded them.
     */
    public static final class JarTouches {
        private final Set<String> recorded;
        private final List<FirstTouch> touches;

        JarTouches(Set<String> recorded, List<FirstTouch> touches) {
            this.recorded = recorded;
            this.touches = touches;
        }

        /** Whether this JVM's touches were recorded; one that was not reached everything. */
        public boolean recorded(String jvm) {
            return recorded.contains(jvm);
        }

        /** Each touch by module identity or directory, or {@code *} for every one, as a touch's class. */
        public List<FirstTouch> touches() {
            return touches;
        }
    }

    /**
     * What each JVM listed, and the class files it asked for as resources, from {@link
     * AgentContract#LISTING_TOUCH_FILE}: which JVMs recorded it, and the values of each kind over all
     * of them. When each was listed or asked for is kept too.
     */
    public static final class Listings {
        private final Set<String> recorded;
        private final Map<String, Set<String>> values;
        private final List<FirstTouch> directories;
        private final List<FirstTouch> archives;
        private final List<FirstTouch> names;

        Listings(Set<String> recorded, Map<String, Set<String>> values, List<FirstTouch> directories,
                List<FirstTouch> archives, List<FirstTouch> names) {
            this.recorded = recorded;
            this.values = values;
            this.directories = directories;
            this.archives = archives;
            this.names = names;
        }

        /** Whether this JVM's listings were recorded; one that was not may have listed anything. */
        public boolean recorded(String jvm) {
            return recorded.contains(jvm);
        }

        /** The values of one kind, such as {@link AgentContract#LISTING_DIRECTORY}, sorted. */
        public Set<String> values(String kind) {
            Set<String> found = values.get(kind);
            return found == null ? Collections.<String>emptySet() : found;
        }

        /** Each {@link AgentContract#LISTING_DIRECTORY} row, the directory as a touch's class. */
        public List<FirstTouch> directories() {
            return directories;
        }

        /** Each {@link AgentContract#LISTING_ARCHIVE} row, the archive as a touch's class. */
        public List<FirstTouch> archives() {
            return archives;
        }

        /** Each {@link AgentContract#LISTING_NAME} row, the name asked for as a touch's class. */
        public List<FirstTouch> names() {
            return names;
        }
    }

    /** Whether a map records the instrumentation scope its records were captured under. */
    public enum ScopeProvenance {
        /**
         * The map names every scope its records were captured under.
         *
         * <p>Deliberately not compared with the live scope: the question is whether a probe would
         * have fired when the records were captured, and adding a package would otherwise refuse.
         */
        RECORDED,
        /** The map names no scope: it predates the file, or a run could not read its own. */
        UNKNOWN,
    }

    /** Either a usable map or the reason there is not one. */
    public static final class Result {

        /**
         * Why a map is unusable, as a value to branch on. {@link #unusableReason()} is prose for a
         * person and is not stable.
         */
        public enum Reason {
            /** No map directory, or no records in it yet. A first run on a fresh checkout. */
            NO_MAP,
            /** Records without the version marker a completed capture writes: a capture died. */
            CAPTURE_INCOMPLETE,
            /** Written before this format was versioned at all. */
            SCHEMA_TOO_OLD,
            /** A version marker naming a format this build does not read. */
            SCHEMA_MISMATCH,
            /** Present but not readable: an I/O error, or an entry that does not parse. */
            UNREADABLE,
        }

        private final List<Entry> entries;
        private List<String> instrumentationScope = Collections.emptyList();
        private Set<String> loadedClasses;
        private List<String> loadedScope = Collections.emptyList();
        private String effectiveScope;
        private Map<String, List<Position>> positions = Collections.emptyMap();
        private List<FirstTouch> firstTouches = Collections.emptyList();
        private List<FirstTouch> namedTouches = Collections.emptyList();
        /** {@link AgentContract#METADATA_FIRST_TOUCH_FILE}: {@code jvm \t class} to its first other touch, null for none. */
        private Map<String, Integer> metadataFirst = Collections.emptyMap();
        /** As {@link #metadataFirst}, for {@link AgentContract#METADATA_NAMED_TOUCH_FILE}. */
        private Map<String, Integer> metadataNamed = Collections.emptyMap();
        private ResourceReads resourceReads;
        private JarTouches jarTouches;
        private JarTouches missTouches;
        private Listings listings;
        private JarTouches debugTouches;
        private LetterCase letterCase = LetterCase.TOLD_APART;
        private List<String> foldedReads;
        private final String unusableReason;
        private final Reason reason;

        private Result(List<Entry> entries, String unusableReason, Reason reason) {
            this.entries = entries;
            this.unusableReason = unusableReason;
            this.reason = reason;
        }

        static Result usable(List<Entry> entries) {
            return new Result(Collections.unmodifiableList(entries), null, null);
        }

        static Result unusable(Reason reason, String message) {
            return new Result(Collections.emptyList(), message, reason);
        }

        public boolean isUsable() {
            return unusableReason == null;
        }

        /**
         * This map with each first and named touch a metadata read dated, of a class in {@code
         * unchanged}, dated by the class's first other touch in that JVM instead, or dropped when it
         * had none: the metadata reader saw nothing that changed. This map itself when nothing moves.
         */
        public Result withoutMetadataReadsOf(java.util.Collection<String> unchanged) {
            if (!isUsable() || unchanged.isEmpty() || (metadataFirst.isEmpty() && metadataNamed.isEmpty())) {
                return this;
            }
            Set<String> names = new HashSet<>(unchanged);
            Result copy = copy();
            copy.firstTouches = redated(firstTouches, metadataFirst, names);
            copy.namedTouches = redated(namedTouches, metadataNamed, names);
            return copy;
        }

        /** Whether a metadata read was the first touch of {@code className} in any JVM of the map. */
        public boolean metadataRead(String className) {
            String suffix = '\t' + className;
            for (String key : metadataFirst.keySet()) {
                if (key.endsWith(suffix)) {
                    return true;
                }
            }
            for (String key : metadataNamed.keySet()) {
                if (key.endsWith(suffix)) {
                    return true;
                }
            }
            return false;
        }

        /**
         * This map as a run reads it whose file system tells names apart as {@code letterCase} says: where
         * it ignores case, its paths are compared so ({@link #letterCase}), and a touch of one of the
         * {@code changed} classes under another letter case, as a file asked for in vain can have, takes the
         * name the change gives it.
         */
        public Result comparedIn(LetterCase letterCase, java.util.Collection<String> changed) {
            if (!letterCase.ignored()) {
                return this;
            }
            Result copy = copy();
            copy.letterCase = letterCase;
            if (changed.isEmpty()) {
                return copy;
            }
            UnaryOperator<String> spelled = letterCase.spelledAs(changed);
            copy.firstTouches = renamed(firstTouches, spelled);
            copy.namedTouches = renamed(namedTouches, spelled);
            return copy;
        }

        /**
         * The path of each of {@link #resourceReads}' reads as {@link #letterCase} folds it, in their
         * order; null where case is told apart. Kept, since an explanation asks it once for each path.
         */
        List<String> foldedReads() {
            if (foldedReads == null && letterCase.ignored() && resourceReads != null) {
                List<String> folded = new ArrayList<>(resourceReads.reads().size());
                for (FirstTouch read : resourceReads.reads()) {
                    folded.add(letterCase.fold(read.className()));
                }
                foldedReads = folded;
            }
            return foldedReads;
        }

        private Result copy() {
            Result copy = new Result(entries, unusableReason, reason);
            copy.instrumentationScope = instrumentationScope;
            copy.loadedClasses = loadedClasses;
            copy.loadedScope = loadedScope;
            copy.effectiveScope = effectiveScope;
            copy.positions = positions;
            copy.firstTouches = firstTouches;
            copy.namedTouches = namedTouches;
            copy.metadataFirst = metadataFirst;
            copy.metadataNamed = metadataNamed;
            copy.resourceReads = resourceReads;
            copy.jarTouches = jarTouches;
            copy.missTouches = missTouches;
            copy.listings = listings;
            copy.debugTouches = debugTouches;
            copy.letterCase = letterCase;
            return copy;
        }

        /** How this map's paths are compared with changed ones; see {@link #comparedIn}. */
        LetterCase letterCase() {
            return letterCase;
        }

        private static List<FirstTouch> renamed(List<FirstTouch> touches, UnaryOperator<String> spelled) {
            return touches instanceof Touches ? ((Touches) touches).renamed(spelled) : touches;
        }

        private static List<FirstTouch> redated(List<FirstTouch> touches, Map<String, Integer> metadata, Set<String> unchanged) {
            if (metadata.isEmpty()) {
                return touches;
            }
            Touches kept = new Touches();
            for (FirstTouch touch : touches) {
                String key = touch.jvm() + '\t' + touch.className();
                if (!unchanged.contains(touch.className()) || !metadata.containsKey(key)) {
                    kept.add(touch.jvm(), touch.sequence(), touch.className());
                    continue;
                }
                Integer other = metadata.get(key);
                if (other != null) {
                    kept.add(touch.jvm(), other, touch.className());
                }
            }
            return kept;
        }

        public List<Entry> entries() {
            return entries;
        }

        /** Why no map could be read. Never null when {@link #isUsable()} is false. */
        public String unusableReason() {
            return unusableReason;
        }

        /**
         * The same answer as a value a caller can switch on, or null when the map is usable.
         *
         * @see Reason
         */
        public Reason reason() {
            return reason;
        }

        /**
         * Package prefixes the capture was watching, or empty when the map does not record them.
         * Empty means unknown, never "watching nothing".
         */
        public List<String> instrumentationScope() {
            return instrumentationScope;
        }

        /**
         * Classes the test task loaded, or null when unknown: none recorded, recorded by a
         * selecting run (a fraction of the suite), or unreadable.
         *
         * <p>This is what makes absence meaningful: a class the task never loaded cannot have been
         * executed by any of its tests.
         */
        public Set<String> loadedClasses() {
            return loadedClasses;
        }

        /**
         * Whether the union can speak about this class at all. The recorder filters to package
         * prefixes, so outside them absence proves nothing. False when no scope was recorded.
         */
        public boolean unionSpeaksFor(String className) {
            for (String prefix : loadedScope) {
                if (className.equals(prefix) || className.startsWith(prefix + ".")) {
                    return true;
                }
            }
            return false;
        }

        /** Where a test ran, possibly more than once; empty when the map does not say. */
        public List<Position> positionsOf(String testId) {
            List<Position> found = positions.get(testId);
            return found == null ? Collections.<Position>emptyList() : found;
        }

        /** Every JVM's first touches, in no particular order. */
        public List<FirstTouch> firstTouches() {
            return firstTouches;
        }

        /** Every JVM's first lookups and reads after discovery, and executions by another class. */
        public List<FirstTouch> namedTouches() {
            return namedTouches;
        }

        /** The map's resource reads, or null when it records none or they cannot be read. */
        public ResourceReads resourceReads() {
            return resourceReads;
        }

        /** The library module jars each JVM reached; null when the map records none. */
        public JarTouches jarTouches() {
            return jarTouches;
        }

        /** The absent names each JVM looked up in a library module jar, by directory; null when the map records none. */
        public JarTouches missTouches() {
            return missTouches;
        }

        /** What each JVM listed; null when the map records none or it cannot be read. */
        public Listings listings() {
            return listings;
        }

        /** Every JVM a test of the map ran in. */
        public Set<String> jvms() {
            Set<String> jvms = new HashSet<>();
            for (List<Position> ran : positions.values()) {
                for (Position position : ran) {
                    jvms.add(position.jvm());
                }
            }
            return jvms;
        }

        /**
         * When each JVM first could have seen each class's line numbers or text; null when the map
         * records none. Whether the file speaks for this map is the daemon's to judge (its stamp).
         */
        public JarTouches debugTouches() {
            return debugTouches;
        }

        /** Whether the map records the scope its records were captured under. */
        public ScopeProvenance scopeProvenance() {
            return effectiveScope == null ? ScopeProvenance.UNKNOWN : ScopeProvenance.RECORDED;
        }

        /** The recorded scope as written, or null when the map does not name one. */
        public String effectiveScope() {
            return effectiveScope;
        }
    }

    /** The same answer without parsing the potentially large coverage file. */
    public static ScopeProvenance scopeProvenanceOf(File mapDir) {
        if (mapDir == null) {
            return ScopeProvenance.UNKNOWN;
        }
        return readEffectiveScope(mapDir) == null ? ScopeProvenance.UNKNOWN : ScopeProvenance.RECORDED;
    }

    /**
     * Whether {@link #read} would answer {@link Result.Reason#NO_MAP} for this directory, without
     * parsing more of the coverage file than its first entry.
     */
    public static boolean noMap(File mapDir) {
        if (mapDir == null) {
            return true;
        }
        File coverage = new File(mapDir, COVERAGE_FILE);
        if (!coverage.isFile()) {
            return true;
        }
        if (checkVersion(mapDir) != null) {
            return false;
        }
        try (BufferedReader reader = Files.newBufferedReader(coverage.toPath(), StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isEmpty()) {
                    return false;
                }
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** {@link Result#listings} alone, without parsing the rest of the map. */
    public static Listings listingsOf(File mapDir) {
        return readListings(new File(mapDir, AgentContract.LISTING_TOUCH_FILE));
    }

    /** The recorded scopes verbatim, or null when the map names none. */
    public static String recordedScopeOf(File mapDir) {
        return mapDir == null ? null : readEffectiveScope(mapDir);
    }

    /**
     * Reads the map at this directory. The version is checked before the content, so a map in
     * another format is reported as such rather than as a parse error.
     */
    public static Result read(File mapDir) {
        return read(mapDir, null);
    }

    /**
     * Reads the map at this directory for a run under the build-script filter whose digest is
     * {@code unionFilter}, or null for an unfiltered run. The loaded-class union is trusted only
     * when it was recorded under the same filter: a union recorded with tests left out does not
     * speak for the classes those tests load, and a run that ran them would merge their records
     * into a map whose union lacks those classes.
     */
    public static Result read(File mapDir, String unionFilter) {
        if (mapDir == null) {
            return Result.unusable(Result.Reason.NO_MAP, "no map directory was configured");
        }
        File coverage = new File(mapDir, COVERAGE_FILE);
        if (!coverage.isFile()) {
            return Result.unusable(Result.Reason.NO_MAP, "no map at " + mapDir + "; this run will build one");
        }

        Result versionProblem = checkVersion(mapDir);
        if (versionProblem != null) {
            return versionProblem;
        }
        List<String> scope = readScope(new File(mapDir, SCOPE_FILE));
        Set<String> loaded = readLoaded(mapDir, unionFilter);
        List<String> loadedScope = loaded == null
                ? Collections.<String>emptyList()
                : readScope(new File(mapDir, LOADED_SCOPE_FILE));

        List<Entry> entries = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(coverage.toPath(), StandardCharsets.UTF_8)) {
            String line;
            int lineNumber = 0;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                if (line.isEmpty()) {
                    continue;
                }
                Entry entry = parse(line);
                if (entry == null) {
                    return Result.unusable(
                            Result.Reason.UNREADABLE,
                            "malformed entry at " + coverage + " line " + lineNumber
                                    + "; rebuild the map by running the full suite");
                }
                entries.add(entry);
            }
        } catch (IOException e) {
            return Result.unusable(Result.Reason.UNREADABLE, "could not read " + coverage + ": " + e);
        }

        if (entries.isEmpty()) {
            return Result.unusable(Result.Reason.NO_MAP, "the map at " + mapDir + " is empty");
        }
        Map<String, List<Position>> positions = new HashMap<>();
        Touches firstTouches = new Touches();
        Touches namedTouches = new Touches();
        // Without them nothing says which tests ran after a class arrived, so nothing may narrow.
        for (String name : new String[] {POSITIONS_FILE, FIRST_TOUCH_FILE, NAMED_TOUCH_FILE}) {
            File file = new File(mapDir, name);
            if (!file.isFile()) {
                return Result.unusable(Result.Reason.UNREADABLE, "the map at " + mapDir + " has no "
                        + name + ", which says what each test JVM loaded before each test; rebuild it"
                        + " by running the full suite");
            }
            try (BufferedReader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
                String line;
                int lineNumber = 0;
                while ((line = reader.readLine()) != null) {
                    lineNumber++;
                    if (line.isEmpty()) {
                        continue;
                    }
                    String[] parts = Tsv.split(line);
                    Integer sequence = parts.length == 3 ? parseSequence(parts[1]) : null;
                    if (sequence == null) {
                        return Result.unusable(Result.Reason.UNREADABLE, "malformed entry at " + file
                                + " line " + lineNumber + "; rebuild the map by running the full suite");
                    }
                    if (POSITIONS_FILE.equals(name)) {
                        positions.computeIfAbsent(parts[2], id -> new ArrayList<>())
                                .add(new Position(parts[0], sequence));
                    } else {
                        (FIRST_TOUCH_FILE.equals(name) ? firstTouches : namedTouches)
                                .add(parts[0], sequence, parts[2]);
                    }
                }
            } catch (IOException e) {
                return Result.unusable(Result.Reason.UNREADABLE, "could not read " + file + ": " + e);
            }
        }
        Result result = Result.usable(entries);
        result.positions = positions;
        result.firstTouches = firstTouches;
        result.namedTouches = namedTouches;
        result.metadataFirst = readMetadataTouches(new File(mapDir, AgentContract.METADATA_FIRST_TOUCH_FILE));
        result.metadataNamed = readMetadataTouches(new File(mapDir, AgentContract.METADATA_NAMED_TOUCH_FILE));
        result.resourceReads = readResourceReads(new File(mapDir, AgentContract.RESOURCE_TOUCH_FILE));
        result.jarTouches = readJarTouches(new File(mapDir, AgentContract.JAR_TOUCH_FILE));
        result.missTouches = readJarTouches(new File(mapDir, AgentContract.MISS_TOUCH_FILE));
        result.listings = readListings(new File(mapDir, AgentContract.LISTING_TOUCH_FILE));
        result.debugTouches = readJarTouches(new File(mapDir, AgentContract.DEBUG_TOUCH_FILE));
        result.instrumentationScope = scope;
        result.loadedClasses = loaded;
        result.loadedScope = loadedScope;
        result.effectiveScope = readEffectiveScope(mapDir);
        return result;
    }

    /**
     * {@link AgentContract#METADATA_FIRST_TOUCH_FILE} or its named counterpart, as {@code jvm \t
     * class} to the first other touch's sequence, null for none. Empty when the file is missing or
     * malformed: every touch then stands as recorded.
     */
    private static Map<String, Integer> readMetadataTouches(File file) {
        if (!file.isFile()) {
            return Collections.emptyMap();
        }
        Map<String, Integer> rows = new HashMap<>();
        try (BufferedReader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    continue;
                }
                String[] parts = Tsv.split(line);
                if (parts.length != 3) {
                    return Collections.emptyMap();
                }
                Integer other = AgentContract.NO_OTHER_TOUCH.equals(parts[1]) ? null : parseSequence(parts[1]);
                if (other == null && !AgentContract.NO_OTHER_TOUCH.equals(parts[1])) {
                    return Collections.emptyMap();
                }
                rows.put(parts[0] + '\t' + parts[2], other);
            }
        } catch (IOException e) {
            return Collections.emptyMap();
        }
        return rows;
    }

    /**
     * {@link AgentContract#RESOURCE_TOUCH_FILE}, keeping reads by anything but the JDK's class
     * loader: what that loader takes from a manifest the daemon compares on its own. Null when the
     * file is missing or malformed, so no JVM's reads are known.
     */
    private static ResourceReads readResourceReads(File file) {
        if (!file.isFile()) {
            return null;
        }
        Set<String> recorded = new HashSet<>();
        Set<String> sources = new HashSet<>();
        List<FirstTouch> reads = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    continue;
                }
                String[] parts = Tsv.split(line);
                Integer sequence = parts.length == 4 ? parseSequence(parts[1]) : null;
                if (sequence == null) {
                    return null;
                }
                if (AgentContract.RESOURCE_RECORDED.equals(parts[2])) {
                    recorded.add(parts[0]);
                    if (AgentContract.RESOURCE_RECORDED_SOURCES.equals(parts[3])) {
                        sources.add(parts[0]);
                    }
                } else if (AgentContract.RESOURCE_READ.equals(parts[2])) {
                    reads.add(new FirstTouch(parts[0], sequence, parts[3]));
                } else if (!AgentContract.RESOURCE_LOADER.equals(parts[2])) {
                    return null;
                }
            }
        } catch (IOException e) {
            return null;
        }
        return new ResourceReads(recorded, sources, reads);
    }

    /** {@link AgentContract#LISTING_TOUCH_FILE}. Null when the file is missing or malformed, a kind this version does not know included. */
    private static Listings readListings(File file) {
        if (!file.isFile()) {
            return null;
        }
        Set<String> recorded = new HashSet<>();
        Map<String, Set<String>> values = new HashMap<>();
        List<FirstTouch> directories = new ArrayList<>();
        List<FirstTouch> archives = new ArrayList<>();
        List<FirstTouch> names = new ArrayList<>();
        for (String kind : Arrays.asList(AgentContract.LISTING_DIRECTORY, AgentContract.LISTING_ARCHIVE, AgentContract.LISTING_NAME)) {
            values.put(kind, new java.util.TreeSet<>());
        }
        try (BufferedReader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    continue;
                }
                String[] parts = Tsv.split(line);
                if (parts.length != 4 || parseSequence(parts[1]) == null) {
                    return null;
                }
                if (AgentContract.LISTINGS_RECORDED.equals(parts[2])) {
                    recorded.add(parts[0]);
                } else if (values.containsKey(parts[2])) {
                    values.get(parts[2]).add(parts[3]);
                    if (AgentContract.LISTING_DIRECTORY.equals(parts[2])) {
                        directories.add(new FirstTouch(parts[0], parseSequence(parts[1]), parts[3]));
                    } else if (AgentContract.LISTING_ARCHIVE.equals(parts[2])) {
                        archives.add(new FirstTouch(parts[0], parseSequence(parts[1]), parts[3]));
                    } else if (AgentContract.LISTING_NAME.equals(parts[2])) {
                        names.add(new FirstTouch(parts[0], parseSequence(parts[1]), parts[3]));
                    }
                } else {
                    return null;
                }
            }
        } catch (IOException e) {
            return null;
        }
        return new Listings(recorded, values, directories, archives, names);
    }

    /**
     * {@link AgentContract#JAR_TOUCH_FILE}, {@link AgentContract#MISS_TOUCH_FILE} or {@link
     * AgentContract#DEBUG_TOUCH_FILE}. Null when the file is missing or malformed, so no JVM's
     * touches are known.
     */
    private static JarTouches readJarTouches(File file) {
        if (!file.isFile()) {
            return null;
        }
        Set<String> recorded = new HashSet<>();
        Touches touches = new Touches();
        try (BufferedReader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    continue;
                }
                if (line.startsWith(AgentContract.DEBUG_TOUCH_STAMP + "\t")) {
                    continue;
                }
                String[] parts = Tsv.split(line);
                Integer sequence = parts.length == 3 ? parseSequence(parts[1]) : null;
                if (sequence == null) {
                    return null;
                }
                if (AgentContract.JARS_RECORDED.equals(parts[2])) {
                    recorded.add(parts[0]);
                } else {
                    touches.add(parts[0], sequence, parts[2]);
                }
            }
        } catch (IOException e) {
            return null;
        }
        return new JarTouches(recorded, touches);
    }

    /** The recorded instrumentation scope, or empty (unknown) on any failure. */
    private static List<String> readScope(File scopeFile) {
        if (!scopeFile.isFile()) {
            return Collections.emptyList();
        }
        try {
            List<String> prefixes = new ArrayList<>();
            for (String line : Files.readAllLines(scopeFile.toPath(), StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) {
                    prefixes.add(trimmed);
                }
            }
            return Collections.unmodifiableList(prefixes);
        } catch (IOException e) {
            return Collections.emptyList();
        }
    }

    /**
     * The recorded scope, trimmed because the two compared sides are written by different code
     * paths. Null (unknown) when unreadable or empty.
     */
    private static String readEffectiveScope(File mapDir) {
        File file = new File(mapDir, EFFECTIVE_SCOPE_FILE);
        if (!file.isFile()) {
            return null;
        }
        try {
            String raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim();
            return raw.isEmpty() ? null : raw;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * What {@link AgentContract#LOADED_PROVENANCE_FILE} says of a union a full run recorded under
     * the build-script filter whose digest is {@code unionFilter}, or with no filter when null. A
     * reader before filters were recorded trusts only {@code full}, so it refuses a filtered union.
     */
    public static String loadedProvenance(String unionFilter) {
        return unionFilter == null || unionFilter.isEmpty() ? "full" : "full filtered " + unionFilter;
    }

    /**
     * The loaded union, or null when it cannot be trusted. A selecting run's set, or a partially
     * read one, is smaller than the truth, and a smaller set here means more skipping.
     */
    private static Set<String> readLoaded(File mapDir, String unionFilter) {
        File provenance = new File(mapDir, LOADED_PROVENANCE_FILE);
        File loaded = new File(mapDir, LOADED_FILE);
        if (!provenance.isFile() || !loaded.isFile()) {
            return null;
        }
        try {
            String how = new String(Files.readAllBytes(provenance.toPath()), StandardCharsets.UTF_8).trim();
            if (!loadedProvenance(unionFilter).equals(how)) {
                return null;
            }
            Set<String> names = new LinkedHashSet<>();
            for (String line : Files.readAllLines(loaded.toPath(), StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) {
                    names.add(trimmed);
                }
            }
            return names.isEmpty() ? null : Collections.unmodifiableSet(names);
        } catch (IOException e) {
            return null;
        }
    }

    private static Result checkVersion(File mapDir) {
        File version = new File(mapDir, MAP_SCHEMA_VERSION_FILE);
        if (!version.isFile()) {
            // A capture writes its metadata last, so records without a version marker are a
            // capture that died partway, not an old map.
            if (new File(mapDir, COVERAGE_FILE).isFile() || new File(mapDir, RAW_DIR).isDirectory()) {
                return Result.unusable(
                        Result.Reason.CAPTURE_INCOMPLETE,
                        "the map at " + mapDir + " was never finished: it holds records but no "
                                + MAP_SCHEMA_VERSION_FILE + ", which only a completed capture writes. A"
                                + " capture failed partway -- look for an earlier '[yoriwake] could not"
                                + " update the map' warning for the cause. Nothing will narrow"
                                + " until a capture completes; delete the directory and capture"
                                + " again.");
            }
            return Result.unusable(
                    Result.Reason.SCHEMA_TOO_OLD,
                    "the map at " + mapDir + " has no " + MAP_SCHEMA_VERSION_FILE
                            + ", so it predates format versioning; rebuild it");
        }
        String raw;
        try {
            raw = new String(Files.readAllBytes(version.toPath()), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return Result.unusable(Result.Reason.UNREADABLE, "could not read " + version + ": " + e);
        }
        int found;
        try {
            found = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            return Result.unusable(Result.Reason.SCHEMA_MISMATCH, "unreadable schema version '" + raw + "' at " + version);
        }
        if (found != MAP_SCHEMA_VERSION) {
            return Result.unusable(
                    Result.Reason.SCHEMA_MISMATCH,
                    "the map at " + mapDir + " is schema version " + found + " but this build reads "
                            + MAP_SCHEMA_VERSION + "; rebuild it by running the full suite");
        }
        return null;
    }

    private static Integer parseSequence(String raw) {
        try {
            return Integer.valueOf(raw);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** outcome, durationNanos, comma-separated classes, testId. Null when the line is malformed. */
    private static Entry parse(String line) {
        String[] parts = Tsv.split(line);
        if (parts.length != 4) {
            return null;
        }
        long duration;
        try {
            duration = Long.parseLong(parts[1]);
        } catch (NumberFormatException e) {
            return null;
        }
        Set<String> classes = parts[2].isEmpty()
                ? Collections.emptySet()
                : new LinkedHashSet<>(Arrays.asList(parts[2].split(",")));
        return new Entry(parts[3], parts[0], duration, classes);
    }
}
