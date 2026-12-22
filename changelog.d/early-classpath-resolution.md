### Fixed

- Gradle: a clean build of an Android module on a JVM module no longer fails, and tests no longer run
  on a sibling project's old jar where a transform rewrites it. Since 0.8.0. Map: left alone.
- Android on Gradle 8.14: a build that reuses its configuration-cache entry no longer fails. Map: left alone.
