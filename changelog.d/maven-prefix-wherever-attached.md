### Fixed

- Maven: `mvn yoriwake:doctor` and the other goals resolve where a module does not inherit the
  plugin's entry, as under a root POM that only aggregates. Map: left alone.
