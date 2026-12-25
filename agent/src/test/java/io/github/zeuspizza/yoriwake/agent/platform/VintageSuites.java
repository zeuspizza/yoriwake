package io.github.zeuspizza.yoriwake.agent.platform;

import java.util.Collections;
import java.util.List;
import junit.extensions.TestSetup;
import junit.framework.JUnit4TestAdapter;
import junit.framework.Test;
import junit.framework.TestCase;
import junit.framework.TestSuite;
import org.junit.experimental.runners.Enclosed;
import org.junit.internal.runners.JUnit38ClassRunner;
import org.junit.internal.runners.SuiteMethod;
import org.junit.runner.Description;
import org.junit.runner.RunWith;
import org.junit.runner.Runner;
import org.junit.runner.manipulation.Filter;
import org.junit.runner.manipulation.NoTestsRemainException;
import org.junit.runner.notification.RunNotifier;
import org.junit.runners.AllTests;
import org.junit.runners.BlockJUnit4ClassRunner;
import org.junit.runners.JUnit4;
import org.junit.runners.Parameterized;
import org.junit.runners.ParentRunner;
import org.junit.runners.Suite;
import org.junit.runners.model.FrameworkMethod;
import org.junit.runners.model.InitializationError;
import org.junit.runners.model.Statement;
import org.junit.runners.parameterized.BlockJUnit4ClassRunnerWithParametersFactory;
import org.junit.runners.parameterized.ParametersRunnerFactory;
import org.junit.runners.parameterized.TestWithParameters;
import org.powermock.core.classloader.annotations.PrepareForTest;
import org.powermock.modules.junit4.PowerMockRunner;
import org.powermock.modules.junit4.PowerMockRunnerDelegate;
import org.springframework.test.context.junit4.SpringJUnit4ClassRunner;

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

    @org.junit.FixMethodOrder
    public static class OrderedSuite extends Nested {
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

    public static class TwoTests extends TestCase {
        public void testOne() {
        }

        public void testTwo() {
        }
    }

    public static class ThirdTest extends TestCase {
        public void testThree() {
        }
    }

    private static TestSuite inSub() {
        TestSuite sub = new TestSuite("Sub");
        sub.addTestSuite(TwoTests.class);
        TestSuite top = new TestSuite("Top");
        top.addTest(sub);
        return top;
    }

    public static class Flat {
        public static Test suite() {
            return new TestSuite(TwoTests.class);
        }
    }

    public static class InSub {
        public static Test suite() {
            return inSub();
        }
    }

    public static class Wrapped {
        public static Test suite() {
            return new TestSetup(new TestSuite(TwoTests.class));
        }
    }

    public static class WrappedInSub {
        public static Test suite() {
            return new TestSetup(inSub());
        }
    }

    /** A test case whose own {@code suite()} sets up once for all its tests. */
    public static class WrapsItself extends TestCase {
        public static Test suite() {
            return new TestSetup(new TestSuite(WrapsItself.class));
        }

        public void testOne() {
        }

        public void testTwo() {
        }
    }

    @RunWith(Suite.class)
    @Suite.SuiteClasses({WrapsItself.class, ThirdTest.class})
    public static class WrapsItselfInSuite {
    }

    /** A {@code suite()} with no name, which describes itself by how many tests it holds. */
    public static class NoName {
        public static Test suite() {
            TestSuite suite = new TestSuite();
            suite.addTest(TestSuite.createTest(TwoTests.class, "testOne"));
            suite.addTest(TestSuite.createTest(TwoTests.class, "testTwo"));
            return suite;
        }
    }

    @RunWith(Suite.class)
    @Suite.SuiteClasses({NoName.class, ThirdTest.class})
    public static class NoNameInSuite {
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

    /** A JUnit 3 test case that an adapter runs as JUnit 4 does, assumptions included. */
    @RunWith(JUnit4.class)
    public static class AdaptedCase extends TestCase {
        public void testOne() {
        }
    }

    /** A JUnit 3 test case a runner of a project's own may run as a JUnit 4 class. */
    public static class MarkedCase extends TestCase {
        @org.junit.Test
        public void testOne() {
        }
    }

    @RunWith(Suite.class)
    @Suite.SuiteClasses({Adapter.class, Case.class})
    public static class AdapterMember {
    }

    @RunWith(Suite.class)
    @Suite.SuiteClasses({Nested.class, JUnit4Case.class})
    public static class NestedAndPlain {
    }

    @RunWith(Suite.class)
    @Suite.SuiteClasses({Flat.class, ThirdTest.class})
    public static class FlatInSuite {
    }

    /** Carries an annotation its tests' classes do not. */
    @org.junit.FixMethodOrder
    public static class AnnotatedFlat {
        public static Test suite() {
            return new TestSuite(Case.class);
        }
    }

    @RunWith(Suite.class)
    @Suite.SuiteClasses({AnnotatedFlat.class, ThirdTest.class})
    public static class AnnotatedInSuite {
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

    /** JUnit 3's class runner handed a suite with no name, whose description counts its tests. */
    public static class UnnamedRunner extends JUnit38ClassRunner {
        public UnnamedRunner(Class<?> type) {
            super(new TestSuite());
        }
    }

    @RunWith(UnnamedRunner.class)
    public static class Unnamed {
    }

    public static class OwnFilterRunner extends BlockJUnit4ClassRunner {
        public OwnFilterRunner(Class<?> type) throws InitializationError {
            super(type);
        }

        @Override
        public void filter(Filter filter) throws NoTestsRemainException {
            super.filter(filter);
        }
    }

    @RunWith(OwnFilterRunner.class)
    public static class OwnFilter {
    }

    @RunWith(Suite.class)
    @Suite.SuiteClasses({Nested.class, OwnFilter.class})
    public static class OwnRunnerSuite {
    }

    /** A suite whose members its constructor chooses. */
    public static class OwnSuiteRunner extends Suite {
        public OwnSuiteRunner(Class<?> type) throws InitializationError {
            super(type, Collections.<Runner>emptyList());
        }
    }

    @RunWith(OwnSuiteRunner.class)
    public static class OwnSuite {
    }

    /** A runner of children that are not methods. */
    public static class OwnParentRunner extends ParentRunner<String> {
        public OwnParentRunner(Class<?> type) throws InitializationError {
            super(type);
        }

        @Override
        protected List<String> getChildren() {
            return Collections.singletonList("one");
        }

        @Override
        protected Description describeChild(String child) {
            return Description.createTestDescription(getTestClass().getJavaClass(), child);
        }

        @Override
        protected void runChild(String child, RunNotifier notifier) {
        }
    }

    @RunWith(OwnParentRunner.class)
    public static class OwnParent {
    }

    public static class OwnFactory implements ParametersRunnerFactory {
        @Override
        public Runner createRunnerForTestWithParameters(TestWithParameters test) throws InitializationError {
            return new BlockJUnit4ClassRunnerWithParametersFactory().createRunnerForTestWithParameters(test);
        }
    }

    @RunWith(Parameterized.class)
    @Parameterized.UseParametersRunnerFactory(OwnFactory.class)
    public static class OwnParameters {
    }

    @RunWith(Parameterized.class)
    public static class Parameters {
    }

    @RunWith(Parameterized.class)
    @Parameterized.UseParametersRunnerFactory(BlockJUnit4ClassRunnerWithParametersFactory.class)
    public static class DefaultFactory {
    }

    @org.junit.FixMethodOrder
    public static class Ordered {
    }

    @RunWith(Enclosed.class)
    public static class Enclosing {
    }

    /** Changes how a test runs, not which: still a runner no one knows. */
    public static class OwnStatementRunner extends BlockJUnit4ClassRunner {
        public OwnStatementRunner(Class<?> type) throws InitializationError {
            super(type);
        }

        @Override
        protected List<FrameworkMethod> getChildren() {
            return super.getChildren();
        }

        @Override
        protected Statement methodInvoker(FrameworkMethod method, Object test) {
            return super.methodInvoker(method, test);
        }
    }

    @RunWith(OwnStatementRunner.class)
    public static class OwnStatement {
    }

    @RunWith(SpringJUnit4ClassRunner.class)
    public static class Spring {
    }

    /** A project's own subclass of a runner that is known. */
    public static class SpringLikeRunner extends SpringJUnit4ClassRunner {
        public SpringLikeRunner(Class<?> type) throws InitializationError {
            super(type);
        }
    }

    @RunWith(SpringLikeRunner.class)
    public static class SpringLike {
    }

    @RunWith(PowerMockRunner.class)
    @PrepareForTest
    public static class PowerMocked {
        public void one() {
        }
    }

    /** PowerMock runs such a method in a part of its own. */
    @RunWith(PowerMockRunner.class)
    public static class PowerMockedInParts {
        @PrepareForTest
        public void one() {
        }
    }

    @RunWith(PowerMockRunner.class)
    @PowerMockRunnerDelegate(SpringJUnit4ClassRunner.class)
    public static class PowerMockedSpring {
    }

    @RunWith(PowerMockRunner.class)
    @PowerMockRunnerDelegate(OwnFilterRunner.class)
    public static class PowerMockedOwnFilter {
    }

    @RunWith(Suite.class)
    @Suite.SuiteClasses({JUnit4Case.class, OwnFilter.class})
    public static class HoldsUnknown {
    }

    @RunWith(Suite.class)
    @Suite.SuiteClasses({JUnit4Case.class, HoldsUnknown.class})
    public static class HoldsUnknownBelow {
    }

    @RunWith(Enclosed.class)
    public static class EnclosesUnknown {
        @RunWith(OwnFilterRunner.class)
        public static class Inside {
        }
    }

    /** JUnit 4 gives an inner class the runner of the class around it. */
    @RunWith(OwnFilterRunner.class)
    public static class Around {
        public class Inner {
        }

        public static class Nested {
        }
    }

    @RunWith(Suite.class)
    @Suite.SuiteClasses({JUnit4Case.class, Around.Inner.class})
    public static class HoldsInner {
    }

    @RunWith(Suite.class)
    @Suite.SuiteClasses({JUnit4Case.class, Around.Nested.class})
    public static class HoldsNested {
    }
}
