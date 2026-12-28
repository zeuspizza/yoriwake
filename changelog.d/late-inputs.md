### Added

- Gradle: the doctor offers `otherModulesStrict` where a task before the tests gets late (`doFirst`) what it reads. Map: left
  alone.

### Fixed

- Gradle 9: the doctor no longer hangs where the tests depend on another project's task by its path. Map: left alone.
