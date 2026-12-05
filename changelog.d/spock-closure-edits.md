### Changed

- A closure added to a Spock feature runs that specification, not every test, unless its file
  holds an `@IgnoreIf` or `@Requires` condition. Map: left alone.
