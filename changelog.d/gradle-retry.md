### Fixed

- A test retry always runs a failed test again, Gradle 9.10's own included (tried on its previews), for which `last-run.json` marks a pass and `narrowPlainRunners` leaves classes out. Map: left alone.
- Gradle 9.1, 9.2 and 9.6: with `isolatedCapture`, classes without a test share a JVM. Map: left alone.
