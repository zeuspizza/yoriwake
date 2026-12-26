### Fixed

- Maven: a path into another module handed to the tests counts also in a checkout whose own path holds a
  space or a comma, in a list or a `file:` URL, and in an argument file. Map: left alone.
- Gradle: the same for a path in a list of files or between `;` or `|`, and in a checkout whose own path
  holds a comma. Map: left alone.
