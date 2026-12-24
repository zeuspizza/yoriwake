### Added

- `raw/last-run.json` lists the failures of plain JUnit 4 and TestNG runs too. Map: left alone.

### Fixed

- Plain TestNG: a test that skips itself is no longer recorded as failed. Map: from the next recording on.
