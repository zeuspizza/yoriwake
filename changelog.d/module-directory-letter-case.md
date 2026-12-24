### Fixed

- **macOS and Windows: 0.12.0 can leave out a test, with the build green,** where the build names another module's folder in
  other upper and lower case letters than the disk (`../Lib` for `lib`) and the tests get to it only that way: an input or a
  system property of the test task, the test classpath, a copy task, or a file the test project's script reads. Map: left
  alone.
