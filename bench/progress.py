#!/usr/bin/env python3
"""Counted progress lines for long CI steps.

A running job's log can only be read in the web UI, and only while it streams: a line such as
`progress: slice 2/4: [########------------] 7/13 rows, 41 min, ~35 min left` is what tells the
reader how far a step is. Every line starts `progress: ` so a step that reports a log's last line
as its cause can skip them.

The estimate is linear on the units done (`~` says so) and absent before the first unit.

    python3 bench/progress.py <done> <total> <unit> <started-epoch> [scope]

prints the same line for a shell loop.
"""

import sys
import threading
import time

PREFIX = "progress: "
WIDTH = 20


def line(done, total, unit, elapsed, scope=None, initial=0):
    """The progress line for `done` of `total` units after `elapsed` seconds, `initial` of them
    done before the clock started (a resumed walk's)."""
    head = PREFIX + (f"{scope}: " if scope else "")
    minutes = int(elapsed // 60)
    if not total or total <= 0:
        return f"{head}{done} {unit}, {minutes} min"
    filled = min(WIDTH, int(WIDTH * done / total))
    bar = "[" + "#" * filled + "-" * (WIDTH - filled) + "]"
    text = f"{head}{bar} {done}/{total} {unit}, {minutes} min"
    if initial < done < total:
        left = round(elapsed / (done - initial) * (total - done) / 60)
        text += f", ~{left} min left"
    return text


def _write(out, text):
    # One write per line: a heartbeat's thread must not split another thread's line.
    out = out or sys.stdout
    out.write(text + "\n")
    out.flush()


class Progress:
    """Prints a line when a unit ends and `every` seconds have passed since the last one, and
    always for the last unit. `initial` units were done before it started."""

    def __init__(self, total, unit, scope=None, every=30.0, clock=time.monotonic, out=None,
                 initial=0):
        self.total = total
        self.unit = unit
        self.scope = scope
        self.every = every
        self.clock = clock
        self.out = out
        self.started = clock()
        self.initial = initial
        self.done = initial
        self.printed = None

    def step(self, done=None):
        """One more unit ended (or `done` units in all)."""
        self.done = self.done + 1 if done is None else done
        now = self.clock()
        last = bool(self.total) and self.done >= self.total
        if not last and self.printed is not None and now - self.printed < self.every:
            return
        self.printed = now
        _write(self.out, line(self.done, self.total, self.unit, now - self.started, self.scope,
                              self.initial))


def each(items, after):
    """Yields `items`, calling `after()` once the loop is done with each, whether it ended or
    `continue`d; one the loop broke out of is not counted."""
    for item in items:
        yield item
        after()


class Heartbeat:
    """For a wait with no units: the elapsed minutes every `every` seconds until it ends.

        with Heartbeat("guava capture"):
            subprocess.run(...)
    """

    def __init__(self, scope, every=300.0, clock=time.monotonic, out=None):
        self.scope = scope
        self.every = every
        self.clock = clock
        self.out = out
        self._stop = threading.Event()
        self._thread = None

    def _beat(self):
        started = self.clock()
        while not self._stop.wait(self.every):
            minutes = int((self.clock() - started) // 60)
            _write(self.out, f"{PREFIX}{self.scope}: {minutes} min")

    def __enter__(self):
        self._thread = threading.Thread(target=self._beat, daemon=True)
        self._thread.start()
        return self

    def __exit__(self, *exc):
        self._stop.set()
        self._thread.join()
        return False


def main(argv):
    if len(argv) not in (4, 5):
        print("usage: progress.py <done> <total> <unit> <started-epoch> [scope]", file=sys.stderr)
        return 2
    done, total, unit, started = int(argv[0]), int(argv[1]), argv[2], float(argv[3])
    scope = argv[4] if len(argv) == 5 else None
    print(line(done, total, unit, max(0.0, time.time() - started), scope), flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
