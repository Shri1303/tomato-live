# Tomato Live: System Architecture & Architectural Decision Records (ADRs)

## 1. System Overview & Scale Profile

**Tomato Live** is a real-time food delivery dispatch and tracking backend designed for a single city handling **50,000 orders/day** (\~0.6 orders/sec average, peaking at **5–10 orders/sec** during lunch/dinner rushes).

### Key Performance & Correctness Targets

* **Burst Load (Evaluation Benchmark):** 300 orders and 100 active riders in 2 minutes (\~2.5 orders/sec + 20 location pings/sec).
* **Dispatch Latency:** Assign the nearest available rider within seconds of an order reaching `READY`.
* **Strict Consistency:** Zero double assignments (1 order $\rightarrow$ max 1 rider) and strict rider capacity enforcement (active orders $\le$ `rider_capacity`).
* **Location Freshness:** Rider pings every 5 seconds; silent riders marked offline after 60 seconds.
* **Real-Time Tracking:** Sub-second push of rider coordinates, order status, and recalculated ETA to customers.

---

## 2. Technology Stack (Java 21 + Spring Boot 3.4+)

We use a **Java 21 + Spring Boot (Web MVC + Virtual Threads)** Modular Monolith backed by **PostgreSQL 16** and **Redis 7**. Enabling `spring.threads.virtual.enabled=true` allows standard imperative Spring MVC + JDBC code to handle thousands of concurrent SSE connections and 5-second location pings without reactive WebFlux complexity.

### Exact Dependencies (`pom.xml` / `build.gradle`)

| Layer | Dependency | Purpose |
| :--- | :--- | :--- |
| **Core & Web** | `spring-boot-starter-web`, `spring-boot-starter-validation` | REST APIs, `SseEmitter` streaming, Bean Validation (`@Valid`), `@RestControllerAdvice` (`ProblemDetail` RFC 7807 errors) |
| **Auth & Security** | `spring-boot-starter-security`, `jjwt-api` / `spring-boot-starter-oauth2-resource-server` | Stateless JWT auth with role-based access (`ROLE_CUSTOMER`, `ROLE_RESTAURANT`, `ROLE_RIDER`, `ROLE_ADMIN`) |
| **OpenAPI Docs** | `springdoc-openapi-starter-webmvc-ui` | Auto-generated OpenAPI 3.1 UI mounted at `/docs` (`springdoc.swagger-ui.path=/docs`) |
| **Persistence** | `spring-boot-starter-data-jpa`, `postgresql`, `flyway-core` | Source of truth, pessimistic row locking (`SELECT ... FOR UPDATE`), versioned SQL migrations |
| **Redis & Queue** | `spring-boot-starter-data-redis` (Lettuce), `redisson-spring-boot-starter` | `GEOADD`/`GEOSEARCH`, 60s TTL heartbeats, Redis Pub/Sub for SSE, and `RDelayedQueue`/`RBlockingQueue` for async dispatch |
| **AI Support** | `spring-ai-openai-spring-boot-starter` (or `spring-ai-vertex-ai-gemini`) | Grounded tool calling (`@Tool`) against read-only order/timeline/rider services |
| **Testing** | `spring-boot-starter-test`, `org.testcontainers:postgresql`, `com.redis:testcontainers-redis`, `awaitility` | Real Postgres + Redis concurrency/race integration tests |

### Container & JVM Tuning

* Deploy as a single Docker image with `-XX:MaxRAMPercentage=75.0 -XX:+UseG1GC` to stay well within 512 MB–1 GB cloud container limits.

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
          │ (@Transactional + Enqueue)      │ (GEOADD + SETEX 60s)            │ (@Tool Read-Only)
          ▼                                 ▼                                 ▼
┌───────────────────┐             ┌───────────────────┐             ┌───────────────────┐
│    PostgreSQL     │             │       Redis       │             │    LLM Provider   │
│ (Orders, Offers,  │◄───────────►│ (GEO, RDelayedQ,  │             │  (Tool Calling)   │
│  Users, Webhooks) │             │  Pub/Sub, Cache)  │             └───────────────────┘
└─────────▲─────────┘             └─────────▲─────────┘
          │                                 │
          │ (SELECT ... FOR UPDATE)         │ (Consume Dispatch Jobs & Push SSE Events)
          │                                 │
