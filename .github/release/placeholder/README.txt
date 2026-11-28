FyrQL - https://github.com/FyrQL/FyrQL

This JAR stands in for the Javadoc or the sources of a module that has no public API of
its own, or no sources of its own:

- fyrql-codegen and fyrql-optimizer hold internal classes only; their sources are in their
  own sources JARs.
- fyrql-jdbc-all, fyrql-flight-sql-all and fyrql-pgwire-all put the other modules into
  one JAR; their sources and Javadoc are those of these modules.

The API for applications is documented in the Javadoc of fyrql-engine, fyrql-jdbc,
fyrql-config, fyrql-arrow, fyrql-flight-sql, fyrql-pgwire, fyrql-spring-boot-starter and
the connectors, and the SPI for connectors in that of fyrql-connector-spi and fyrql-core.
The section Compatibility of the manual lists the packages of both:
https://github.com/FyrQL/FyrQL/blob/master/docs/manual.md#compatibility
