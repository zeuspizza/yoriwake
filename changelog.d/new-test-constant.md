### Fixed

- A new test class with a private constant no longer runs every test, a refused one says why, and
  an edited one no longer runs its whole JVM. Map: left alone.
- A new test class, and a deleted or moved class source, also run the tests that listed its
  directory; 0.11.0 could leave them out. Map: until recorded again, each runs every test.
