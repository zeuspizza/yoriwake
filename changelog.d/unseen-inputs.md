### Fixed

- `javaAgentStrict`: an argument file that cannot be read as the test JVM starts counts as a Java agent. Map: left alone; one
  recorded while such a file could not be read runs every test until it is recorded again.
- Gradle, `doFirstEnvironmentStrict`: a build edit runs every test of a task that has a listener of its own (`beforeSuite`,
  `addTestListener`), and the doctor names it. Map: left alone.
- macOS: a test that only asks whether `straße.md` exists runs when you add `STRASSE.md`. Map: left alone.
- Maven: a build that sets `jacoco.exclClassLoaders` as a property is told that it has no effect and what to set, and a declined
  Failsafe keeps its own JaCoCo scope beside Surefire's. Map: left alone.
- The doctor no longer says that an untracked file of a module the test task does not run with runs every test. Map: left alone.
