package io.github.zeuspizza.yoriwake.agent.capture;

import io.github.zeuspizza.yoriwake.agent.select.AlwaysRun;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * The annotations a test class carries, for an always-run entry that names one: its own, those of
 * its superclasses, interfaces and enclosing classes, and every meta-annotation reachable from
 * them, whatever {@code @Inherited} says. A framework runs a nested class or a test interface's
 * implementor under the outer annotation without Java inheritance, and a pin that reaches too far
 * costs only time. The values of the {@code @Tag}s among them are read too, for a {@code @Suite},
 * whose engine reports none.
 *
 * <p>Read from class files, never from {@code Class} objects: reflection would load annotation
 * types and supertypes the engine had not loaded, and the capture would then count them as loaded
 * before every test of the JVM. The reads themselves are not a test's, so they run unobserved.
 */
public final class ClassAnnotations {

    /** This JVM's reader, finding class files through the context class loader, then the system one. */
    public static final ClassAnnotations JVM = new ClassAnnotations(ClassAnnotations::bytesOf);

    private static final String JUPITER_TAG = "org.junit.jupiter.api.Tag";

    private static final Shape UNREADABLE = new Shape(
            Collections.<String>emptyList(), Collections.<String>emptyList(), null, Collections.<String>emptyList());

    private static final Set<String> UNREADABLE_SET = Collections.unmodifiableSet(new HashSet<String>());

    private final Function<String, byte[]> classFiles;
    private final Map<String, Shape> shapes = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> carried = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> tags = new ConcurrentHashMap<>();

    ClassAnnotations(Function<String, byte[]> classFiles) {
        this.classFiles = classFiles;
    }

    /**
     * The binary names of every annotation {@code className} carries, or null when its own class
     * file cannot be read. A supertype or enclosing class that cannot be read adds {@link
     * AlwaysRun#UNREAD_SUPERTYPE}: what it carries is unknown. An annotation type that cannot be read
     * ends that branch only: a framework reads its annotations at run time, so one it acts on is on
     * the class path the test class was read from.
     */
    public Set<String> of(String className) {
        if (className == null) {
            return null;
        }
        return remembered(carried, className, null);
    }

    /**
     * The values of the {@code @Tag}s {@code className} carries, itself, through a supertype or an
     * annotation; or null when its class file, or a supertype's, cannot be read. Not an enclosing
     * class's: JUnit gives a static nested class none of them.
     */
    public Set<String> tagsOf(String className) {
        return remembered(tags, className, new LinkedHashSet<String>());
    }

    /** One walk's answer, kept: the annotations, or the tags when {@code tagValues} is there to take them. */
    private Set<String> remembered(Map<String, Set<String>> answers, String className, Set<String> tagValues) {
        Set<String> known = answers.get(className);
        if (known != null) {
            return known == UNREADABLE_SET ? null : known;
        }
        Set<String> annotations = TouchRecorder.JVM.unobserved(() -> walk(className, tagValues));
        Set<String> found = annotations == null || tagValues == null ? annotations
                : annotations.contains(AlwaysRun.UNREAD_SUPERTYPE) ? null : Collections.unmodifiableSet(tagValues);
        answers.put(className, found == null ? UNREADABLE_SET : found);
        return found;
    }

    /** The annotations found, the values of the tags among them added to {@code tagValues} unless null. */
    private Set<String> walk(String className, Set<String> tagValues) {
        if (shapeOf(className) == UNREADABLE) {
            return null;
        }
        Set<String> annotations = new LinkedHashSet<>();
        Set<String> visited = new HashSet<>();
        Set<String> hierarchy = new HashSet<>();
        Deque<String> types = new ArrayDeque<>();
        types.add(className);
        while (!types.isEmpty()) {
            String type = types.poll();
            if (!visited.add(type) || type.startsWith("java.")) {
                continue;
            }
            Shape shape = shapeOf(type);
            if (shape == UNREADABLE && hierarchy.contains(type)) {
                annotations.add(AlwaysRun.UNREAD_SUPERTYPE);
            }
            if (tagValues != null) {
                tagValues.addAll(shape.tags);
            }
            for (String annotation : shape.annotations) {
                if (skipped(annotation)) {
                    continue;
                }
                annotations.add(annotation);
                // An annotation's own annotations are its meta-annotations; its supertype is
                // java.lang.annotation.Annotation, skipped above.
                types.add(annotation);
            }
            types.addAll(shape.supertypes);
            hierarchy.addAll(shape.supertypes);
            if (shape.outer != null && tagValues == null) {
                types.add(shape.outer);
                hierarchy.add(shape.outer);
            }
        }
        return Collections.unmodifiableSet(annotations);
    }

    /** The language's own annotations ({@code @Retention}, {@code @Target}) say nothing about a test. */
    private static boolean skipped(String annotation) {
        return annotation.startsWith("java.lang.annotation.") || annotation.startsWith("kotlin.annotation.");
    }

