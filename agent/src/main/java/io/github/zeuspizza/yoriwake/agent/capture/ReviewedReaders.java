package io.github.zeuspizza.yoriwake.agent.capture;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * Class-file readers whose sources were reviewed and found to hand on only what a class declares:
 * its header, annotations and member signatures, never a method body. A read by one of them is a
 * metadata read, recorded apart from a touch; any other read of a class file is a touch.
 * {@code docs/reference.md} lists the review and the versions it covered.
 *
 * <p>Two readers are reviewed, both spring-core's, which Spring's component scan, Spring Data's
 * repository scan and Boot's entity scan read candidate classes with. {@code SimpleMetadataReader}
 * parses the file with ASM, skipping code, debug information and frames, and keeps only
 * runtime-visible annotations and method signatures. On Java 24 and later spring-core 7 hands the
 * scan {@code ClassFileMetadataReader} instead, from its jar's {@code META-INF/versions/24}: it
 * parses the file with the JDK's ClassFile API and reads the class header, its nest host and inner
 * class entries, each method's flags, name, type and visible annotations, and no method's code.
 * Between the hooked open and the reader's read method only the JDK's frames and spring-core's own
 * file, URL and class path resources may stand, all from the reviewed spring-core jar: a user's
 * resource, filter or protocol resolver in that span could read any bytes it likes. The read method
 * must be called from the reader's constructor, which keeps only the metadata it parsed.
 */
final class ReviewedReaders {

    // Each reviewed reader's class, and its method that opens the class file's stream.
    private static final String ASM_READER = "org.springframework.core.type.classreading.SimpleMetadataReader";
    private static final String CLASS_FILE_READER = "org.springframework.core.type.classreading.ClassFileMetadataReader";
    private static final String ASM_READ = "getClassReader";
    private static final String CLASS_FILE_READ = "parseClassModel";
    /** The resources whose {@code getInputStream} was checked to open the file or URL they name and nothing else. */
    private static final Set<String> RESOURCES = new HashSet<>(Arrays.asList(
            "org.springframework.core.io.FileSystemResource",
            "org.springframework.core.io.UrlResource",
            "org.springframework.core.io.ClassPathResource"));
    private static final String TITLE = "spring-core";
    /** Every release whose ASM reader, resources and annotation visitor were checked to be the ones described here. */
    private static final List<String> ASM_VERSIONS = Arrays.asList(
            "6.0.0", "6.0.1", "6.0.2", "6.0.3", "6.0.4", "6.0.5", "6.0.6", "6.0.7", "6.0.8", "6.0.9", "6.0.10",
            "6.0.11", "6.0.12", "6.0.13", "6.0.14", "6.0.15", "6.0.16", "6.0.17", "6.0.18", "6.0.19", "6.0.20",
            "6.0.21", "6.0.22", "6.0.23", "6.1.0", "6.1.1", "6.1.2", "6.1.3", "6.1.4", "6.1.5", "6.1.6", "6.1.7",
            "6.1.8", "6.1.9", "6.1.10", "6.1.11", "6.1.12", "6.1.13", "6.1.14", "6.1.15", "6.1.16", "6.1.17",
            "6.1.18", "6.1.19", "6.1.20", "6.1.21", "6.2.0", "6.2.1", "6.2.2", "6.2.3", "6.2.4", "6.2.5", "6.2.6",
            "6.2.7", "6.2.8", "6.2.9", "6.2.10", "6.2.11", "6.2.12", "6.2.13", "6.2.14", "6.2.15", "6.2.16",
            "6.2.17", "6.2.18", "6.2.19", "7.0.0", "7.0.1", "7.0.2", "7.0.3", "7.0.4", "7.0.5", "7.0.6", "7.0.7",
            "7.0.8", "7.0.9", "7.0.10", "7.0.11", "7.1.0");

