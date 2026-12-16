package io.github.zeuspizza.yoriwake.agent.capture;

import io.github.zeuspizza.yoriwake.agent.select.AlwaysRun;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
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
 * costs only time.
 *
 * <p>Read from class files, never from {@code Class} objects: reflection would load annotation
 * types and supertypes the engine had not loaded, and the capture would then count them as loaded
 * before every test of the JVM. The reads themselves are not a test's, so they run unobserved.
 */
public final class ClassAnnotations {

    /** This JVM's reader, finding class files through the context class loader, then the system one. */
    public static final ClassAnnotations JVM = new ClassAnnotations(ClassAnnotations::bytesOf);

    private static final Shape UNREADABLE = new Shape(Collections.<String>emptyList(), Collections.<String>emptyList());

    private static final Set<String> UNREADABLE_SET = Collections.unmodifiableSet(new HashSet<String>());

    private final Function<String, byte[]> classFiles;
    private final Map<String, Shape> shapes = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> carried = new ConcurrentHashMap<>();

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
        Set<String> known = carried.get(className);
        if (known != null) {
            return known == UNREADABLE_SET ? null : known;
        }
        Set<String> found = TouchRecorder.JVM.unobserved(() -> walk(className));
        carried.put(className, found == null ? UNREADABLE_SET : found);
        return found;
    }

    private Set<String> walk(String className) {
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
                annotations.add(Type.getType(descriptor).getClassName());
                return nested(annotations);
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (outer[0] == null && internal.lastIndexOf('$') > internal.lastIndexOf('/')) {
            // A class file stripped of its InnerClasses attribute still names its outer class.
            outer[0] = internal.substring(0, internal.lastIndexOf('$'));
        }
        if (outer[0] != null) {
            supertypes.add(binary(outer[0]));
        }
        return new Shape(annotations, supertypes);
    }

    /**
     * Collects the annotations held as values of another: a {@code @Repeatable} annotation used twice
     * is compiled into its container's {@code value} array, and must still count as carried.
     */
    private static AnnotationVisitor nested(final List<String> annotations) {
        return new AnnotationVisitor(Opcodes.ASM9) {
            @Override
            public AnnotationVisitor visitAnnotation(String name, String descriptor) {
                annotations.add(Type.getType(descriptor).getClassName());
                return this;
            }

            @Override
            public AnnotationVisitor visitArray(String name) {
                return this;
            }
        };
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

        Shape(List<String> annotations, List<String> supertypes) {
            this.annotations = annotations;
            this.supertypes = supertypes;
        }
    }
}