    private Shape shapeOf(String type) {
        Shape known = shapes.get(type);
        if (known != null) {
            return known;
        }
        Shape read;
        try {
            byte[] bytes = classFiles.apply(type);
            read = bytes == null ? UNREADABLE : parse(type, bytes);
        } catch (Throwable unreadable) {
            // Malformed, or newer than this ASM reads.
            read = UNREADABLE;
        }
        shapes.put(type, read);
        return read;
    }

    private static Shape parse(String type, byte[] bytes) {
        final List<String> annotations = new ArrayList<>();
        final List<String> supertypes = new ArrayList<>();
        final List<String> tags = new ArrayList<>();
        final String internal = type.replace('.', '/');
        final String[] outer = new String[1];
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visit(int version, int access, String name, String signature, String superName,
                    String[] interfaces) {
                if (superName != null) {
                    supertypes.add(binary(superName));
                }
                if (interfaces != null) {
                    for (String implemented : interfaces) {
                        supertypes.add(binary(implemented));
                    }
                }
            }

            @Override
            public void visitOuterClass(String owner, String name, String descriptor) {
                outer[0] = owner;
            }

            @Override
            public void visitInnerClass(String name, String outerName, String innerName, int access) {
                if (internal.equals(name) && outerName != null) {
                    outer[0] = outerName;
                }
            }

            @Override
            public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                return read(descriptor, annotations, tags);
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (outer[0] == null && internal.lastIndexOf('$') > internal.lastIndexOf('/')) {
            // A class file stripped of its InnerClasses attribute still names its outer class.
            outer[0] = internal.substring(0, internal.lastIndexOf('$'));
        }
        return new Shape(annotations, supertypes, outer[0] == null ? null : binary(outer[0]), tags);
    }

    /**
     * Collects an annotation, and those held as its values: a {@code @Repeatable} annotation used twice
     * is compiled into its container's {@code value} array, and must still count as carried.
     */
    private static AnnotationVisitor read(String descriptor, final List<String> annotations, final List<String> tags) {
        final String type = Type.getType(descriptor).getClassName();
        annotations.add(type);
        return new AnnotationVisitor(Opcodes.ASM9) {
            @Override
            public void visit(String name, Object value) {
                if (JUPITER_TAG.equals(type) && "value".equals(name)) {
                    // Trimmed, as JUnit trims a tag.
                    tags.add(String.valueOf(value).trim());
                }
            }

            @Override
            public AnnotationVisitor visitAnnotation(String name, String descriptor) {
                return read(descriptor, annotations, tags);
            }

            @Override
            public AnnotationVisitor visitArray(String name) {
                return this;
            }
        };
    }

    /**
     * Whether the class file of {@code className}, or of a class above it, may hold {@code text}: it
     * does, or one of them cannot be read. The JDK's own are not asked.
     */
    public boolean mayHold(String className, String text) {
        return TouchRecorder.JVM.unobserved(() -> {
            byte[] sought = text.getBytes(StandardCharsets.UTF_8);
            Set<String> visited = new HashSet<>();
            Deque<String> types = new ArrayDeque<>();
            types.add(className);
            while (!types.isEmpty()) {
                String type = types.poll();
                if (type.startsWith("java.") || !visited.add(type)) {
                    continue;
                }
                Shape shape = shapeOf(type);
                byte[] bytes = shape == UNREADABLE ? null : classFiles.apply(type);
                if (bytes == null || holds(bytes, sought)) {
                    return true;
                }
                for (String above : shape.supertypes) {
                    types.add(above);
                }
            }
            return false;
        });
    }

    private static boolean holds(byte[] bytes, byte[] sought) {
        for (int at = 0; at + sought.length <= bytes.length; at++) {
            int length = 0;
            while (length < sought.length && bytes[at + length] == sought[length]) {
                length++;
            }
            if (length == sought.length) {
                return true;
            }
        }
        return false;
    }

    private static String binary(String internalName) {
        return internalName.replace('/', '.');
    }

    /** A class file's bytes, from the context class loader or else the system one; null when neither has it. */
    static byte[] bytesOf(String className) {
        String resource = className.replace('.', '/') + ".class";
        List<ClassLoader> loaders = new ArrayList<>();
        loaders.add(Thread.currentThread().getContextClassLoader());
        loaders.add(ClassLoader.getSystemClassLoader());
        for (ClassLoader loader : loaders) {
            if (loader == null) {
                continue;
            }
            try (InputStream in = loader.getResourceAsStream(resource)) {
                if (in == null) {
                    continue;
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                for (int n; (n = in.read(buffer)) > 0; ) {
                    out.write(buffer, 0, n);
                }
                return out.toByteArray();
            } catch (Exception unreadable) {
                // The next loader may have it.
            }
        }
        return null;
    }

    private static final class Shape {
        final List<String> annotations;
        final List<String> supertypes;
        /** The enclosing class, or null. */
        final String outer;
        final List<String> tags;

        Shape(List<String> annotations, List<String> supertypes, String outer, List<String> tags) {
            this.annotations = annotations;
            this.supertypes = supertypes;
            this.outer = outer;
            this.tags = tags;
        }
    }
}
