### Fixed

- Maven: tests on Java 8 to 10 are declined, as the agent needs 11, instead of their JVM failing to start. Map: left
  alone.
- Maven: a build that names no goal (`<defaultGoal>`) records a map that narrows. Map: replaced by the next such
  recording.
