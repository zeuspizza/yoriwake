### Fixed

- `buildOutputStrict`: a file listed in `secretNames` after the recording leaves no digest in
  `selection.tsv`; a complement then runs every test. Map: left alone.
- Maven: under `jvmArgumentsStrict` a relative argument file is found in a relative `<workingDirectory>`
  of a module; every test ran before. Map: left alone; the next recording lets such a module narrow.
- Maven: a selecting run that is refused, or has no map, fails on no test under `failIfNoTests`, as
  without yoriwake. Map: left alone.
