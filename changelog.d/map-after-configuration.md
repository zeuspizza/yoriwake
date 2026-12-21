### Fixed

- A map replaced after its change set was computed no longer leaves tests out. A Gradle build that
  restores its map in a task or `doFirst` runs every test: restore it before the build starts. Map: left alone.
