### Security

- A killed `isolatedCaptureBudget` recording no longer leaves the test JVM's arguments, passwords
  included, beside the map, and the next one runs every test. Map: left alone; an old file is deleted.
