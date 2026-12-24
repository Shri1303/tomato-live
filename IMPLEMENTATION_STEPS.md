# Tomato Live: Phase-Wise Implementation Plan (Java 21 + Spring Boot 4.2)

This guide breaks the **Tomato Live** backend into 8 incremental phases. Each phase ends with a **Verification Gate** so you can confirm everything works before moving on.

---

## Pinned Tech Baseline

* **Java:** 21 LTS (`spring.threads.virtual.enabled=true`)
* **Spring Boot:** `4.2.1` (Web MVC + JPA + Security + Validation + Data Redis)
* **Spring AI:** `2.1.0` (OpenAI or Gemini starter for `@Tool` calling)
* **OpenAPI:** `springdoc-openapi-starter-webmvc-ui:3.3.0` (mounted at `/docs`)
* **Queue:** `redisson-spring-boot-starter:4.9.0`
* **Database & Cache:** PostgreSQL 16 + Redis 7 (via Docker Compose & Testcontainers)
* **Important Spring Boot 4.2 Notes:**
  * Jackson 3 uses `tools.jackson.*` instead of `com.fasterxml.jackson.*`.
  * Add `<parameters>true</parameters>` to `maven-compiler-plugin` so OpenAPI and Spring AI `@Tool` parameter names are preserved.

---

## Phase 0: Project Scaffolding & Local Infrastructure

**Goal:** A booting Spring Boot app connected to local PostgreSQL and Redis with Flyway ready.

* \[ \] Initialize a **public** GitHub repository (`tomato-live`).
* \[ \] Generate a Maven project (Java 21, Spring Boot 4.2.1) with dependencies: `web`, `data-jpa`, `data-redis`, `security`, `validation`, `flyway-core`, `postgresql`, `redisson-spring-boot-starter`, `springdoc-openapi-starter-webmvc-ui`, `spring-ai`, and `testcontainers`.
* \[ \] Create `docker-compose.yml` with `postgres:16-alpine` and `redis:7-alpine`.
* \[ \] Configure `application.yml`:
  * `spring.threads.virtual.enabled=true`
  * `springdoc.swagger-ui.path=/docs`
  * `app.eval.enabled=${EVAL_ENABLED:false}`
  * `app.webhook.secret=${WEBHOOK_SECRET:whsec_aiopen_r2_test}`
  * `app.jwt.secret=${JWT_SECRET:...}`
* \[ \] Create package-by-feature folders under `com.tomato.live`: `common`, `eval`, `order`, `payment`, `location`, `dispatch`, `tracking`, `support`.

**Verification Gate:** `docker compose up -d` and `./mvnw spring-boot:run` start cleanly; `GET /docs` loads Swagger UI.

---

## Phase 1: Schema, Auth, Error Format & Eval Hook (M1 + Test Hooks)

**Goal:** Database schema in place, JWT role security active, unified error responses, and automated test actor seeding working.

* \[ \] Write Flyway migration `V1__init_schema.sql`:
  * `users` (`id`, `role`, `created_at`)
  * `restaurants` (`id`, `user_id`, `lat`, `lng`)
  * `riders` (`id`, `user_id`, `capacity`, `active_orders_count`)
  * `orders` (`id`, `customer_id`, `restaurant_id`, `assigned_rider_id`, `status`, `total`, `delivery_lat`, `delivery_lng`, `created_at`, `updated_at`)
  * `order_events` (`id`, `order_id`, `status`, `created_at`) — *used later by M7 AI Support*
  * `offers` (`id`, `order_id`, `rider_id`, `status`, `expires_at`, `created_at`) + partial unique index `WHERE status = 'PENDING'`
  * `idempotency_keys` (`key`, `user_id`, `request_hash`, `response_status`, `response_body`) with `UNIQUE(key, user_id)`
  * `processed_webhooks` (`webhook_id` PK, `processed_at`)
* \[ \] Implement `JwtService` and `JwtAuthFilter` supporting roles: `CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`.
* \[ \] Implement `GlobalExceptionHandler` (`@RestControllerAdvice`) returning one consistent JSON error structure (e.g., `code`, `message`, `details`, `timestamp`) for validation, auth, state, and conflict errors.
* \[ \] Implement `POST /api/eval/actors` gated by `@ConditionalOnProperty(name = "app.eval.enabled", havingValue = "true")`:
  * Accepts `{"riders": n, "restaurants": n, "customers": n, "near": {"lat", "lng"}, "rider_capacity": 2}`
  * Returns `{"riders": [{"id", "token", "capacity"}], "restaurants": [{"id", "token"}], "customers": [{"id", "token"}]}`

**Verification Gate:** Call `POST /api/eval/actors` and verify returned JWTs authenticate properly while invalid/missing tokens return your consistent `401`/`403` error JSON.

---

## Phase 2: Order State Machine, Idempotency & Payment Webhook (M2 + M6)

