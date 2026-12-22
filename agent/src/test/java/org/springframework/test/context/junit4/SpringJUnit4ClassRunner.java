package org.springframework.test.context.junit4;

import org.junit.runner.Description;
import org.junit.runners.BlockJUnit4ClassRunner;
import org.junit.runners.model.InitializationError;

/** Stands in for Spring's runner, which overrides {@code getDescription} and still drops one test at a time. */
public class SpringJUnit4ClassRunner extends BlockJUnit4ClassRunner {
    public SpringJUnit4ClassRunner(Class<?> type) throws InitializationError {
        super(type);
    }

    @Override
    public Description getDescription() {
        return super.getDescription();
    }
}