    /**
     * Every release whose ClassFile reader, its metadata classes and the resources were checked to be
     * the ones described here. The reader ships from 7.0.0 on.
     */
    private static final List<String> CLASS_FILE_VERSIONS = Arrays.asList(
            "7.0.0", "7.0.1", "7.0.2", "7.0.3", "7.0.4", "7.0.5", "7.0.6", "7.0.7", "7.0.8", "7.0.9", "7.0.10",
            "7.0.11", "7.0.12", "7.1.0", "7.1.1");

    private static final ClassValue<Boolean> REVIEWED = new ClassValue<Boolean>() {
        @Override
        protected Boolean computeValue(Class<?> reader) {
            List<String> versions = ASM_READER.equals(reader.getName()) ? ASM_VERSIONS
                    : CLASS_FILE_READER.equals(reader.getName()) ? CLASS_FILE_VERSIONS : null;
            Package of = reader.getPackage();
            return versions != null && of != null && TITLE.equals(of.getImplementationTitle())
                    && versions.contains(of.getImplementationVersion()) && home(reader) != null;
        }
    };

    private ReviewedReaders() {}

    /**
     * Whether the class file being opened is read by a reviewed reader, as judged from the frames
     * below the hook. Anything that cannot tell says no, the side that records a touch.
     */
    static boolean metadataRead() {
        try {
            StackWalker walker = StackWalker.getInstance(EnumSet.of(
                    StackWalker.Option.RETAIN_CLASS_REFERENCE, StackWalker.Option.SHOW_HIDDEN_FRAMES));
            return walker.walk(frames -> judge(frames.limit(64)
                    .dropWhile(frame -> frame.getClassName().startsWith(TouchRecorder.AGENT_PACKAGE)).iterator()));
        } catch (Throwable t) {
            return false;
        }
    }

    /** {@link #metadataRead} on the frames below the agent's own, the open's caller first. */
    static boolean judge(Iterator<StackWalker.StackFrame> frames) {
        List<Class<?>> resources = new ArrayList<>();
        while (frames.hasNext()) {
            StackWalker.StackFrame frame = frames.next();
            Class<?> owner = frame.getDeclaringClass();
            // The hooks' own holder, which the injected calls may pass through, is the agent's.
            if (JdkCode.isJdk(owner) || owner.getClassLoader() == null
                    && ReadHooks.HOLDER.equals(owner.getName().replace('.', '/'))) {
                continue;
            }
            if (RESOURCES.contains(owner.getName()) && "getInputStream".equals(frame.getMethodName())) {
                resources.add(owner);
                continue;
            }
            if (!read(owner.getName(), frame.getMethodName()) || !REVIEWED.get(owner)) {
                return false;
            }
            // Called from the reader's constructor, which parses what it read and keeps only metadata.
            // Spring's readers open the file only through a resource of their jar; a class of the
            // same name that opens it itself could be any copy, earlier on the class path.
            if (resources.isEmpty() || !frames.hasNext()) {
                return false;
            }
            StackWalker.StackFrame caller = frames.next();
            if (caller.getDeclaringClass() != owner || !"<init>".equals(caller.getMethodName())) {
                return false;
            }
            String home = home(owner).toExternalForm();
            for (Class<?> resource : resources) {
                java.net.URL from = home(resource);
                if (resource.getClassLoader() != owner.getClassLoader() || from == null
                        || !home.equals(from.toExternalForm())) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    /** Whether the frame is a reviewed reader's own read method, each reader's and no other. */
    private static boolean read(String owner, String method) {
        return ASM_READER.equals(owner) ? ASM_READ.equals(method)
                : CLASS_FILE_READER.equals(owner) && CLASS_FILE_READ.equals(method);
    }

    /** The jar a class was defined from, or null when it has none. */
    private static java.net.URL home(Class<?> type) {
        java.security.ProtectionDomain domain = type.getProtectionDomain();
        java.security.CodeSource source = domain != null ? domain.getCodeSource() : null;
        return source != null ? source.getLocation() : null;
    }
}