┌─────────┴─────────────────────────────────┴─────────┐
│             dispatch module (Async Worker)          │
│ (Nearest Rider Search, Offer Creation, 30s Timeout) │
└─────────────────────────────────────────────────────┘
```

### Package-by-Feature Layout (`com.tomato.live`)

```text
src/main/java/com/tomato/live/
├── common/
│   ├── config/          # Virtual threads, Redis, OpenAPI (/docs), Jackson
│   ├── error/           # GlobalExceptionHandler, consistent ApiError / ProblemDetail
│   └── security/        # JwtAuthFilter, JwtService, SecurityConfig, Role annotations
├── eval/                # POST /api/eval/actors (gated by @ConditionalOnProperty("app.eval.enabled"))
├── order/               # OrderController, OrderService, OrderStateMachine, IdempotencyService, OrderRepository
├── payment/             # PaymentWebhookController, HmacVerifier, ProcessedWebhookRepository
├── location/            # LocationController, RiderLocationService (Redis GEO + 60s TTL), OfflineSweeper
├── dispatch/            # DispatchQueueService (Redisson), DispauchWorker, OfferService, StuckOrderSweeper
├── tracking/            # TrackingController (SseEmitter), TrackingBroadcaster (Redis Pub/Sub), EtaCalculator
└── support/             # SupportController, SupportAgentService (Spring AI), OrderSupportTools (@Tool)
```

---

## 4. Core Component Designs

### 4.1 Order State Machine & Idempotency (M2)

* **Legal Transitions:**
  * `PLACED` $\rightarrow$ `ACCEPTED` (only via verified `payment.succeeded` webhook) or `CANCELLED`
  * `ACCEPTED` $\rightarrow$ `READY` (restaurant) or `CANCELLED`
  * `READY` $\rightarrow$ `PICKED_UP` (assigned rider) or `CANCELLED`
  * `PICKED_UP` $\rightarrow$ `DELIVERED` (assigned rider)
* **Enforcement:** Implemented via an explicit `OrderStateMachine` enum transition map **and** guarded at the DB level (`UPDATE orders SET status = :next WHERE id = :id AND status = :expected`).
* **Idempotent Creation:** `POST /api/orders` requires an `Idempotency-Key` header. Stored in `idempotency_keys(key, user_id, request_hash, response_status, response_body)` with a `UNIQUE(key, user_id)` constraint. Replays return the cached JSON; mismatched payloads with the same key return `409 Conflict`.

### 4.2 Payment Webhook Verification (M6)

* **Raw Body Capture:** `POST /api/payments/webhook` accepts `@RequestBody byte[] rawBody` so Spring does not mutate JSON whitespace before HMAC computation.
* **Signature & Replay Check:** Compute `HmacSHA256(whsec_aiopen_r2_test, t + "." + rawBody)` and compare with `MessageDigest.isEqual` (constant-time). Reject timestamps `t` outside a 5-minute window.
* **Transactional Processing:** Inside `@Transactional`, insert the webhook `id` into `processed_webhooks` (unique PK) and transition the order `PLACED` $\rightarrow$ `ACCEPTED`. Duplicate deliveries catch `DataIntegrityViolationException` and return `200 OK` idempotently.

### 4.3 Rider Location & Offline Detection (M3)

* **Write Path:** `POST /api/riders/:id/location` executes a Redis pipeline:
  1. `GEOADD riders:locations <lng> <lat> <rider_id>`
  2. `SET rider:alive:<rider_id> 1 EX 60`
  3. If the rider has active orders, `PUBLISH order:track:<order_id> <json>` with updated coordinates and recalculated ETA.
* **Offline Detection:** A rider is online **only if** `rider:alive:<rider_id>` exists. Dispatch filters `GEOSEARCH` results via `MGET rider:alive:<id>...`. A `@Scheduled(fixedDelay = 30_000)` sweeper prunes stale members from `riders:locations`.

### 4.4 Redis Queue & Sweeper Pattern for Async Dispatch (M4)

Dispatch **never** runs inside the HTTP request thread. We combine **Redisson Queues** (fast path) with a **PostgreSQL `@Scheduled` Sweeper** (safety net):

1. **Enqueue on `READY`:** When `POST /api/orders/:id/status` commits `READY`, a `TransactionSynchronizationManager.afterCommit()` hook pushes a `DispatchJob(orderId, attempt=1)` onto Redisson's `RBlockingQueue<DispatchJob>("dispatch:queue")`.
2. **Dispatch Worker (`DispatchWorker`):** Runs on a dedicated Virtual Thread loop consuming `dispatch:queue`:
   * Queries `GEOSEARCH riders:locations` around the restaurant (expanding radius per attempt: 2km $\rightarrow$ 5km $\rightarrow$ 10km).
   * Filters out offline riders, riders who already rejected/timed out on this order, and riders at capacity (`active_orders_count >= capacity`).
   * Picks the nearest eligible rider, inserts an `offers` row (`status = 'PENDING'`, `expires_at = NOW() + 30s`), and enqueues `OfferTimeoutJob(offerId, orderId)` into Redisson's `RDelayedQueue` with a **30-second delay**.
3. **Timeout Worker:** Consumes expired `OfferTimeoutJob` items. In a DB transaction, if `offers.status == 'PENDING'`, marks it `EXPIRED` and enqueues `DispatchJob(orderId, attempt + 1)` for the next nearest rider.
4. **Safety-Net Sweeper (`StuckOrderSweeper`):** Every 15 seconds (`@Scheduled`), queries PostgreSQL for any `READY` order with `assigned_rider_id IS NULL` and no active `PENDING` offer (e.g., if Redis restarted or no riders were available earlier), and re-enqueues it to `dispatch:queue`.
5. **Atomic Acceptance (`POST /api/riders/:id/offers/:offerId/accept`):**
   * Executed in `@Transactional` using pessimistic locks (`@Lock(LockModeType.PESSIMISTIC_WRITE)` / `SELECT ... FOR UPDATE`) in a strict lock order (`orders` $\rightarrow$ `riders` $\rightarrow$ `offers`) to prevent deadlocks:
     1. Lock `orders`: verify `assigned_rider_id IS NULL` and `status == 'READY'`.
     2. Lock `riders`: verify `active_orders_count < capacity`.
     3. Lock `offers`: verify `status == 'PENDING'`, `expires_at > NOW()`, and `rider_id == :id`.
     4. Update `offers.status = 'ACCEPTED'`, `orders.assigned_rider_id = :id`, increment `riders.active_orders_count`.
     5. Commit, then publish `rider_assigned` to Redis Pub/Sub.

### 4.5 Live Tracking & ETA (M5)

* **Transport:** `GET /api/orders/:id/track` returns a Spring `SseEmitter` (timeout `0L`, backed by Virtual Threads).
* **Fan-Out:** On connect, verify JWT ownership, immediately send a snapshot event (status, last known rider location, ETA), and register the emitter against Redis Pub/Sub channel `order:track:<order_id>` via `RedisMessageListenerContainer`. Clean up on `onCompletion`, `onTimeout`, and `onError`.
* **ETA Calculation:** Haversine distance $\times 1.35$ (city road tortuosity) divided by clamped rolling rider speed (default 20 km/h, clamped 10–40 km/h) plus a 3-minute pickup buffer when status is `READY`.

### 4.6 AI Support Agent (M7)

* **Strict Grounding:** `POST /api/support/ask` invokes Spring AI's `ChatClient` with read-only `@Tool` methods:
  * `getOrderDetails(orderId)`
  * `getOrderTimeline(orderId)`
  * `getRiderLiveStatus(riderId)`
* **Delay Classification:** Deterministic rules over the fetched timeline classify delays (`RIDER_SHORTAGE`, `RESTAURANT_PREP_DELAY`, `TRAFFIC_OR_RIDER_DELAY`, `ON_TIME`) and return both the grounded customer answer and structured `delay_reason` for ops.

---

## 5. Architectural Trade-Offs (ADRs)

| Decision Area | Chosen Approach | Alternative Considered | Why We Chose It (Trade-offs) |
| :--- | :--- | :--- | :--- |
| **Concurrency Model** | **Spring Web MVC + Java 21 Virtual Threads** | Spring WebFlux (Reactive) | **Pros:** Imperative code works natively with JDBC/JPA and `SELECT ... FOR UPDATE` while still scaling to thousands of idle SSE connections.<br>**Cons:** Slightly higher memory per request than Netty, easily mitigated with JVM heap tuning. |
| **Location Store** | **Redis GEO + 60s TTL Keys** | PostgreSQL + PostGIS | **Pros:** Sub-millisecond in-memory writes and `GEOSEARCH`; native TTL makes 60s offline detection trivial without DB write amplification.<br>**Cons:** Volatile memory (acceptable since pings refresh every 5s). |
| **Dispatch Locking** | **PostgreSQL `SELECT ... FOR UPDATE`** | Redis Distributed Locks (Redlock) | **Pros:** ACID guarantees tied directly to `orders` and `riders` rows; zero split-brain risk if a lock expires mid-flight.<br>**Cons:** \~2–5ms DB lock latency, negligible at 300 orders / 2 mins. |
| **Async Queue** | **Redisson `RDelayedQueue` + DB Sweeper** | Kafka / RabbitMQ | **Pros:** Reuses Redis (no extra broker), native 30s delayed jobs, and the DB sweeper guarantees no order is ever permanently lost.<br>**Cons:** Lower throughput than Kafka, far above our 50k/day need. |
| **Realtime Protocol** | **Server-Sent Events (`SseEmitter`)** | WebSockets (STOMP) | **Pros:** Unidirectional tracking over standard HTTP, native browser reconnect, zero STOMP framing boilerplate.<br>**Cons:** Server-to-client only (fine since rider pings use `POST`). |

---

## 6. Testcontainers Integration Test Strategy (G1 & G2)

All integration tests run against **real PostgreSQL 16 and Redis 7 containers** via `@Testcontainers` and `@ServiceConnection` (Spring Boot 3.1+ auto-configures `DataSource` and Redis properties with zero boilerplate).

### Test Suites

1. **Dispatch Concurrency & Race Tests (`DispatchConcurrencyIT`):**
   * **Double-Assignment Race:** Spawn 20 concurrent threads via `ExecutorService` + `CountDownLatch` calling `POST /api/riders/:id/offers/:offerId/accept` simultaneously for the same order. Assert **exactly 1** returns `200 OK` and **19** return `409 Conflict`.
   * **Capacity Overflow Race:** Give 1 rider (`capacity = 2`) 5 simultaneous valid offers across 5 orders and fire all 5 accepts concurrently. Assert **exactly 2** succeed and `riders.active_orders_count == 2`.
   * **Timeout vs. Accept Race:** Fire `accept` right at the 30-second boundary while the timeout worker runs; assert either the rider gets the order or the next rider gets offered—never both.
2. **State Machine & Idempotency Tests (`OrderLifecycleIT`):**
   * Verify illegal transitions (e.g., `PLACED` $\rightarrow$ `READY` without payment, `DELIVERED` $\rightarrow$ `CANCELLED`) return `409`/`400`.
   * Replay `POST /api/orders` with the same `Idempotency-Key` concurrently; assert only 1 order row is created.
3. **Payment Webhook Security Tests (`PaymentWebhookIT`):**
   * Assert forged signatures, expired timestamps, and tampered bodies return `401`.
   * Send the same valid signed webhook twice; assert the second returns `200 OK` without duplicate state mutations.
4. **Load Simulator (`SimulatorRunner` - G2):**
   * Standalone Spring CLI / test script that seeds actors via `POST /api/eval/actors`, spawns 100 virtual-thread riders pinging locations every 5s along simulated city routes, creates 200–300 orders over 2 minutes, and asserts 0 double assignments and 0 capacity violations.

---

## 7. Walkthrough Deep-Dive: Answering Key Questions

### Q1: How do you prevent double assignment and capacity overflow under parallel dispatch?

Enforced at **two layers** in PostgreSQL:

1. **Offer Uniqueness:** A partial unique index (`CREATE UNIQUE INDEX uniq_pending_offer_per_order ON offers(order_id) WHERE status = 'PENDING'`) ensures only one active offer exists per order at any time.
2. **Transactional Row Locks:** `accept` acquires `SELECT ... FOR UPDATE` locks in a fixed order (`orders` $\rightarrow$ `riders` $\rightarrow$ `offers`), checks `assigned_rider_id IS NULL` and `active_orders_count < capacity`, and commits atomically. Parallel requests serialize on the row lock and cleanly fail with `409 Conflict`.

### Q2: What happens when a rider accepts after the 30-second timeout?

* **If the timeout job already ran:** `offers.status` is already `EXPIRED`; the `accept` transaction rejects it with `409 Conflict` (`OFFER_EXPIRED`).
* **If `accept` arrives at 30.01s before the timeout job runs:** The `accept` transaction checks `expires_at > NOW()` using the database clock, marks the offer `EXPIRED`, and returns `409 Conflict`. If `accept` commits at 29.99s, the timeout job wakes up, sees `status == 'ACCEPTED'`, and exits as a no-op.

### Q3: How do location writes scale?

* **Current Scale (100–1,000 riders @ 5s):** 20–200 writes/sec—trivial for a single Redis instance (100k+ ops/sec) and completely decoupled from PostgreSQL.
* **Scaling to 10x–100x (50,000+ riders):** Pipeline `GEOADD` + `SETEX` into one round-trip, shard Redis GEO keys by city/geohash across a Redis Cluster, and only publish to Redis Pub/Sub when `active_orders_count > 0`.

---

## 8. Bonus Features (Design Hooks)

* **Order Batching:** Include riders with `active_orders_count = 1` (and `capacity = 2`) in `GEOSEARCH` if the new restaurant is within 500m of their current pickup and the drop-off direction aligns within $45^\circ$.
* **Rate Limiting:** Redis sliding-window rate limiter filter on auth, order creation, and AI support endpoints (exempting `/api/riders/:id/location` and `/api/eval/*`).
* **Surge-Aware Assignment:** Track `pending_orders / available_riders` per geohash cell in Redis; dynamically expand search radius and adjust ETA buffers when ratio $> 1.5$.