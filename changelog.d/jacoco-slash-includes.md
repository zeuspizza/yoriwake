### Fixed

- JaCoCo `includes` and `excludes` written with slashes (`org/acme/**`) count as JaCoCo reads them:
  such includes ran every test on every change. Map: run all tests once to record it again.
