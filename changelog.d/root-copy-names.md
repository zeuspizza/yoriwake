### Fixed

- Gradle: a jar that takes `LICENSE` from the repository's root no longer runs every test for an unrelated module. Map: left alone.
- Gradle: a file read from a task that runs before by `mustRunAfter` or `finalizedBy` alone now runs its tests. Map: left alone.
