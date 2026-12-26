# Tomato Live: System Architecture & Architectural Decision Records (ADRs)

## 1. System Overview & Scale Profile

**Tomato Live** is a real-time food delivery dispatch and live tracking backend designed for a single city handling **50,000 orders/day** (~0.6 orders/sec average, peaking at **5–10 orders/sec** during lunch/dinner rushes).

### Key Performance & Correctness Targets

* **Burst Load (Evaluation Benchmark):** 300 orders and 100 active riders in 2 minutes (~2.5 orders/sec + 20 location pings/sec).
* **Dispatch Latency:** Assign the nearest available (or route-compatible batched) rider within seconds of an order reaching `READY`.
* **Strict Consistency:** Zero double assignments (1 order -> max 1 rider) and strict rider capacity enforcement (`active_order_count <= capacity`).
* **Location Freshness:** Rider pings every 5 seconds; silent riders marked offline after 60 seconds; zero PostgreSQL reads for idle riders on 5-second pings.
* **Real-Time Tracking:** Sub-second push of rider coordinates, order status, and recalculated Haversine ETA to customers over SSE with zero virtual-thread pinning.

---

## 2. Technology Stack (Java 21 + Spring Boot 4.2.1)

Tomato Live is a **Java 21 + Spring Boot 4.2.1 (Web MVC + Virtual Threads)** Modular Monolith backed by **PostgreSQL 16** and **Redis 7**. Enabling `spring.threads.virtual.enabled=true` lets imperative Spring MVC + JDBC code scale to thousands of concurrent SSE connections and 5-second location pings without reactive WebFlux complexity.

### Exact Dependencies (`pom.xml`)

