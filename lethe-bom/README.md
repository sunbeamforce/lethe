# lethe-bom

**Bill of materials.** Import it to keep every Lethe module on one version.

<!-- verified-by: tools/consumer-smoke/maven/pom.xml -->
```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>com.sunbeamforce</groupId>
      <artifactId>lethe-bom</artifactId>
      <version>0.1.0</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>
```

Published. Part of [Lethe](https://github.com/sunbeamforce/lethe), a PostgreSQL-compatible database for tests on the JVM (Apache-2.0, experimental). Not affiliated with or endorsed by the PostgreSQL project.
