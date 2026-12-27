### Fixed

- `javaAgentStrict`: an argument file that cannot be read as the test JVM starts counts as a Java agent. Map: left alone; one
  recorded while such a file could not be read runs every test until it is recorded again.
