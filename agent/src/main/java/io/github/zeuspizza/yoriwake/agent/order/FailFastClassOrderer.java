package io.github.zeuspizza.yoriwake.agent.order;

import org.junit.jupiter.api.ClassDescriptor;
import org.junit.jupiter.api.ClassOrderer;
import org.junit.jupiter.api.ClassOrdererContext;

/** Puts the test classes most likely to fail for the change first; see {@link FailFastOrder}. Jupiter makes it by name. */
public final class FailFastClassOrderer implements ClassOrderer {

    /** Required by JUnit Jupiter, which makes an orderer with no arguments. */
    public FailFastClassOrderer() {
    }

    @Override
    public void orderClasses(ClassOrdererContext context) {
        ClassOrderer own;
        // An orderer that throws fails the discovery of the whole run; the suite's own may.
        try {
            own = FailFastOrder.ofTheSuite(FailFastOrder.CLASS_KEY, ClassOrderer.class);
            if (own != null) {
                FailFastOrder.left();
            } else {
                FailFastOrder.sort(context.getClassDescriptors(), context::getConfigurationParameter,
                        rank -> (ClassDescriptor each) -> rank.ofClass(each.getTestClass().getName()));
            }
        } catch (Throwable failure) {
            FailFastOrder.failed();
            return;
        }
        if (own != null) {
            own.orderClasses(context);
        }
    }
}
