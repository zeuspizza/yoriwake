package io.github.zeuspizza.yoriwake.agent.order;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Optional;
import java.util.stream.Collectors;
import org.junit.jupiter.api.MethodDescriptor;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.MethodOrdererContext;
import org.junit.jupiter.api.parallel.ExecutionMode;

/** Puts the test methods most likely to fail for the change first; see {@link FailFastOrder}. Jupiter makes it by name. */
public final class FailFastMethodOrderer implements MethodOrderer {

    // Jupiter may serve several launchers with one orderer.
    private final ThreadLocal<MethodOrderer> suites = new ThreadLocal<>();

    /** Required by JUnit Jupiter, which makes an orderer with no arguments. */
    public FailFastMethodOrderer() {
    }

    @Override
    public void orderMethods(MethodOrdererContext context) {
        suites.remove();
        MethodOrderer own;
        // An orderer that throws fails the discovery of its class; the suite's own may.
        try {
            own = FailFastOrder.ofTheSuite(FailFastOrder.METHOD_KEY, MethodOrderer.class);
            if (own != null) {
                FailFastOrder.left();
                suites.set(own);
            } else {
                String type = context.getTestClass().getName();
                FailFastOrder.sort(context.getMethodDescriptors(), context::getConfigurationParameter,
                        rank -> (MethodDescriptor each) -> rank.ofMethod(type, named(each.getMethod())));
            }
        } catch (Throwable failure) {
            FailFastOrder.failed();
            return;
        }
        if (own != null) {
            own.orderMethods(context);
        }
    }

    /**
     * None, so methods that run in parallel still do: the interface's own answer runs them in one
     * thread. Jupiter asks after {@link #orderMethods}, so the suite's own orderer can answer for itself.
     */
    @Override
    public Optional<ExecutionMode> getDefaultExecutionMode() {
        MethodOrderer own = suites.get();
        return own == null ? Optional.empty() : own.getDefaultExecutionMode();
    }

    /** A method as Jupiter's unique ids write it. */
    static String named(Method method) {
        return method.getName() + "("
                + Arrays.stream(method.getParameterTypes()).map(Class::getName).collect(Collectors.joining(", ")) + ")";
    }
}
