# Tomato Live: Phase-Wise Implementation Plan (Java 21 + Spring Boot 4.2)

This guide tracks the **Tomato Live** backend across 6 focused phases, aligned with the actual SQL-first (`JdbcClient`) and Redis ZSET/sweeper architecture.

---

## Pinned Tech Baseline

* **Java:** 21 LTS (`spring.threads.virtual.enabled=true`)
* **Spring Boot:** `4.2.1` (`webmvc`, `jdbc`, `flyway`, `data-redis`, `security`, `oauth2-resource-server`, `validation`)
* **Spring AI:** `2.1.1` (BOM wired; provider starter enabled in Phase 5)
* **OpenAPI:** `springdoc-openapi-starter-webmvc-ui:3.3.0` (mounted at `/docs`)
* **Queue:** `redisson-spring-boot-starter:4.9.0` (`RBlockingQueue`) + Redis ZSET retries
* **Database & Cache:** PostgreSQL 16 + Redis 7 (Docker Compose & Testcontainers 2.x)

---

## Phase 0: Project Scaffolding, Infra & Schema ✅

* [x] Initialize public GitHub repo (`tomato-live`) with `.gitignore`.
* [x] Configure `pom.xml`, `docker-compose.yml`, `.env.example`, and `application.yml`.
* [x] Write `V1__init_schema.sql` with partial unique indexes and capacity `CHECK` constraints.
* [x] Verify startup, Flyway migration, and Redis/Redisson connectivity via `ContextLoadsIT`.

---

## Phase 1: Auth, Unified Errors, `/docs` & Eval Hook (M1 + Hooks) ✅

* [x] Implement `TomatoProperties` and `OpenApiConfig` (`/docs` with Bearer JWT scheme).
* [x] Implement `ApiException`, `ProblemDetailFactory`, and `GlobalExceptionHandler` (RFC 9457).
* [x] Implement stateless HS256 JWT auth (`JwtService`, `SecurityConfig`, `CurrentActor`, `Role`).
* [x] Implement `POST /api/eval/actors` gated by `tomato.eval.hooks-enabled=true`.
* [x] Verify with `Phase1AuthAndEvalIT`.

---

## Phase 2: Order State Machine, Idempotency & Payment Webhook (M2 + M6) ✅

* [x] Implement `OrderStateMachine`, `OrderRepository` (`JdbcClient`), `OrderService`, and `OrderController`.
* [x] Enforce `Idempotency-Key` via `ON CONFLICT (customer_id, idempotency_key) DO NOTHING`.
* [x] Implement `WebhookSignatureVerifier` (raw `byte[]`, constant-time HMAC-SHA256, ±300s replay window) and `PaymentWebhookService`.
* [x] Publish `OrderReadyEvent` and `OrderStatusChangedEvent` for downstream modules.
* [x] Verify with `Phase2OrdersAndPaymentsIT` (including parallel idempotency race).

---

## Phase 3: Rider Locations, Async Dispatch & Concurrency Races (M3 + M4 + G1) ✅

* [x] Implement `RiderLocationService` (Redis `GEOADD`/`GEOSEARCH`, 60s heartbeat TTL, throttled DB sync) and `POST /api/riders/:id/location`.
* [x] Implement `DispatchQueueService` (Redisson `RBlockingQueue` + Redis ZSET retry backoff).
* [x] Implement `DispatchOfferTxService` (`orders` → `riders` lock order, `SKIP LOCKED`), `DispatchWorker` (4 virtual threads), and `DispatchSweeper` (30s expiry + orphan recovery).
* [x] Implement `GET /api/riders/:id/offers` and `POST /api/riders/:id/offers/:offerId/accept`.
* [x] Verify with `Phase3LocationAndDispatchIT` (offline detection, timeout re-dispatch, late-accept `409`, and G1 parallel capacity/double-assign race tests).

---

## Phase 4: Live Tracking & Dynamic ETA (M5) ✅

* [x] Implement `EtaCalculator` (Haversine × 1.30 at 24 km/h + stage buffers).
* [x] Implement `TrackingEmitterRegistry` (`SseEmitter` + 15s keepalive heartbeats) and Redis Pub/Sub fan-out (`TrackingPubSubPublisher` / `TrackingPubSubSubscriber`).
* [x] Implement `GET /api/orders/:id/track` with immediate snapshot, live updates, and clean EOF on terminal states.
* [x] Permit `DispatcherType.ASYNC` in `SecurityConfig`.
* [x] Verify with `Phase4TrackingIT` (real HTTP SSE stream).
* [x] Cleanup: Swap `spring-boot-starter-data-jpa` for `spring-boot-starter-jdbc` and remove `spring.jpa` from `application.yml` (see `CLEANUP_JDBC.md`).

---

## Phase 5: Grounded AI Support & Load Simulator (M7 + G2) — Next

* [ ] Uncomment Spring AI provider starter in `pom.xml` and configure API key.
* [ ] Create read-only `OrderSupportTools` (`@Tool` methods for order details, status timeline, and live tracking/ETA snapshot).
* [ ] Implement deterministic ops delay classifier (`RESTAURANT_PREP_DELAY`, `RIDER_SHORTAGE`, `TRAFFIC_OR_RIDER_DELAY`, `ON_TIME`).
* [ ] Implement `POST /api/support/ask` with strict grounding system prompt.
* [ ] Build G2 `SimulatorRunner` (200–300 orders, 100 moving riders pinging every 5s, asserting 0 double assignments and 0 capacity violations).

---

## Phase 6: Dockerization, Live Deployment & Bonus Features (+30 pts)

* [ ] Write multi-stage `Dockerfile` (`eclipse-temurin:21-jre-alpine`, `-XX:MaxRAMPercentage=75.0`).
* [ ] Deploy live with `EVAL_HOOKS_ENABLED=true` and `PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test`.
* [ ] Optional Bonus (highest ROI first):
  1. Redis sliding-window rate limiter filter.
  2. 2-order route-compatible batching.
  3. Surge-aware radius/ETA adjustment.
