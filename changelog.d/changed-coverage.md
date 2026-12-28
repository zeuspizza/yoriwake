### Added

- `yoriwakeChangedCoverage` reports the changed lines no recorded test executes. Map: a new file, `line-coverage.tsv`.
- Opt-in `maxUncoveredChangedLines` fails that report for lines this commit's recording shows no test ran. Map: left alone.
- The report lists the recorded tests that execute each changed class. Map: left alone.
