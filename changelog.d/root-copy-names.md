### Fixed

- Gradle: a jar that takes `LICENSE` from the root no longer runs every test for an unrelated module. Map: left alone.
- Gradle: a file read from a task that runs before by `mustRunAfter` or `finalizedBy` alone runs its tests. Map: left
  alone.
