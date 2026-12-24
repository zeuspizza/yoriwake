package io.github.zeuspizza.yoriwake.agent.select;

import java.io.File;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/**
 * Whether the file system a project lies on ignores letter case, and names compared as it compares
 * them. There a file a test asked for as {@code Notes.md} and did not find is found once
 * {@code notes.md} is added. The answer counts where a run selects, wherever the map was recorded.
 */
public enum LetterCase {

    /** {@code Notes.md} and {@code notes.md} are two files. */
    TOLD_APART,

    /** They are one. */
    IGNORED;

    private static final Map<File, LetterCase> ASKED = new ConcurrentHashMap<>();

    /**
     * How the file system tells names in {@code directory} apart: asked of an entry already there, by
     * its name in the other letter case, once per directory. {@link #TOLD_APART} when nothing there tells.
     */
    public static LetterCase of(File directory) {
        File asked = directory.getAbsoluteFile();
        LetterCase known = ASKED.get(asked);
        if (known == null) {
            known = ask(asked);
            if (known == null) {
                return TOLD_APART;
            }
            ASKED.put(asked, known);
        }
        return known;
    }

    private static LetterCase ask(File directory) {
        String[] listed = directory.list();
        if (listed == null) {
            return null;
        }
        Set<String> names = new HashSet<>(Arrays.asList(listed));
        for (String name : listed) {
            String other = inOtherCase(name);
            // Both listed are two files, which says nothing of a name that is not there.
            if (other.equals(name) || names.contains(other)) {
                continue;
            }
            if (new File(directory, other).exists()) {
                return IGNORED;
            }
            // One deleted since it was listed is found by neither name.
            if (new File(directory, name).exists()) {
                return TOLD_APART;
            }
        }
        return null;
    }

    private static String inOtherCase(String name) {
        StringBuilder other = new StringBuilder(name.length());
        for (char c : name.toCharArray()) {
            other.append(c >= 'a' && c <= 'z' ? (char) (c - 32) : c >= 'A' && c <= 'Z' ? (char) (c + 32) : c);
        }
        return other.toString();
    }

    public boolean ignored() {
        return this == IGNORED;
    }

    /**
     * {@code path} in a form two paths of one file share: itself where case is told apart. Else by
     * Unicode's own case mapping and decomposition, whatever the machine's language, so {@code ß} is
     * {@code SS} and an accented letter is one name however it is composed. An archive's entry, after
     * {@code !/}, keeps its case, as in the archive.
     */
    public String fold(String path) {
        if (this == TOLD_APART) {
            return path;
        }
        int bang = path.indexOf("!/");
        return bang < 0 ? folded(path) : folded(path.substring(0, bang)) + path.substring(bang);
    }

    /** {@link #fold} of each of {@code paths}. */
    public Collection<String> fold(Collection<String> paths) {
        if (this == TOLD_APART) {
            return paths;
        }
        Set<String> folded = new HashSet<>();
        for (String path : paths) {
            folded.add(fold(path));
        }
        return folded;
    }

    private static String folded(String text) {
        // Lower first: some letters, such as the Kelvin sign, have only a lower-case form in common.
        return (ascii(text) ? text : Normalizer.normalize(text, Normalizer.Form.NFD)).toLowerCase(Locale.ROOT).toUpperCase(Locale.ROOT);
    }

    private static boolean ascii(String text) {
        for (int index = 0; index < text.length(); index++) {
            if (text.charAt(index) > 127) {
                return false;
            }
        }
        return true;
    }

    /**
     * Gives a class name a test JVM asked for the spelling of the one of {@code changed} it is, or is
     * nested in, but for its letter case; any other name as it stands. A file of that class, or of its
     * source, answers to both names.
     */
    UnaryOperator<String> spelledAs(Collection<String> changed) {
        if (this == TOLD_APART) {
            return UnaryOperator.identity();
        }
        Set<String> exact = new HashSet<>(changed);
        Map<String, String> spelled = new HashMap<>();
        for (String name : changed) {
            // The class a Kotlin file's top-level functions compile to, which the file's own name answers for.
            spelled.putIfAbsent(folded(name + "Kt"), name + "Kt");
        }
        for (String name : changed) {
            spelled.put(folded(name), name);
        }
        // A read of `Platform.jvm.kt` is of `Platform.jvm`, which Kotlin and the change name `Platform_jvm`.
        Map<String, String> dotted = new HashMap<>();
        for (String name : changed) {
            if (name.indexOf('_', name.lastIndexOf('.') + 1) >= 0) {
                dotted.put(folded(name).replace('.', '_'), name);
            }
        }
        return asked -> {
            for (int end = asked.length(); end > 0; end = asked.lastIndexOf('$', end - 1)) {
                String outer = asked.substring(0, end);
                if (exact.contains(outer)) {
                    return asked;
                }
                String name = spelled.get(folded(outer));
                if (name != null) {
                    return name + asked.substring(end);
                }
            }
            String name = dotted.isEmpty() ? null : dotted.get(folded(asked).replace('.', '_'));
            return name != null && folded(asked).startsWith(folded(name.substring(0, name.lastIndexOf('.') + 1))) ? name : asked;
        };
    }
}
