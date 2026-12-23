### Fixed

- Maven: `mvn package -DskipTests yoriwake:<doctor|explain|query>` answers as the selecting build
  would, but for a POM edit; the MCP server's query runs `package` too. Map: left alone.
