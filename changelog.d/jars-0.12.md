### Fixed

- Tests on the module path all run when a bumped library changes its module or adds a package. Map: left alone.
- A library jar that gains or loses its directories' entries counts as changed, and so does a jar the
  `doFirst` of a Gradle complement run writes. Map: left alone.
