### Added

- `jvmArgumentsStrict`, `zoneAndLocaleStrict` and `environmentReadsStrict` compare the test JVM's options,
  the machine's time zone and locale, and every variable the tests read by name; the doctor offers each,
  `strict` turns them on. Map: one recorded without one of them runs every test once under it.
- `doFirstEnvironmentStrict` (Gradle) compares what the test task's `doFirst` actions set; the doctor
  offers it, `strict` turns it on. Map: one recorded without it runs every test once under it.
