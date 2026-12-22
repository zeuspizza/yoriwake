package org.powermock.modules.junit4;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import org.junit.runner.Runner;

/** Stands in for PowerMock's annotation of this name. */
@Retention(RetentionPolicy.RUNTIME)
public @interface PowerMockRunnerDelegate {
    Class<? extends Runner> value();
}
