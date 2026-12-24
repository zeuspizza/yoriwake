### Changed

- Gradle: a directory the tasks before the tests read is no longer gone through again for each test
  task, unless a condition filters it: a selecting run configures faster. Map: left alone.
- Gradle: a file a `taskGraph.whenReady` action writes counts as read by a task before the tests, whichever
  test task asked first. Map: left alone.
