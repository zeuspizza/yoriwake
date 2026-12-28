### Fixed

- Missed test: one that reads a submodule checked out when the map was recorded and not now, or the reverse. Map: left alone; a
  clone without its submodules runs every test until it records again.
- Missed test: one that starts an ignored or untracked script whose executable bit changed. Map: left alone; seen once it is recorded again.
- Missed test: one that reads an `--assume-unchanged` or `--skip-worktree` file whose edit git hides. Map: left alone.
- Missed test, Gradle: one that reads what a task ordered before the tests (`mustRunAfter`) makes without saying so. Map: left alone.
- Maven: tests that run on Java 8 to 10 are declined, as yoriwake's agent needs 11: their JVM no longer ends before the first. Map: left alone.
- Maven: a build that names no goal (`<defaultGoal>`) records a map that narrows. Map: replaced by the next such recording.
