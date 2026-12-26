package io.github.zeuspizza.yoriwake.agent.capture;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Which files SQLite is about to open, told from what the driver hands its native code: a database's
 * name, or SQL. Null stands for a file that cannot be told, which counts as a read of every file, so
 * whatever is not plainly recognised is null. Nothing here opens a file, and the SQL is not kept.
 */
final class SqliteFiles {

    private static final List<String> NONE = Collections.emptyList();
    private static final String MEMORY = ":memory:";
    private static final String URI = "file:";
    private static final byte[] ATTACH = ascii("attach");
    private static final byte[] DATABASE = ascii("database");
    private static final byte[] AS = ascii("as");
    private static final byte[] VACUUM = ascii("vacuum");
    private static final byte[] INTO = ascii("into");
    private static final byte[] EXPLAIN = ascii("explain");
    private static final byte[] QUERY = ascii("query");
    private static final byte[] PLAN = ascii("plan");

    private SqliteFiles() {}

    /**
     * The files a database of this name may be: none for one in memory, null when that cannot be told. A
     * {@code file:} name gives its path, and the name as it is spelled too, since a connection can turn
     * URIs off. As spelled it can hold a key among its parameters, so a name with parameters, or a
     * URI with a fragment, is given only where a file has it: a URI then stands for its path alone, any other name cannot be told.
     */
    static List<String> opened(byte[] name) {
        return name == null ? null : opened(name, 0, name.length);
    }

    private static List<String> opened(byte[] bytes, int from, int to) {
        String name = decoded(bytes, from, to);
        if (name == null) {
            return null;
        }
        if (name.isEmpty() || name.equals(MEMORY)) {
            return NONE;
        }
        if (!name.startsWith(URI)) {
            // Parameters the driver did not know stay in the name, and one can hold a key.
            return name.indexOf('?') >= 0 && !new File(name).exists() ? null : Collections.singletonList(name);
        }
        int fragment = name.indexOf('#');
        String uri = name.substring(URI.length(), fragment < 0 ? name.length() : fragment);
        int question = uri.indexOf('?');
        String path = uri.substring(0, question < 0 ? uri.length() : question);
        if (path.startsWith("//")) {
            // An authority other than none and localhost is refused, so any is passed over.
            int slash = path.indexOf('/', 2);
            path = slash < 0 ? "" : path.substring(slash);
        }
        path = unescaped(path);
        if (path == null) {
            return null;
        }
        boolean memory = path.isEmpty() || path.equals(MEMORY) || question >= 0 && inMemory(uri.substring(question + 1));
        List<String> files = new ArrayList<>(2);
        if (!memory) {
            files.add(path);
        }
        if (!memory && question < 0 && fragment < 0 || new File(name).exists()) {
            files.add(name);
        }
        return files;
    }

    /** Whether the last {@code mode} among a URI's parameters is {@code memory}; no when one is escaped and may be another. */
    private static boolean inMemory(String parameters) {
        if (parameters.indexOf('%') >= 0) {
            return false;
        }
        String mode = null;
        for (String parameter : parameters.split("&")) {
            if (parameter.startsWith("mode=")) {
                mode = parameter.substring("mode=".length());
            }
        }
        return "memory".equals(mode);
    }

    /** {@code path} with its {@code %HH} escapes decoded; null when one is broken, or ends the name early. */
    private static String unescaped(String path) {
        if (path.indexOf('%') < 0) {
            return path;
        }
        byte[] given = path.getBytes(StandardCharsets.UTF_8);
        byte[] plain = new byte[given.length];
        int length = 0;
        for (int i = 0; i < given.length; i++) {
            if (given[i] != '%') {
                plain[length++] = given[i];
                continue;
            }
            int high = i + 2 < given.length ? hex(given[i + 1]) : -1;
            int low = i + 2 < given.length ? hex(given[i + 2]) : -1;
            if (high < 0 || low < 0) {
                return null;
            }
            plain[length++] = (byte) (high << 4 | low);
            i += 2;
        }
        return decoded(plain, 0, length);
    }

    private static int hex(byte digit) {
        return digit < 0 ? -1 : Character.digit((char) digit, 16);
    }

