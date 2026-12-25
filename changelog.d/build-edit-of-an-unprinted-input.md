### Fixed

- Gradle: **0.12.0 can leave out a test, with the build green,** where the test task's type, yours or a
  plugin's, overrides a method of `Test` such as `executeTests` to hand its tests something, and a build edit
  changes only that. A build edit now runs every test of such a task; Android's and Kotlin's types narrow as
  before. Map: left alone; record once more before you give such a task the plain `Test` type.
