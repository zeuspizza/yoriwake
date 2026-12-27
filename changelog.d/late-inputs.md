### Added

- Gradle: the doctor offers `otherModulesStrict` where a task before the tests gets what it reads late (`doFirst`,
  `taskGraph.whenReady`), as a change in another module could leave its tests out. Map: left alone.

### Fixed

- Gradle 9: the doctor no longer hangs without the configuration cache where the tests depend on another project's task by its path.
  Map: left alone.
