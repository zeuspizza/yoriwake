### Fixed

- Gradle: with the configuration cache on, an edit to a source keeps the entry, unless it moves a package
  or, in a selecting run, the change set or its types. Map: left alone.
- Gradle: a file in a build directory that a copy names (`from("x")`) counts once it is there, with the
  configuration cache on too. Map: left alone.
