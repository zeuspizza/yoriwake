package io.github.zeuspizza.yoriwake.agent.platform;

import junit.framework.JUnit4TestAdapter;
import junit.framework.Test;
import junit.framework.TestCase;
import junit.framework.TestSuite;
import org.junit.internal.runners.SuiteMethod;
import org.junit.runner.Description;
import org.junit.runner.RunWith;
import org.junit.runner.Runner;
import org.junit.runner.notification.RunNotifier;
import org.junit.runners.AllTests;
import org.junit.runners.Suite;

/** Test classes of each runner shape the vintage engine meets, for the selection filter's tests. */
public final class VintageSuites {

    private VintageSuites() {
    }

    public static class Case extends TestCase {
        public void testOne() {
        }
    }

    public static class JUnit4Case {
        @org.junit.Test
        public void one() {
        }
    }

    /** A {@code suite()} of nested sub-suites, as Guava's testlib builds them. */
    public static class Nested {
        public static Test suite() {
            TestSuite sub = new TestSuite("Sub");
            sub.addTestSuite(Case.class);
            TestSuite top = new TestSuite("Top");
            top.addTest(sub);
            return top;
        }
    }

    /** Inherits {@link Nested#suite()}; JUnit 4 finds it by {@code getMethod}, as here. */
    public static class Inherited extends Nested {
    }

    @RunWith(AllTests.class)
    public static class UnderAllTests {
        public static Test suite() {
            return Nested.suite();
        }
    }

    /** The runner {@code AllTests} extends, named directly. */
    @RunWith(SuiteMethod.class)
    public static class UnderSuiteMethod {
        public static Test suite() {
            return Nested.suite();
        }
    }

    /** A {@code suite()} adapting a JUnit 4 class; its runner filters only when it is the suite. */
    public static class Adapter {
        public static Test suite() {
            return new JUnit4TestAdapter(JUnit4Case.class);
        }
    }

    public static class AdapterInSuite {
        public static Test suite() {
            TestSuite top = new TestSuite("Top");
            top.addTest(new JUnit4TestAdapter(JUnit4Case.class));
            return top;
        }
    }

    @RunWith(Suite.class)
    @Suite.SuiteClasses(Case.class)
    public static class CaseSuite {
    }

    @RunWith(Suite.class)
    @Suite.SuiteClasses(JUnit4Case.class)
    public static class JUnit4Suite {
    }

    public static class Unfiltered extends Runner {
        private final Class<?> type;

        public Unfiltered(Class<?> type) {
            this.type = type;
        }

        @Override
        public Description getDescription() {
            Description suite = Description.createSuiteDescription(type);
            suite.addChild(Description.createTestDescription(type, "one"));
            return suite;
        }

        @Override
        public void run(RunNotifier notifier) {
        }
    }

    @RunWith(Unfiltered.class)
    public static class NotFilterable {
    }

    @RunWith(Suite.class)
    @Suite.SuiteClasses({Nested.class, AdapterInSuite.class, NotFilterable.class, JUnit4Case.class})
    public static class Members {
    }
}
