### Fixed

- JaCoCo `includes` such as `*.core.*` no longer leave out a test that only reads a class they match
  (Gradle and Maven). Map: one recorded with them runs every test once and is recorded again.
