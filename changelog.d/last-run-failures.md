### Added

- `raw/last-run.json` says after each run which tests failed, which changed classes each ran, and how
  it ended when the map was recorded; for plain JUnit 4 and TestNG too. Map: left alone.

### Fixed

- Plain TestNG: a test that skips itself is no longer recorded as failed. Map: from the next recording on.
