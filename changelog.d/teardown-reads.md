### Fixed

- A teardown that is first in its JVM to read a moved classpath file or an ignored path, or to use a
  changed jar, reruns its class, also as the JVM's last. Map: left alone.