| Layer | Dependency | Purpose |
| :--- | :--- | :--- |
| **Core & Web** | `spring-boot-starter-webmvc`, `spring-boot-starter-validation`, `spring-boot-starter-actuator` | REST APIs, `SseEmitter` streaming, Bean Validation (`@Valid`), RFC 9457 `ProblemDetail` errors |
| **Auth & Security** | `spring-boot-starter-security`, `spring-boot-starter-security-oauth2-resource-server` | Stateless HS256 JWT auth (`NimbusJwtEncoder`/`Decoder`) with role guards (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`) |
| **OpenAPI Docs** | `springdoc-openapi-starter-webmvc-ui:3.3.0` | Auto-generated OpenAPI 3.1 UI mounted at `/docs` |
| **Persistence** | `spring-boot-starter-jdbc` (`JdbcClient`), `spring-boot-starter-flyway`, `postgresql` | SQL-first persistence, explicit `FOR NO KEY UPDATE` / `SKIP LOCKED`, `RETURNING`, writable CTEs, Flyway V1–V3 |
| **Redis** | `spring-boot-starter-data-redis` (Lettuce) | `GEOADD`/`GEOSEARCH`, pipelined 5s writes, 60s heartbeat TTLs, native `LPUSH`/`BRPOP` dispatch queue, `ZSET` retries, Pub/Sub fan-out, active-order Set gate, Lua rate limiting |
| **AI Support** | `spring-ai-bom:2.1.1` + `spring-ai-starter-model-openai` | Grounded `@Tool` calling against read-only order/tracking/delay services |
| **Testing** | `spring-boot-starter-test`, `spring-boot-testcontainers`, `testcontainers-postgresql` | Real PostgreSQL 16 + Redis 7 concurrency, webhook, SSE, AI support, and bonus integration tests |

### Container & Runtime Tuning

* Deployed as a multi-stage `eclipse-temurin:21-jre-alpine` non-root container with `-XX:MaxRAMPercentage=75.0 -XX:+UseG1GC -XX:+ExitOnOutOfMemoryError`.
* Dropping Hibernate/JPA and Redisson in favor of `spring-boot-starter-jdbc` and native Lettuce keeps memory footprint lean inside a 512 MB container and avoids OSIV connection leaks and redundant Redis connection pools.
* `spring.task.scheduling.pool.size: 4` isolates the 2-second `DispatchSweeper` from the 15-second SSE keep-alive heartbeat scheduler.

---

## 3. High-Level Architecture & Module Layout

```text
                        ┌───────────────────────────────────────┐
                        │     Spring MVC + Virtual Threads      │
                        │ (JWT Security, Rate Limit, SSE, /docs)│
                        └───────┬───────────┬───────────┬───────┘
                                │           │           │
          ┌─────────────────────┘           │           └─────────────────────┐
          ▼                                 ▼                                 ▼
┌───────────────────┐             ┌───────────────────┐             ┌───────────────────┐
│   order & payment │             │     location      │             │      support      │
│      modules      │             │      module       │             │   (Spring AI)     │
└─────────┬─────────┘             └─────────┬─────────┘             └─────────┬─────────┘
          │                                 │                                 │
          │ (@Transactional + AfterCommit)  │ (Pipelined GEOADD + SETEX 60s)  │ (@Tool Read-Only)
          ▼                                 ▼                                 ▼
┌───────────────────┐             ┌───────────────────┐             ┌───────────────────┐
│    PostgreSQL     │             │  Redis (Lettuce)  │             │    LLM Provider   │
│ (Orders, Offers,  │◄───────────►│ (GEO, LPUSH/BRPOP,│             │  (Tool Calling)   │
│  Users, Webhooks) │             │  Retry ZSET, Lua, │             └───────────────────┘
└─────────▲─────────┘             │  Active Set,      │
          │                       │  Pub/Sub)         │
          │ (FOR NO KEY UPDATE /  └─────────▲─────────┘
          │  SKIP LOCKED / CTE)             │ (BRPOP Queue & Fan-Out SSE)
          │                                 │
┌─────────┴─────────────────────────────────┴─────────┐
│             dispatch module (Async Worker)          │
│ (Surge/Batch Scoring, Offer Creation, 30s Sweeper)  │
└─────────────────────────────────────────────────────┘
```

### Package-by-Feature Layout (`com.tomato.live`)

```text
src/main/java/com/tomato/live/
├── common/
│   ├── config/          # TomatoProperties, OpenApiConfig (/docs)
│   └── error/           # ApiException, ProblemDetailFactory, GlobalExceptionHandler
├── auth/                # Role, CurrentActor, JwtService, SecurityConfig, AuthController
├── eval/                # EvalDtos, EvalService (batch Redis GEO pre-seeding), EvalController
├── ratelimit/           # RateLimitProperties, RedisSlidingWindowRateLimiter (Lua), RateLimitInterceptor
├── order/               # OrderStatus, OrderStateMachine, OrderRepository (JdbcClient), OrderService, OrderController
├── payment/             # WebhookSignatureVerifier, PaymentWebhookService, PaymentWebhookController
├── location/            # RiderLocationService (Pipelined Redis GEO + 60s TTL), RiderLocationController
├── dispatch/            # DispatchQueueService (Lettuce BRPOP + ZSET), DispatchOfferTxService, DispatchScoringService, DispatchWorker, DispatchSweeper, RiderDispatchController, DispatchMetricsController
├── tracking/            # EtaCalculator, TrackingEmitterRegistry (ReentrantLock), Redis Pub/Sub Publisher/Subscriber (per-order FIFO), TrackingService (Redis active-order gate), OrderTrackingController
└── support/             # SupportController, SupportService, OrderSupportTools (@Tool), DelayClassifier, SupportRepository
```

---

## 4. Core Component Designs

### 4.1 Order State Machine & Idempotency (M2)

* **Legal Transitions:**
  * `PLACED` $\rightarrow$ `ACCEPTED` (only after `payment_status == 'SUCCEEDED'`) or `CANCELLED`
  * `ACCEPTED` $\rightarrow$ `READY` (restaurant) or `CANCELLED`
  * `READY` $\rightarrow$ `PICKED_UP` (assigned rider) or `CANCELLED` (restaurant/admin only)
  * `PICKED_UP` $\rightarrow$ `DELIVERED` (assigned rider)
* **Idempotent Creation:** `POST /api/orders` requires `Idempotency-Key`. On the hot path, `OrderRepository.insertOrderIdempotent` executes `INSERT ... ON CONFLICT (customer_id, idempotency_key) DO NOTHING RETURNING *`, returning `201 Created` on first insert and `200 OK` with the original order on retries.
* **Single-Round-Trip Transitions:** `transitionStatus` locks only the `orders` row (`FOR NO KEY UPDATE OF o` on the restaurant join), applies `UPDATE ... RETURNING *`, and frees rider capacity via a single guarded `UPDATE riders SET active_order_count = active_order_count - 1 WHERE id = :riderId AND active_order_count > 0`.

### 4.2 Payment Webhook Verification (M6)

* **Raw Body Capture:** `POST /api/payments/webhook` accepts `@RequestBody byte[] rawBody` so JSON whitespace is untouched before HMAC verification.
* **Signature & Replay Check:** Verifies `HMAC-SHA256(whsec_aiopen_r2_test, t + "." + rawBody)` with `MessageDigest.isEqual` and rejects timestamps outside $\pm 300\text{s}$ (`401`).
* **Transactional Deduplication:** Locks the order row (`FOR NO KEY UPDATE`), inserts the provider event ID into `payment_events` (`ON CONFLICT (id) DO NOTHING`), and marks `payment_status = 'SUCCEEDED'`.

### 4.3 Rider Location, Pipelining & Offline Detection (M3)

* **Write Path:** `POST /api/riders/:id/location` checks a Redis `SETNX` gate to throttle PostgreSQL `riders` updates to once every ~20s, then pipelines `GEOADD` (`tomato:riders:geo`), 60-second heartbeat `SETEX` (`tomato:rider:heartbeat:<id>`), latest-location hash `HSET`, and `EXPIRE` in a **single Redis round-trip**.
* **Eval Pre-Seeding:** `POST /api/eval/actors` inserts riders as `ONLINE` in PostgreSQL and batch-seeds Redis GEO + heartbeats inside `TransactionSynchronization.afterCommit()` so eval riders are immediately dispatchable.
* **Offline Detection:** `findNearbyOnlineRiders` filters `GEOSEARCH` candidates via `MGET` on heartbeat keys and prunes stale members. `DispatchSweeper` reconciles silent riders to `OFFLINE` in PostgreSQL.

### 4.4 Async Dispatch Queue, Surge/Batch Scoring & Sweeper (M4 + Bonus)

Dispatch **never** runs inside the HTTP request thread:

1. **Enqueue on `READY`:** `DispatchOrderEventListener` listens via `@TransactionalEventListener(phase = AFTER_COMMIT)` and pushes `orderId` to Redis (`LPUSH tomato:dispatch:queue`).
2. **Dispatch Worker (`DispatchWorker`):** 4 virtual-thread workers block on native Lettuce `BRPOP` (`timeout = 1s`), query Redis `GEOSEARCH` + lock-free capacity pre-filtering *outside* `@Transactional`, and rank candidates via `DispatchScoringService`.
3. **Surge-Aware 2-Order Batching:** `DispatchScoringService` evaluates city demand/supply ratio (cached for 2s on the hot path, live on `GET /api/dispatch/metrics`), expands search radius during surge, gives a distance bonus to route-compatible riders (pickup detour $\le 400\text{m}$, drop-off separation $\le 1.5\text{km}$), and penalizes mismatched routes while preserving pure nearest-first ordering for idle fleets.
4. **Deadlock-Free Offer Creation:** `tryCreateOffer` locks `orders` first (`FOR NO KEY UPDATE`), loads all existing offers in one query, and iterates ranked candidates using `FOR NO KEY UPDATE SKIP LOCKED` on `riders`. Contended or rider-less orders back off in Redis `ZSET` (`tomato:dispatch:retry`).
5. **30-Second Expiry & Safety-Net Sweeper (`DispatchSweeper`):** Runs every 2s (250ms in tests):
   * Expires `PENDING` offers past `expires_at` using `FOR NO KEY UPDATE SKIP LOCKED` and re-enqueues their `order_id`.
   * Promotes due retries from `tomato:dispatch:retry` via atomic `ZREM`.
   * Re-enqueues orphaned `READY` orders using partial index `idx_orders_ready_unassigned`.
6. **Atomic Acceptance (`POST /api/riders/:id/offers/:offerId/accept`):**
   * Acquires `FOR NO KEY UPDATE` locks in strict order (`orders` $\rightarrow$ `riders` $\rightarrow$ `dispatch_offers`), validates `expires_at > NOW()`, `rider_id IS NULL`, and `active_order_count < capacity`, and commits all three updates in a **single writable CTE** (`commitOfferAcceptance`).

### 4.5 Live Tracking, Active-Order Gate & Zero-Pinning SSE (M5)

* **Idle-Rider DB Isolation:** `TrackingService` maintains a Redis Set per rider (`tomato:rider:active-orders:<id>`), hydrated on `ApplicationReadyEvent` and updated on `OrderAssignedEvent` and terminal `OrderStatusChangedEvent`. On 5-second location pings, an `O(1)` `SCARD` check returns immediately for idle riders—producing **zero PostgreSQL queries**.
* **Zero Virtual-Thread Pinning:** `TrackingEmitterRegistry` pairs each `SseEmitter` with a `ReentrantLock` (never `synchronized`) so blocking socket writes unmount cleanly on Java 21 virtual threads. Heartbeats run on virtual threads using `tryLock()`.
* **Async Per-Order FIFO Pub/Sub Fan-Out:** `TrackingPubSubSubscriber` immediately hands off Redis Pub/Sub frames (`tomato:track:order:*`) to a virtual-thread per-order serial queue so a slow customer socket never stalls other orders while preserving exact event ordering per order.
* **ETA Calculation:** `EtaCalculator` computes Haversine distance $\times 1.30$ (road tortuosity) at 24 km/h plus stage-aware prep/pickup buffers.

### 4.6 Grounded AI Support & Ops Delay Classification (M7)

* **Strict Grounding & Isolation:** `POST /api/support/ask` creates a request-scoped `OrderSupportTools` bound to `CurrentActor` (preventing cross-customer prompt injection) with 3 read-only `@Tool` methods (`getOrderSnapshot`, `getLiveTrackingAndEta`, `diagnoseOrderDelay`).
* **Delay Classification:** `DelayClassifier` deterministically classifies `PAYMENT_PENDING`, `RESTAURANT_CONFIRMATION_DELAY`, `KITCHEN_PREP_DELAY`, `DISPATCH_NO_RIDER`, `DISPATCH_TIMEOUT_RETRIES`, `PICKUP_DELAY`, `RIDER_OFFLINE`, `TRANSIT_DELAY`, `ORDER_CANCELLED`, or `NONE`, persisting every classification in `support_delay_classifications` (`V2`).

### 4.7 Redis Lua Sliding-Window Rate Limiter (Bonus)

* `RateLimitInterceptor` executes an atomic Lua sliding-window counter (`tomato:rl:*`) in one Redis round-trip per request, emitting `X-RateLimit-Limit`, `X-RateLimit-Remaining`, and `Retry-After` on `429 RATE_LIMIT_EXCEEDED`.
* Exempts `/api/eval/**`, `/api/payments/webhook`, `/docs`, and `/actuator/health`. Thresholds are tuned (`orders: 500/min`, `default: 1000/min`, `location: 60/min`, `support: 30/min`) so the 300-order / 2-minute simulator never trips `429`.

---

## 5. Architectural Trade-Offs (ADRs)

| Decision Area | Chosen Approach | Alternative Considered | Why We Chose It |
| :--- | :--- | :--- | :--- |
| **Data Access** | **Spring `JdbcClient` (SQL-first)** | Spring Data JPA / Hibernate | Direct control over `FOR NO KEY UPDATE SKIP LOCKED`, `RETURNING`, and writable CTEs; zero OSIV/lazy-loading bugs; lower RAM. |
| **Redis Client & Queue** | **Native Lettuce (`LPUSH`/`BRPOP` + `ZSET`)** | Redisson / Kafka | Single Redis client and connection pool; saves 30–50 MB RAM; avoids deprecated `RDelayedQueue`; durable 30s expiry lives in PostgreSQL. |
| **Concurrency Model** | **Spring Web MVC + Virtual Threads + `ReentrantLock`** | Spring WebFlux | Imperative JDBC code scales to thousands of SSE streams while `ReentrantLock` prevents JDK 21 carrier-thread pinning. |
| **Dispatch Locking** | **PostgreSQL `FOR NO KEY UPDATE` + Partial Unique Indexes + `CHECK`** | Redis Redlock | ACID invariants tied directly to `orders`/`riders`/`dispatch_offers`; zero split-brain risk; `FOR NO KEY UPDATE` avoids FK `FOR KEY SHARE` stalls. |
| **Realtime Protocol** | **SSE (`SseEmitter`) + Redis Pub/Sub** | WebSockets (STOMP) | Unidirectional tracking over standard HTTP, native reconnect, zero STOMP overhead. |

---

## 6. Walkthrough Deep-Dive: Answering Key Questions

### Q1: How do you prevent double assignment and capacity overflow under parallel dispatch?

Enforced at **two layers** in PostgreSQL:

1. **Schema Guardrails:** Partial unique indexes (`uq_dispatch_offers_one_accepted_per_order`, `uq_dispatch_offers_one_pending_per_order`) and `CHECK (active_order_count >= 0 AND active_order_count <= capacity)` on `riders`.
2. **Deadlock-Free Locking & Writable CTE:** `acceptOffer` locks `orders` $\rightarrow$ `riders` $\rightarrow$ `dispatch_offers` in fixed order (`FOR NO KEY UPDATE`) and commits all three updates in one writable CTE; `tryCreateOffer` locks `orders` then `riders` with `SKIP LOCKED`. Redis `GEOSEARCH` and capacity pre-filtering run strictly outside `@Transactional`.

### Q2: What happens when a rider accepts after the 30-second timeout?

* **If the sweeper already ran:** `dispatch_offers.status` is `EXPIRED`; `acceptOffer` rejects it with `409 OFFER_EXPIRED`.
* **If `accept` arrives at 30.01s before the sweeper runs:** `acceptOffer` checks `!offer.expiresAt().isAfter(Instant.now())` inside the locked transaction and rejects it with `409 OFFER_EXPIRED`.

### Q3: How do 5-second location writes scale?

* **Write path:** Pipelined into 1 Redis round-trip (`GEOADD` + `SETEX` + `HSET` + `EXPIRE`), with PostgreSQL `riders` syncs throttled via `SETNX` to once every ~20s.
* **Read/Fan-out path:** Redis active-order Set (`SCARD`) drops PostgreSQL queries to **zero** for idle riders; only riders carrying active orders fan out over Redis Pub/Sub.
* **10x–100x scaling:** Shard Redis GEO by city/geohash across Redis Cluster; stateless app replicas scale horizontally behind Redis Pub/Sub.
