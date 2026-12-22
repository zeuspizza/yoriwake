### Fixed

- Vintage: a reached test could be left unrun, in 0.10.0 too, under a runner that filters its own way,
  or when a `Suite` lists a class twice. A class whose runner is not on the reference's list (one of
  your own, `DataProviderRunner`, `cucumber.api.junit.Cucumber`) now runs whole when one of its tests
  is to run, and is still left out when none is. Map: left alone.
