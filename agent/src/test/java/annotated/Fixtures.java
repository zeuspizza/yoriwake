package annotated;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.junit.jupiter.api.Tag;

/**
 * Classes whose annotations are read from their class files: direct, meta-annotated two levels
 * deep, through a superclass, an interface and an enclosing class, of class retention, and cycles.
 */
public final class Fixtures {

    private Fixtures() {}

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE)
    public @interface Container {}

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE)
    @Container
    public @interface ContainerTest {}

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE)
    @ContainerTest
    public @interface IntegrationTest {}

    @Retention(RetentionPolicy.CLASS)
    public @interface Compiled {}

    /** Annotated with itself. */
    @Retention(RetentionPolicy.RUNTIME)
    @Looped
    public @interface Looped {}

    @Retention(RetentionPolicy.RUNTIME)
    @PingB
    public @interface PingA {}

    @Retention(RetentionPolicy.RUNTIME)
    @PingA
    public @interface PingB {}

    @Container
    public static class Direct {}

    /** Declares a nested test class its subclasses inherit; neither is annotated. */
    public abstract static class Inheritable {
        public class Save {}
    }

    @IntegrationTest
    public static class MetaTwoDeep {}

    /** Not {@code @Inherited}, still carried by subclasses. */
    @Retention(RetentionPolicy.RUNTIME)
    public @interface NotInherited {}

    @NotInherited
    public abstract static class Base {}

    public static class Derived extends Base {}

    @Container
    public interface Contract {}

    public static class Implementor implements Contract {}

    @Container
    public static class Outer {
        public class Inner {}
    }

    @Compiled
    public static class ClassRetained {}

    @Looped
    @PingA
    public static class Cyclic {}

    public static class Plain {}

    @Retention(RetentionPolicy.RUNTIME)
    @java.lang.annotation.Repeatable(Slows.class)
    public @interface Slow {
        String value();
    }

    @Retention(RetentionPolicy.RUNTIME)
    public @interface Slows {
        Slow[] value();
    }

    /** Compiled as {@code @Slows({@Slow("a"), @Slow("b")})}. */
    @Slow("a")
    @Slow("b")
    public static class Repeated {}

    // Suites a filter test runs tests under; only their tags matter.

    public static class PlainSuite {}

    public static class PlainInnerSuite {}

    @Tag(" yoriwake-always-run ")
    public static class PinnedSuite {}

    @Tag("slow")
    @Tag("yoriwake-depends-on:/db/**")
    public static class DeclaringSuite {}

    @Retention(RetentionPolicy.RUNTIME)
    @Tag("yoriwake-always-run")
    public @interface Pinned {}

    @Pinned
    public static class MetaPinnedSuite {}

    public static class InheritingSuite extends PinnedSuite {}

    @Tag("yoriwake-always-run")
    public static class TaggedHolder {
        @Retention(RetentionPolicy.RUNTIME)
        public @interface Fast {}

        public static class NestedSuite {}
    }

    @TaggedHolder.Fast
    public static class FastSuite {}
}
