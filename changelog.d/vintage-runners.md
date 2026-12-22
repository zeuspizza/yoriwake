### Fixed

- Vintage: a reached test could be left unrun, in 0.10.0 too, under a runner that filters its own way,
  or when a `Suite` lists a class twice. Only runners known to drop one test at a time are narrowed
  now, by exact class: one of your own, `DataProviderRunner` or `cucumber.api.junit.Cucumber` runs its
  class whole. Map: left alone.
