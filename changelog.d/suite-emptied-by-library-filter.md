### Fixed

- A JUnit Platform `@Suite` whose tests are left out, the last of them by a library's JUnit filter, no longer fails the build. Map:
  left alone.
- Gradle: a library's JUnit filter that shares tests out over shards by a count loses none when a JUnit 3 `suite()` is left out
  (new in 0.13.0). Where such a filter leaves out every matching test, a selecting run passes again. Map: left alone.