**Goal:** Idempotent order creation, strict legal state transitions, and signed payment webhooks.

* \[ \] Implement `OrderStateMachine` enforcing legal transitions:
  * `PLACED` $\rightarrow$ `ACCEPTED` (webhook only) or `CANCELLED`
  * `ACCEPTED` $\rightarrow$ `READY` (restaurant) or `CANCELLED`
  * `READY` $\rightarrow$ `PICKED_UP` (assigned rider) or `CANCELLED`
  * `PICKED_UP` $\rightarrow$ `DELIVERED` (assigned rider)
* \[ \] Implement `POST /api/orders` (Customer role):
  * Require `Idempotency-Key` header.
  * Return cached response on exact replay; return `409 Conflict` if key is reused with a different payload.
  * Ensure response JSON includes `id`, `status`, and `total`.
* \[ \] Implement `GET /api/orders/:id` (Customer/Restaurant/Assigned Rider/Admin).
* \[ \] Implement `POST /api/orders/:id/status` (role-checked per transition, records row in `order_events`).
* \[ \] Implement `POST /api/payments/webhook`:
  * Read raw body as `@RequestBody byte[] rawBody`.
  * Parse `X-Signature: t=<unix>,v1=<hex>` and verify `HMAC-SHA256(whsec_aiopen_r2_test, t + "." + rawBody)` using `MessageDigest.isEqual`.
  * Reject forged signatures or stale timestamps (`401`).
  * Insert `id` into `processed_webhooks` and transition order `PLACED` $\rightarrow$ `ACCEPTED` in one `@Transactional` block. Replays return `200 OK` without re-processing.

**Verification Gate:** Write `OrderLifecycleIT` and `PaymentWebhookIT` (Testcontainers) verifying idempotent order creation, illegal transition rejection, forged webhook rejection, and replay idempotency.

---

## Phase 3: Rider Location Store & Offline Detection (M3)

**Goal:** Fast 5-second location ingestion in Redis with automatic 60-second offline expiry.

* \[ \] Implement `POST /api/riders/:id/location` (Rider role, validates rider matches JWT):
  * Pipeline Redis `GEOADD riders:locations <lng> <lat> <rider_id>` and `SET rider:alive:<rider_id> 1 EX 60`.
  * Store latest speed/timestamp metadata if needed for ETA smoothing.
* \[ \] Implement `RiderLocationService.findNearestOnlineRiders(lat, lng, radiusKm)`:
  * Query `GEOSEARCH riders:locations` sorted ascending by distance.
  * Batch-check `MGET rider:alive:<id>...` to filter out expired/offline riders.
* \[ \] Add a `@Scheduled(fixedDelay = 30_000)` cleanup job to prune stale rider IDs from `riders:locations`.

**Verification Gate:** Ping a rider's location, verify they appear in nearest-rider search, wait/expire the 60s TTL, and verify they are excluded as offline.

---

## Phase 4: Async Dispatch Engine & Concurrency Locks (M4 + G1)

**Goal:** Queue-driven dispatch with 30-second offer timeouts, zero double assignments, and strict capacity enforcement.

* \[ \] Configure Redisson `RBlockingQueue<DispatchJob>` (`dispatch:queue`) and `RDelayedQueue<OfferTimeoutJob>` (`offer:timeout`).
* \[ \] On `READY` transition in `OrderService`, register a `TransactionSynchronizationManager.afterCommit()` hook to enqueue `DispatchJob(orderId, attempt=1)`.
* \[ \] Implement `DispatchWorker` (running on a Virtual Thread):
  * Finds nearest online rider not at capacity (`active_orders_count < capacity`) and not already offered this order.
  * Inserts `offers` row (`PENDING`, `expires_at = NOW() + 30s`).
  * Enqueues `OfferTimeoutJob` with a 30-second delay.
* \[ \] Implement `OfferTimeoutWorker`:
  * If offer is still `PENDING`, marks it `EXPIRED` and re-enqueues `DispatchJob(orderId, attempt + 1)` with expanded radius (e.g., 2km $\rightarrow$ 5km $\rightarrow$ 10km).
* \[ \] Implement `StuckOrderSweeper` (`@Scheduled(fixedDelay = 15_000)`):
  * Finds `READY` orders with `assigned_rider_id IS NULL` and no `PENDING` offer, and re-enqueues them.
* \[ \] Implement `GET /api/riders/:id/offers` returning `{"offers": [{"offer_id", "order_id"}]}` (only active `PENDING` unexpired offers).
* \[ \] Implement `POST /api/riders/:id/offers/:offerId/accept`:
  * Inside `@Transactional`, acquire `SELECT ... FOR UPDATE` locks in strict order: `orders` $\rightarrow$ `riders` $\rightarrow$ `offers`.
  * Verify `orders.assigned_rider_id IS NULL`, `riders.active_orders_count < capacity`, and `offers.status == 'PENDING' && expires_at > NOW()`.
  * Update offer to `ACCEPTED`, assign rider to order, increment `active_orders_count`.
  * Decrement `active_orders_count` when order reaches `DELIVERED` or `CANCELLED`.
