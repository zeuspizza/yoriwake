### Fixed

- A pin (`alwaysRun`, a scoped `dependsOn`) on a JUnit 3 `suite()` class that only a JUnit 4 `Suite`
  runs keeps its tests, also where `suite()` returns `new TestSuite(X.class)`. Map: left alone.
