### Fixed

- Gradle's configuration cache: explain, query and doctor store no inherited variable's value, and keep their entry when
  one changes unless the build sets variables on the test task. Map: left alone.
- Gradle, `nestedLauncherStrict`: explain and query read a relative options file from the tests' working directory. Map: left alone.