    /** The text of those bytes; null when they are no UTF-8, or hold a NUL, where SQLite's name would end. */
    private static String decoded(byte[] bytes, int from, int to) {
        for (int i = from; i < to; i++) {
            if (bytes[i] == 0) {
                return null;
            }
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, from, to - from)).toString();
        } catch (CharacterCodingException undecodable) {
            return null;
        }
    }

    /**
     * Whether the SQL holds the word {@code ATTACH} or {@code VACUUM}, the only statements that name a
     * file. A keyword cannot be written another way. Asked of every statement: one pass, nothing copied.
     */
    static boolean mayName(byte[] sql) {
        if (sql == null) {
            return true;
        }
        for (int i = 0; i + ATTACH.length <= sql.length; i++) {
            int first = sql[i] | 0x20;
            if (first == 'a' && word(sql, i, ATTACH) || first == 'v' && word(sql, i, VACUUM)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The files that SQL names: none when it names no file, null when one of them cannot be told. Read as
     * SQLite's tokenizer reads it, so that neither word counts in a string, a comment or as a column's
     * name, and no text between two strings is taken for a file's name. Only a plain literal names a file:
     * a parameter, an expression or a comment between is null.
     */
    static List<String> inSql(byte[] sql) {
        if (sql == null) {
            return null;
        }
        List<String> files = NONE;
        boolean starts = true;
        // In a VACUUM whose INTO, if any, was not where it is looked for.
        boolean vacuum = false;
        int i = 0;
        while (i < sql.length) {
            byte b = sql[i];
            if (b == ';') {
                starts = true;
                vacuum = false;
                i++;
            } else if (blanks(sql, i) > i) {
                i = blanks(sql, i);
            } else if (b == (byte) 0xEF && i + 2 < sql.length && sql[i + 1] == (byte) 0xBB && sql[i + 2] == (byte) 0xBF) {
                // A byte order mark is a blank where a token would start.
                i += 3;
            } else if (b == '-' && i + 1 < sql.length && sql[i + 1] == '-') {
                while (i < sql.length && sql[i] != '\n') {
                    i++;
                }
            } else if (b == '/' && i + 1 < sql.length && sql[i + 1] == '*') {
                // The two bytes that open it are no part of its end.
                for (i += 3; i < sql.length && !(sql[i] == '/' && sql[i - 1] == '*'); i++) {
                }
                i++;
            } else if (b == '\'' || b == '"' || b == '`' || b == '[') {
                // A doubled quote reads as two strings side by side, which ends at the same place.
                byte end = b == '[' ? (byte) ']' : b;
                for (i++; i < sql.length && sql[i] != end; i++) {
                }
                i++;
                starts = false;
            } else if (b == '$' || b == '@' || b == '#' || b == ':') {
                for (i++; i < sql.length && (identifies(sql[i]) || sql[i] == ':'); i++) {
                }
                if (i < sql.length && sql[i] == '(') {
                    // A parameter's name can go on in brackets, quotes included.
                    return null;
                }
                starts = false;
            } else if (identifies(b)) {
                int end = i;
                while (end < sql.length && identifies(sql[end])) {
                    end++;
                }
                if (vacuum && word(sql, i, INTO)) {
                    return null;
                }
                boolean attach = starts && word(sql, i, ATTACH);
                int into = starts && word(sql, i, VACUUM) ? into(sql, end) : -1;
                vacuum |= starts && into < 0 && word(sql, i, VACUUM);
                if (attach || into >= 0) {
                    List<String> named = attach ? attached(sql, end) : vacuumed(sql, into + INTO.length);
                    if (named == null) {
                        return null;
                    }
                    if (!named.isEmpty()) {
                        files = files.isEmpty() ? new ArrayList<>() : files;
                        files.addAll(named);
                    }
                }
                starts = starts && (word(sql, i, EXPLAIN) || word(sql, i, QUERY) || word(sql, i, PLAN));
                i = end;
            } else {
                starts = false;
                i++;
            }
        }
        return files;
    }

    /** The files of an {@code ATTACH}, {@code from} on what follows the word. */
    private static List<String> attached(byte[] sql, int from) {
        int literal = blanks(sql, from);
        if (word(sql, literal, DATABASE)) {
            literal = blanks(sql, literal + DATABASE.length);
        }
        int end = closing(sql, literal);
        return end < 0 || !word(sql, blanks(sql, end + 1), AS) ? null : opened(sql, literal + 1, end);
    }

    /** The files of a {@code VACUUM INTO}, {@code from} on what follows the {@code INTO}. */
    private static List<String> vacuumed(byte[] sql, int from) {
        int literal = blanks(sql, from);
        int end = closing(sql, literal);
        int next = end < 0 ? 0 : blanks(sql, end + 1);
        return end < 0 || next < sql.length && sql[next] != ';' ? null : opened(sql, literal + 1, end);
    }

    /**
     * Where the {@code INTO} of a {@code VACUUM} is, {@code from} on what follows the word: with a plain name
     * of a database between them, or none. Negative when it is not there, though it may be further on.
     */
    private static int into(byte[] sql, int from) {
        int at = blanks(sql, from);
        if (!word(sql, at, INTO)) {
            while (at < sql.length && identifies(sql[at])) {
                at++;
            }
            at = blanks(sql, at);
        }
        return word(sql, at, INTO) ? at : -1;
    }

    /** Where the string literal that starts at {@code from} ends; negative when none starts there, or it holds a quote. */
    private static int closing(byte[] sql, int from) {
        if (from >= sql.length || sql[from] != '\'') {
            return -1;
        }
        for (int i = from + 1; i < sql.length; i++) {
            if (sql[i] == '\'') {
                return i + 1 < sql.length && sql[i + 1] == '\'' ? -1 : i;
            }
        }
        return -1;
    }

    private static int blanks(byte[] sql, int from) {
        int at = from;
        while (at < sql.length && (sql[at] == ' ' || sql[at] == '\t' || sql[at] == '\n' || sql[at] == 0x0B
                || sql[at] == '\f' || sql[at] == '\r')) {
            at++;
        }
        return at;
    }

    /**
     * Whether {@code word}, lower case, stands at {@code at} in any case and is no part of a longer name.
     * A byte beyond ASCII before it does not make it one: SQLite passes over a byte order mark.
     */
    private static boolean word(byte[] sql, int at, byte[] word) {
        int end = at + word.length;
        if (end > sql.length || at > 0 && sql[at - 1] >= 0 && identifies(sql[at - 1])
                || end < sql.length && identifies(sql[end])) {
            return false;
        }
        for (int i = 0; i < word.length; i++) {
            if ((sql[at + i] | 0x20) != word[i]) {
                return false;
            }
        }
        return true;
    }

    /** Whether SQLite takes the byte as part of a name. */
    private static boolean identifies(byte b) {
        return b < 0 || b >= 'a' && b <= 'z' || b >= 'A' && b <= 'Z' || b >= '0' && b <= '9' || b == '_' || b == '$';
    }

    private static byte[] ascii(String word) {
        return word.getBytes(StandardCharsets.US_ASCII);
    }
}
