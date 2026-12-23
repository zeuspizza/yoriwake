### Added

- `jvmArgumentsStrict` compares the test JVM's options and `JAVA_TOOL_OPTIONS`; the doctor offers
  it, `strict` turns it on. Map: one recorded without it runs every test once under it.
- `zoneAndLocaleStrict` compares the machine's time zone and locale where the build sets none; the
  doctor offers it, `strict` turns it on. Map: one recorded without it runs every test once under it.
- `environmentReadsStrict` compares every variable the tests read by name; the doctor offers it,
  `strict` turns it on. Map: one recorded without it runs every test once under it.
