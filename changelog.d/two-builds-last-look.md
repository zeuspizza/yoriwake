### Fixed

- Gradle: **0.12.0 can leave out a test, with the build green,** where two builds run one test task in one
  checkout at the same time and the task's own `doFirst` writes a file onto the test classpath: one build
  deleted what the other compares just before its tests start. Map: left alone.
