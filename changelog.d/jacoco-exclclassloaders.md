### Fixed

- Maven: `jacoco.exclClassLoaders` set as a property has no effect, and the build now says what to set. Map: left
  alone.
- Maven: a declined Failsafe keeps its own JaCoCo scope beside Surefire's. Map: left alone.
