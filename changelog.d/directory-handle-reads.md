### Fixed

- A file a test opens through a `SecureDirectoryStream`, by its name in a directory held open, counts
  as read. Map: left alone; the reads count once it is recorded again.
