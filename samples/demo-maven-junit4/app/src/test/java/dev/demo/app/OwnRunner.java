package dev.demo.app;

import org.junit.runners.BlockJUnit4ClassRunner;
import org.junit.runners.model.InitializationError;

/** A runner yoriwake does not know, so it runs its class whole on every selecting run. */
public class OwnRunner extends BlockJUnit4ClassRunner {
    public OwnRunner(Class<?> testClass) throws InitializationError {
        super(testClass);
    }
}
