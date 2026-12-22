### Fixed

- A test of a `@ParameterizedClass` inside a JUnit Platform `@Suite`, pinned by tag or method name,
  could be left unrun, in 0.10.0 too: such a class now always runs. Map: left alone.
