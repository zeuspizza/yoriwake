### Fixed

- `buildOutputStrict`: a file listed in `secretNames` after the recording leaves no digest in
  `selection.tsv`; a complement then runs every test. Map: left alone.
