package org.powermock.modules.junit4;

import org.junit.runner.manipulation.Filter;
import org.junit.runner.manipulation.NoTestsRemainException;
import org.junit.runners.BlockJUnit4ClassRunner;
import org.junit.runners.model.InitializationError;

/** Stands in for PowerMock's runner, which has a filter of its own. */
public class PowerMockRunner extends BlockJUnit4ClassRunner {
    public PowerMockRunner(Class<?> type) throws InitializationError {
        super(type);
    }

    @Override
    public void filter(Filter filter) throws NoTestsRemainException {
        super.filter(filter);
    }
}
