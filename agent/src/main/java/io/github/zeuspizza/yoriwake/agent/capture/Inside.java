package io.github.zeuspizza.yoriwake.agent.capture;

/**
 * Whether this thread is in one of the recorder's sinks, whose own reads and lookups are no test's: true
 * while it is, null otherwise.
 *
 * <p>A test may expect a {@link StackOverflowError}, and its recursion may reach a sink with next to no
 * stack left. A plain {@link ThreadLocal} can then overflow while it is cleared, or once it is set but not
 * yet returned: the flag stays, every later sink on the thread returns at once, and what the later tests
 * read is missing with nothing to say so. So a sink holds the flag it set and clears it by a write to it,
 * which calls nothing:
 *
 * <pre>
 * boolean[] mine = inside.enter();
 * try { ... } finally { mine[0] = false; }
 * </pre>
 */
final class Inside extends ThreadLocal<Boolean> {

    /** The calls a sink is given room for before its flag is set, so that most overflows come before it. */
    private static final int HEADROOM = 64;

    private final ThreadLocal<boolean[]> flag = ThreadLocal.withInitial(() -> new boolean[1]);

    @Override
    public Boolean get() {
        return flag.get()[0] ? Boolean.TRUE : null;
    }

    /** Sets the flag and hands it over, for the caller to clear. Overflows, if it does, with the flag as it was. */
    boolean[] enter() {
        boolean[] mine = flag.get();
        headroom(HEADROOM);
        mine[0] = true;
        return mine;
    }

    @Override
    public void set(Boolean value) {
        flag.get()[0] = value;
    }

    @Override
    public void remove() {
        flag.get()[0] = false;
    }

    /** Overflows where there is no stack for {@code calls} more calls. */
    private static int headroom(int calls) {
        return calls == 0 ? 0 : headroom(calls - 1) + 1;
    }
}
