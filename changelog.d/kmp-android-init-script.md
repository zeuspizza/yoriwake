### Fixed

- The init script no longer fails storing the configuration cache on a Kotlin Multiplatform module
  with `androidTarget()` on Gradle 8. Map: left alone.
- A Kotlin build no longer loses its configuration-cache entry once the Kotlin plugin writes its
  `.kotlin` state. Map: left alone.
