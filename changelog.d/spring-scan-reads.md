### Changed

- On Java 24 and later, a Spring 7 scan's reads no longer count as uses, so a method-body change
  runs only the tests whose context loads the class. Map: one recorded on Java 24+ with Spring 7
  keeps counting its scan reads as uses until recorded again.
