### Added

- `dependsOn(task, glob, tests...)` runs the named tests, not the whole task, when the glob matches a
  change that does not run everything anyway. Map: left alone.
