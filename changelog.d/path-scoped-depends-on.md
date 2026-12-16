### Added

- `dependsOn(task, glob, tests...)` takes test patterns: a changed path its glob matches runs those
  tests, not the whole task (Gradle). Map: left alone.
