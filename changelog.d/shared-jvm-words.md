### Added

- A run whose tests ran mostly for sharing a test JVM with the change says so, and names the setting
  that can narrow it. Map: left alone.

### Fixed

- `isolatedCaptureBudget` with a requested full run (`fullRunBranches`) records again over its own map.
  Map: left alone.
- Maven: `isolatedCapture` no longer starts a JVM per test class on a selecting run, nor when that run
  has to record: record once without `select`. Map: left alone.
