# Tomato Live: System Architecture & Architectural Decision Records (ADRs)

## 1. System Overview & Scale Profile

**Tomato Live** is a real-time food delivery dispatch and tracking backend designed for a single city handling **50,000 orders/day** (~0.6 orders/sec average, peaking at **5–10 orders/sec** during lunch/dinner rushes).

### Key Performance & Correctness Targets

* **Burst Load (Evaluation Benchmark):** 300 orders and 100 active riders in 2 minutes (~2.5 orders/sec + 20 location pings/sec).
* **Dispatch Latency:** Assign the nearest available rider within seconds of an order reaching `READY`.
* **Strict Consistency:** Zero double assignments (1 order → max 1 rider) and strict rider capacity enforcement (`active_order_count <= capacity`).
* **Location Freshness:** Rider pings every 5 seconds; silent riders marked offline after 60 seconds.
* **Real-Time Tracking:** Sub-second push of rider coordinates, order status, and recalculated Haversine ETA to customers over SSE.

---

## 2. Technology Stack (Java 21 + Spring Boot 4.2.1)

We use a **Java 21 + Spring Boot 4.2.1 (Web MVC + Virtual Threads)** Modular Monolith backed by **PostgreSQL 16** and **Redis 7**. Enabling `spring.threads.virtual.enabled=true` allows standard imperative Spring MVC + JDBC code to handle thousands of concurrent SSE connections and 5-second location pings without reactive WebFlux complexity.

### Exact Dependencies (`pom.xml`)

