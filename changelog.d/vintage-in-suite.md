### Fixed

- A reached JUnit 3 `suite()` test inside a Platform `@Suite`, or run by JUnit's `SuiteMethod`,
  could be left unrun. Map: left alone.
- An engine Yoriwake does not know, run through a `@Suite` (Cucumber), gets the wider test-class
  rule. Map: applies from the next recording.
