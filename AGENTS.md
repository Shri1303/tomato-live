# AGENTS.md — Coding Standards & AI Assistant Rules

This file defines strict architectural, coding, and verification rules for any AI coding assistant working on **Tomato Live**.

---

## 1. Tech Stack & Version Constraints

* **Java 21 LTS** with Virtual Threads (`spring.threads.virtual.enabled=true`).
* **Spring Boot 4.2.1** (Web MVC, JPA, Security, Validation, Data Redis).
* **Jackson 3:** Use `tools.jackson.*` (do **not** import legacy `com.fasterxml.jackson.*` unless explicitly required by a third-party dependency).
* **OpenAPI:** `springdoc-openapi-starter-webmvc-ui:3.3.0` mounted at `/docs`.
* **Redis Queue:** `redisson-spring-boot-starter:4.9.0`.
* **AI Support:** Spring AI `2.1.0` (`@Tool` callbacks).

---

## 2. Architectural Boundaries (DO NOT VIOLATE)

1. **No Dispatch in HTTP Threads:** Marking an order `READY` must **only** commit the DB state and enqueue a `DispatchJob` via `TransactionSynchronizationManager.afterCommit()`. Never run rider search inside a controller or HTTP thread.
2. **Strict Lock Ordering:** In `OfferService.acceptOffer`, always acquire PostgreSQL `SELECT ... FOR UPDATE` locks in the exact order: `orders` $\rightarrow$ `riders` $\rightarrow$ `offers` to prevent deadlocks.
3. **No Network Calls Inside `@Transactional`:** Never call Redis, LLM APIs, or external HTTP services while holding an open PostgreSQL transaction/row lock.
4. **Raw Webhook Body:** `POST /api/payments/webhook` must accept `@RequestBody byte[] rawBody` and verify HMAC-SHA256 using `MessageDigest.isEqual` *before* deserializing JSON.
5. **No Reactive WebFlux:** Keep the codebase strictly imperative Spring Web MVC + Virtual Threads. Do not mix `Mono`/`Flux` or WebFlux starters.
6. **Package-by-Feature Isolation:** Keep code organized under `com.tomato.live.{common,eval,order,payment,location,dispatch,tracking,support}`. Cross-module access must go through service interfaces, never another module's repository directly.

---

## 3. Coding Standards

* Use Java `record` types for all request/response DTOs, queue job payloads, and SSE event payloads.
* Enforce Bean Validation (`@Valid`, `@NotNull`, `@Positive`) on all controller inputs.
* Never return raw entities from controllers; always map to DTOs.
* All errors must flow through `GlobalExceptionHandler` (`@RestControllerAdvice`) using one consistent JSON error envelope.
* All database schema changes must be added as numbered Flyway SQL migrations (`src/main/resources/db/migration/V{n}__*.sql`). Never use `spring.jpa.hibernate.ddl-auto=update`.

---

## 4. Build & Verification Commands

Run these commands after making changes:

```bash
# Compile and run unit tests
./mvnw test

# Run full build including Testcontainers integration & concurrency tests
./mvnw verify
```

Always verify that `DispatchConcurrencyIT`, `OrderLifecycleIT`, and `PaymentWebhookIT` pass before marking any dispatch or state-machine task complete.