* \[ \] Write `DispatchConcurrencyIT` (Testcontainers):
  * 20 concurrent threads accepting offers for 1 order $\rightarrow$ exactly 1 succeeds.
  * 1 rider (`capacity=2`) accepting 5 concurrent offers $\rightarrow$ exactly 2 succeed.
  * Accept after 30s timeout $\rightarrow$ rejected with `409 Conflict`.

**Verification Gate:** All Testcontainers concurrency and timeout race tests pass 100% deterministically.

---

## Phase 5: Live Tracking & ETA (M5)

**Goal:** Customers stream live status, rider coordinates, and updating ETAs over SSE.

* \[ \] Implement `EtaCalculator` using Haversine distance $\times 1.35$ (city road factor) / clamped rolling speed (10–40 km/h, default 20 km/h) + 3-min pickup buffer when `READY`.
* \[ \] Implement `TrackingBroadcaster` backed by Redis Pub/Sub (`order:track:<order_id>`).
* \[ \] Publish tracking events whenever:
  * Order status changes or rider is assigned.
  * Assigned rider sends a location ping (`POST /api/riders/:id/location`).
* \[ \] Implement `GET /api/orders/:id/track` returning `SseEmitter`:
  * Verify JWT ownership of the order.
  * Immediately emit current order snapshot + ETA.
  * Subscribe to Redis Pub/Sub channel and forward updates; clean up emitter on completion/timeout/error.

**Verification Gate:** Open an SSE stream with `curl -N`, trigger status transitions and rider location pings, and verify real-time events and updating ETAs arrive.

---

## Phase 6: Grounded AI Support & Delay Classification (M7)

**Goal:** LLM-backed support endpoint that never hallucinates order statuses and classifies ops delay reasons.

* \[ \] Create `OrderSupportTools` with read-only `@Tool` methods:
  * `getOrderDetails(orderId)`
  * `getOrderTimeline(orderId)`
  * `getRiderLiveLocationAndEta(orderId)`
* \[ \] Implement deterministic delay classifier over `order_events` timestamps (`RESTAURANT_PREP_DELAY`, `RIDER_SHORTAGE`, `TRAFFIC_OR_RIDER_DELAY`, `ON_TIME`).
* \[ \] Implement `POST /api/support/ask` using Spring AI `ChatClient`:
  * Enforce system prompt instructing the model to *only* state facts returned by tools.
  * Return both the grounded customer answer and structured `delay_reason` for ops.

**Verification Gate:** Ask "where is my order?" and "why is it late?" for orders in different states (`PLACED`, `READY` with no rider, `PICKED_UP`); confirm zero invented statuses and accurate `delay_reason` codes.

---

## Phase 7: Load Simulator, Dockerization & Deployment (G2 + Ops)

**Goal:** Stress-test at evaluation scale and deploy live.

* \[ \] Build `SimulatorRunner` (G2):
  * Calls `POST /api/eval/actors` for 100 riders, 20 restaurants, 50 customers.
  * Spawns 100 virtual-thread riders pinging locations every 5s.
  * Creates 200–300 orders over 2 minutes, signs and sends payment webhooks, marks orders `READY`, accepts offers, and completes deliveries.
  * Asserts **0 double assignments** and **0 capacity overflows**.
* \[ \] Write multi-stage `Dockerfile` (Maven build $\rightarrow$ `eclipse-temurin:21-jre-alpine` with `-XX:MaxRAMPercentage=75.0`).
* \[ \] Deploy to your target host with:
  * `EVAL_ENABLED=true`
  * `WEBHOOK_SECRET=whsec_aiopen_r2_test`
* \[ \] Update `README.md` with setup instructions, SSE tracking documentation, architecture summary, and live URL.

**Verification Gate:** Run the simulator against your live deployed URL and verify `/docs` and all required endpoints pass end-to-end.

---

## Phase 8: Bonus Features (+30 Points, Optional)

Pick in order of highest ROI / lowest risk:

1. **Rate Limiting (Fastest Win):** Add a Redis sliding-window rate limiter filter on order creation and AI support endpoints (exempt `/api/riders/:id/location` and `/api/eval/*`).
2. **2-Order Route Batching:** Allow `DispatchWorker` to offer a second `READY` order to a rider with `active_orders_count == 1` (and `capacity >= 2`) if the second restaurant is within 500m and the drop-off bearings align within $45^\circ$.
3. **Surge-Aware Assignment:** Track `ready_orders / online_riders` per geohash cell in Redis; dynamically expand search radius and add an ETA surge buffer when demand ratio $> 1.5$.