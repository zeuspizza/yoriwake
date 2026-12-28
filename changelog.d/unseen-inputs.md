### Fixed

- `javaAgentStrict`: an argument file that cannot be read as the test JVM starts counts as a Java agent. Map: left
  alone; one recorded while a file could not be read runs every test until recorded again.
- `doFirstEnvironmentStrict`: a build edit runs every test of a Gradle task with a listener of its own. Map: left
  alone.
