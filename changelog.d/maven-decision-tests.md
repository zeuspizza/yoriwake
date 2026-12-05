### Fixed

- Maven: a JaCoCo agent whose options quote a value with a space (`destfile="a b"`) keeps the options after it. Map: one recorded under an argLine with quotes runs every test once; one under `JDK_JAVA_OPTIONS` keeps its scope until recorded again.
