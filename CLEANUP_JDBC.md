# Pre-Phase 5 Cleanup: Replace Unused JPA with `spring-boot-starter-jdbc`

Since Phases 1–4 use pure `JdbcClient` with explicit PostgreSQL SQL (`FOR UPDATE`, `FOR UPDATE SKIP LOCKED`, `ON CONFLICT DO NOTHING`) and zero JPA `@Entity` classes, removing `spring-boot-starter-data-jpa` eliminates Hibernate's startup overhead and saves ~40–60 MB of container RAM.

## 1. Update `pom.xml`

Replace `spring-boot-starter-data-jpa` with `spring-boot-starter-jdbc`:

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-jdbc</artifactId>
</dependency>
```

## 2. Update `src/main/resources/application.yml`

Remove the unused `spring.jpa` block completely. With Hibernate removed, `open-in-view` no longer exists—JDBC connections are only acquired for the exact duration of each `@Transactional` or `JdbcClient` call and are never held open during SSE streams.

## 3. Verify Cleanup

```bash
mvn clean verify
```

Confirm all Phase 0–4 integration tests (`ContextLoadsIT`, `Phase1AuthAndEvalIT`, `Phase2OrdersAndPaymentsIT`, `Phase3LocationAndDispatchIT`, `Phase4TrackingIT`) pass with faster startup and lower memory usage.
