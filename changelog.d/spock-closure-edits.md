### Changed

- A closure added to a Spock feature runs that specification, not every test; a new `@IgnoreIf` or
  `@Requires` closure still runs everything. Map: left alone.
