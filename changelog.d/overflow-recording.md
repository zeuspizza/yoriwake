### Fixed

- A test that expects a `StackOverflowError` no longer stops the recording of what later tests on its
  thread read. Map: left alone; record again if your suite has one.
