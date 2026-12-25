### Fixed

- Gradle: a change to another module's file runs every test when a `doFirst` of the test task, a convention
  plugin's for example, hands the tests a path to that module (`path-handed-late`). Map: left alone.
- Gradle: a path the test task hands the tests into another module counts also in a checkout whose own path
  holds a comma or a `=`. Map: left alone.
