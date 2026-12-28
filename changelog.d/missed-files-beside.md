### Fixed

- Missed test, since 0.1.0: it starts an ignored or untracked script whose executable bit changed. Map: left alone;
  seen once recorded again.
- Missed test, Gradle, since 0.5.0: it reads what a `mustRunAfter` task makes without declaring outputs. Map: left
  alone.
