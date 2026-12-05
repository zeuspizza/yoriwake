package io.github.zeuspizza.yoriwake.agent.capture;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;

/**
 * Whether a loaded native library is a build that was reviewed, by the SHA-256 of its bytes, and
 * registers natives only for the classes reviewed. For a library that holds natives of many classes
 * and registers those of the classes system properties name at its load, and whose builds for
 * different releases share one file name.
 */
final class LibraryDigest {

    private LibraryDigest() {}

    /**
     * Null when {@code path}, the file the JDK loaded, has one of {@code digests} and each of
     * {@code properties} is set to a comma-separated list of names all in {@code reviewed};
     * otherwise why not. {@code environment} and {@code property} read without recording.
     */
    static String unmet(String path, String[] digests, String[] properties, String[] reviewed,
            Function<String, String> environment, Function<String, String> property) {
        File loaded = new File(path);
        if (!loaded.isAbsolute()) {
            return "the file the JDK loaded is not known, so its bytes cannot be checked";
        }
        String redirected = JarIdentity.dyldSet(environment, property.apply("os.name"));
        if (redirected != null) {
            return redirected;
        }
        String digest;
        try (InputStream in = new FileInputStream(loaded)) {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[1 << 16];
            for (int n; (n = in.read(buffer)) > 0; ) {
                sha.update(buffer, 0, n);
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : sha.digest()) {
                hex.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
            }
            digest = hex.toString();
        } catch (Throwable t) {
            return "its bytes could not be read: " + t;
        }
        if (!Arrays.asList(digests).contains(digest)) {
            return "its SHA-256 " + digest + " is not a build reviewed";
        }
        Set<String> names = new HashSet<>(Arrays.asList(reviewed));
        for (String name : properties) {
            String value = property.apply(name);
            if (value == null) {
                return name + " is not set";
            }
            // Stricter than the library, whose split drops a trailing empty piece: any empty piece is refused.
            for (String listed : value.split(",", -1)) {
                if (!names.contains(listed)) {
                    return name + " names " + listed + ", whose natives were not reviewed";
                }
            }
        }
        return null;
    }
}
