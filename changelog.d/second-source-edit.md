### Added

- Gradle: `secondEditStrict` runs the test task again on each further edit of another module's source. Map: left alone.

### Fixed

- Gradle: a second edit of another module's source that a test reads was missed after a deletion of the source, a run that
  stopped before its tests, or a result from the build cache. Map: left alone.
