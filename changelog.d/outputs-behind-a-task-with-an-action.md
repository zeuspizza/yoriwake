### Fixed

- Gradle: **0.12.0 can leave out a test, with the build green,** where a build edit changes what a task writes,
  another task with an action stands between it and the test task, and a test only lists the folder, asks the
  file's size, or reads it outside the project. Such an edit now runs every test, but for the few tasks the
  reference names (jars, compilation). Map: left alone; the first build edit after the update can run every test.
