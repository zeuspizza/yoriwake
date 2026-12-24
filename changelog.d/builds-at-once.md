### Fixed

- **0.12.0 can leave out a test, with the build green,** where two builds run the same tests in one checkout at once, also
  from two machines: two recordings in different environments; both with `yoriwake.complement`; on Gradle, both with
  `yoriwake.isolatedCaptureBudget` and different values; on Gradle, two selecting builds whose test task's `doFirst` sets
  other system properties in each, with a complement run after them. A run beside another now keeps no coverage. Map: left
  alone; record once more if two recordings overlapped.
