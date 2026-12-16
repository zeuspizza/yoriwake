package io.github.zeuspizza.yoriwake.capturescript;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/** A test class whose annotations the agent reads from class files while a test runs. */
public final class AnnotatedFixture extends AnnotatedBase {

    @Retention(RetentionPolicy.RUNTIME)
    public @interface Container {}

    @Retention(RetentionPolicy.RUNTIME)
    @Container
    public @interface ContainerTest {}
}

@AnnotatedFixture.ContainerTest
abstract class AnnotatedBase {}
