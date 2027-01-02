### Added

- Gradle: `secondEditStrict` runs the test task again on each further edit of another module's source. Map: left alone.

### Fixed

- Gradle, in 0.13.0 and 0.14.0: after an edit of another module's source, the test that reads it could be left out where
  the build cache or a stopped run came between two edits, or the source was then deleted. Map: left alone.