| Layer | Dependency | Purpose |
| :--- | :--- | :--- |
| **Core & Web** | `spring-boot-starter-webmvc`, `spring-boot-starter-validation`, `spring-boot-starter-actuator` | REST APIs, `SseEmitter` streaming, Bean Validation (`@Valid`), `@RestControllerAdvice` (RFC 9457 `ProblemDetail` errors) |
| **Auth & Security** | `spring-boot-starter-security`, `spring-boot-starter-security-oauth2-resource-server` | Stateless HS256 JWT auth (`NimbusJwtEncoder`/`Decoder`) with role guards (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`) |
| **OpenAPI Docs** | `springdoc-openapi-starter-webmvc-ui:3.3.0` | Auto-generated OpenAPI 3.1 UI mounted at `/docs` |
| **Persistence** | `spring-boot-starter-jdbc` (`JdbcClient`), `spring-boot-starter-flyway`, `postgresql` | SQL-first persistence, explicit `SELECT ... FOR UPDATE / SKIP LOCKED`, `ON CONFLICT DO NOTHING`, Flyway migrations |
| **Redis & Queue** | `spring-boot-starter-data-redis` (Lettuce), `redisson-spring-boot-starter:4.9.0` | `GEOADD`/`GEOSEARCH`, 60s heartbeat TTLs, Redis Pub/Sub for SSE fan-out, Redisson `RBlockingQueue` + Redis ZSET retry backoff |
| **AI Support** | `spring-ai-bom:2.1.1` (model starter) | Grounded `@Tool` calling against read-only order/timeline/tracking services |
| **Testing** | `spring-boot-starter-test`, `spring-boot-testcontainers`, `testcontainers-postgresql` | Real PostgreSQL 16 + Redis 7 concurrency, webhook, and SSE integration tests |

### Container & JVM Tuning

* Deploy as a single Docker image with `-XX:MaxRAMPercentage=75.0 -XX:+UseG1GC`. Dropping Hibernate/JPA in favor of `spring-boot-starter-jdbc` keeps baseline RAM low and eliminates OSIV connection leaks.

---

## 3. High-Level Architecture & Module Layout

```text
                        ┌───────────────────────────────────────┐
                        │     Spring MVC + Virtual Threads      │
                        │ (JWT Security, Validation, SSE, /docs)│
                        └───────┬───────────┬───────────┬───────┘
                                │           │           │
          ┌─────────────────────┘           │           └─────────────────────┐
          ▼                                 ▼                                 ▼
┌───────────────────┐             ┌───────────────────┐             ┌───────────────────┐
│   order & payment │             │     location      │             │      support      │
│      modules      │             │      module       │             │   (Spring AI)     │
└─────────┬─────────┘             └─────────┬─────────┘             └─────────┬─────────┘
          │                                 │                                 │
          │ (@Transactional + AfterCommit)  │ (GEOADD + SETEX 60s)            │ (@Tool Read-Only)
          ▼                                 ▼                                 ▼
┌───────────────────┐             ┌───────────────────┐             ┌───────────────────┐
│    PostgreSQL     │             │       Redis       │             │    LLM Provider   │
│ (Orders, Offers,  │◄───────────►│ (GEO, RBlockingQ, │             │  (Tool Calling)   │
│  Users, Webhooks) │             │  Retry ZSET,      │             └───────────────────┘
└─────────▲─────────┘             │  Pub/Sub)         │
          │                       └─────────▲─────────┘
          │ (FOR UPDATE / SKIP LOCKED)      │ (Poll Queue & Fan-Out SSE)
          │                                 │
┌─────────┴─────────────────────────────────┴─────────┐
│             dispatch module (Async Worker)          │
│ (Nearest Rider Search, Offer Creation, 30s Sweeper) │
└─────────────────────────────────────────────────────┘
```

### Package-by-Feature Layout (`com.tomato.live`)

```text
src/main/java/com/tomato/live/
├── common/
│   ├── config/          # TomatoProperties, OpenApiConfig (/docs)
│   └── error/           # ApiException, ProblemDetailFactory, GlobalExceptionHandler
├── auth/                # Role, CurrentActor, JwtService, SecurityConfig, AuthController
├── eval/                # EvalDtos, EvalService, EvalController (gated by tomato.eval.hooks-enabled)
├── order/               # OrderStatus, OrderStateMachine, OrderRepository (JdbcClient), OrderService, OrderController
├── payment/             # WebhookSignatureVerifier, PaymentWebhookService, PaymentWebhookController
├── location/            # RiderLocationService (Redis GEO + 60s TTL), RiderLocationController
├── dispatch/            # DispatchQueueService (RBlockingQueue + ZSET), DispatchOfferTxService, DispatchWorker, DispatchSweeper, RiderDispatchController
├── tracking/            # EtaCalculator, TrackingEmitterRegistry, Redis Pub/Sub Publisher/Subscriber, TrackingService, OrderTrackingController
└── support/             # (Phase 5) SupportController, SupportAgentService (Spring AI), OrderSupportTools (@Tool)
```

---

## 4. Core Component Designs

### 4.1 Order State Machine & Idempotency (M2)

* **Legal Transitions:**
  * `PLACED` → `ACCEPTED` (only after `payment_status == 'SUCCEEDED'`) or `CANCELLED`
  * `ACCEPTED` → `READY` (restaurant) or `CANCELLED`
  * `READY` → `PICKED_UP` (assigned rider) or `CANCELLED` (restaurant/admin only)
  * `PICKED_UP` → `DELIVERED` (assigned rider)
* **Idempotent Creation:** `POST /api/orders` requires an `Idempotency-Key` header. Enforced atomically via `UNIQUE(customer_id, idempotency_key)` and `INSERT ... ON CONFLICT DO NOTHING RETURNING id`, returning `201 Created` on first insert and `200 OK` with the original order on retries.

### 4.2 Payment Webhook Verification (M6)

* **Raw Body Capture:** `POST /api/payments/webhook` accepts `@RequestBody byte[] rawBody` so JSON whitespace is untouched before HMAC verification.
* **Signature & Replay Check:** Verifies `HMAC-SHA256(whsec_aiopen_r2_test, t + "." + rawBody)` with `MessageDigest.isEqual` and rejects timestamps outside ±300s (`401`).
* **Transactional Deduplication:** Locks the order row (`FOR UPDATE`), inserts the provider event ID into `payment_events` (`ON CONFLICT (id) DO NOTHING`), and marks `payment_status = 'SUCCEEDED'`.

### 4.3 Rider Location & Offline Detection (M3)

* **Write Path:** `POST /api/riders/:id/location` writes coordinates to Redis GEO (`tomato:riders:geo`), refreshes a 60-second heartbeat key (`tomato:rider:heartbeat:<id>`), caches latest coordinates in a Redis Hash for tracking, and throttles PostgreSQL `riders` status syncs.
* **Offline Detection:** `findNearbyOnlineRiders` filters `GEOSEARCH` candidates via `MGET` on heartbeat keys and prunes stale members. `DispatchSweeper` also reconciles silent riders to `OFFLINE` in PostgreSQL.

### 4.4 Async Dispatch Queue, ZSET Retry & Sweeper (M4)

Dispatch **never** runs inside the HTTP request thread:

1. **Enqueue on `READY`:** `DispatchOrderEventListener` listens via `@TransactionalEventListener(phase = AFTER_COMMIT)` and pushes `orderId` to Redisson's `RBlockingQueue<String>` (`tomato:dispatch:queue`).
2. **Dispatch Worker (`DispatchWorker`):** 4 virtual-thread workers poll `tomato:dispatch:queue`, query Redis `GEOSEARCH` outside any DB transaction, and call `DispatchOfferTxService.tryCreateOffer`.
3. **Deadlock-Free Offer Creation:** Locks `orders` first (`FOR UPDATE`), then iterates nearest candidates using `FOR UPDATE SKIP LOCKED` on `riders`. If contended or no rider is free, schedules a short backoff in Redis ZSET (`tomato:dispatch:retry`).
4. **30-Second Expiry & Safety-Net Sweeper (`DispatchSweeper`):** Runs on `@Scheduled`:
   * Expires `PENDING` offers past `expires_at` using `FOR UPDATE SKIP LOCKED` and re-enqueues their `order_id` for the next nearest rider.
   * Promotes due retries from `tomato:dispatch:retry` via atomic `ZREM`.
   * Re-enqueues any orphaned `READY` orders without a `PENDING` offer.
5. **Atomic Acceptance (`POST /api/riders/:id/offers/:offerId/accept`):** Acquires `SELECT ... FOR UPDATE` locks in strict order (`orders` → `riders` → `dispatch_offers`), verifies `expires_at > NOW()`, `rider_id IS NULL`, and `active_order_count < capacity`, then updates all three atomically.

### 4.5 Live Tracking & ETA (M5)

* **Transport:** `GET /api/orders/:id/track` returns a Spring `SseEmitter` (30-min timeout, 15s keepalive heartbeats).
* **Fan-Out:** `TrackingEventListener` publishes `status_update`, `rider_assigned`, and `location_update` events to Redis Pub/Sub (`tomato:track:order:<id>`). `TrackingPubSubSubscriber` fans them out to local emitters and closes the stream cleanly on `DELIVERED` or `CANCELLED`.
* **ETA Calculation:** `EtaCalculator` computes Haversine distance × 1.30 (road tortuosity) at 24 km/h plus stage-aware prep/pickup buffers.

### 4.6 AI Support Agent (M7 — Phase 5)

* **Strict Grounding:** `POST /api/support/ask` invokes Spring AI `ChatClient` with read-only `@Tool` methods over `orders`, `order_status_events`, and `TrackingService.computeCurrentSnapshot`.
* **Delay Classification:** Deterministic rules over `order_status_events` timestamps classify `RESTAURANT_PREP_DELAY`, `RIDER_SHORTAGE`, `TRAFFIC_OR_RIDER_DELAY`, or `ON_TIME`.

---

## 5. Architectural Trade-Offs (ADRs)

| Decision Area | Chosen Approach | Alternative Considered | Why We Chose It (Trade-offs) |
| :--- | :--- | :--- | :--- |
| **Data Access** | Spring `JdbcClient` (SQL-first) | Spring Data JPA / Hibernate | **Pros:** Direct control over `FOR UPDATE SKIP LOCKED`, `ON CONFLICT DO NOTHING`, zero OSIV/lazy-loading bugs, lower RAM.<br>**Cons:** Manual `RowMapper` boilerplate (minimal for 7 tables). |
| **Concurrency Model** | Spring Web MVC + Virtual Threads | Spring WebFlux (Reactive) | **Pros:** Imperative JDBC code works natively while scaling to thousands of idle SSE connections.<br>**Cons:** Slightly higher per-connection footprint than Netty, negligible at city scale. |
| **Async Queue & Expiry** | Redisson `RBlockingQueue` + Redis ZSET + DB Sweeper | Redisson `RDelayedQueue` / Kafka | **Pros:** Avoids deprecated `RDelayedQueue` in Redisson 4.x; PostgreSQL `expires_at` + `SKIP LOCKED` makes 30s timeouts durable across restarts.<br>**Cons:** Sweeper granularity (~2s in prod, 250ms in tests). |
| **Dispatch Locking** | PostgreSQL `FOR UPDATE` + Partial Unique Indexes | Redis Redlock | **Pros:** ACID guarantees tied directly to `orders`/`riders`/`dispatch_offers` rows; zero split-brain risk.<br>**Cons:** ~2–5ms DB lock latency, easily handles 300 orders / 2 mins. |
| **Realtime Protocol** | Server-Sent Events (`SseEmitter`) + Redis Pub/Sub | WebSockets (STOMP) | **Pros:** Unidirectional tracking over standard HTTP, native reconnect, zero STOMP framing overhead.<br>**Cons:** Server-to-client only (rider pings use `POST`). |

---

## 6. Walkthrough Deep-Dive: Answering Key Questions

* **Q1: How do you prevent double assignment and capacity overflow under parallel dispatch?**
  * Enforced at two layers in PostgreSQL:
    1. **Schema Constraints:** Partial unique indexes (`uq_dispatch_offers_one_accepted_per_order` and `uq_dispatch_offers_one_pending_per_order`) plus `CHECK (active_order_count >= 0 AND active_order_count <= capacity)` on `riders`.
    2. **Deadlock-Free Row Locks:** `acceptOffer` locks `orders` → `riders` → `dispatch_offers` in fixed order (`FOR UPDATE`), while `tryCreateOffer` locks `orders` then `riders` with `SKIP LOCKED`. Parallel accepts serialize cleanly and losers receive `409 Conflict`.
* **Q2: What happens when a rider accepts after the 30-second timeout?**
  * If the sweeper already ran: `dispatch_offers.status` is `EXPIRED`; `acceptOffer` rejects it with `409 OFFER_EXPIRED`.
  * If accept arrives at `30.01s` before the sweeper runs: `acceptOffer` checks `!offer.expiresAt().isAfter(Instant.now())` inside the locked transaction and rejects it with `409 OFFER_EXPIRED`.
* **Q3: How do location writes scale?**
  * **Current Scale (100–1,000 riders @ 5s):** 20–200 writes/sec handled in-memory by Redis GEO + TTL heartbeats, with PostgreSQL status writes throttled to once every 20 seconds per rider.
  * **Scaling to 10x–100x:** Shard Redis GEO keys by city/geohash across Redis Cluster and only publish to Redis Pub/Sub when `findActiveOrdersForRider` is non-empty.
