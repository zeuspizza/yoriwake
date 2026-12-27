### Added

- Gradle: the doctor offers `otherModulesStrict` where a task before the tests gets what it reads late (`doFirst`,
  `taskGraph.whenReady`), as a change in another module could leave its tests out. Map: left alone.
