# Tomato Live — Real-Time Food Delivery Dispatch & Tracking Backend

**Tomato Live** is a production-ready **Java 21 + Spring Boot 4.2.1** modular monolith for real-time food delivery order orchestration, HMAC-verified payment webhooks, Redis GEO rider location tracking, deadlock-free async dispatch, live SSE tracking with dynamic Haversine ETA, and grounded Spring AI customer support.

---

## Live Deployment & API Docs

* **Live Base URL:** `http://tomato-live-shrikant.indiasouthcentral.cloudapp.azure.com:8080` *(replace after deploying)*
* **OpenAPI / Swagger UI:** `http://tomato-live-shrikant.indiasouthcentral.cloudapp.azure.com:8080/docs`
* **Health Check:** `http://tomato-live-shrikant.indiasouthcentral.cloudapp.azure.com:8080/actuator/health`
* **Dispatch Surge & Batching Metrics:** `GET /api/dispatch/metrics`

---

## Tech Stack

* **Runtime:** Java 21 LTS (`spring.threads.virtual.enabled=true`)
* **Framework:** Spring Boot `4.2.1` (Web MVC, Security OAuth2 Resource Server, JDBC `JdbcClient`, Flyway, Data Redis / Lettuce, Actuator)
* **Database:** PostgreSQL 16 (Flyway migrations `V1`–`V3` with partial unique indexes, `CHECK` constraints, `FOR NO KEY UPDATE`, `SKIP LOCKED`, `RETURNING`, and writable CTEs)
* **Cache / Queue / Pub-Sub:** Redis 7 (Lettuce `GEOADD`/`GEOSEARCH`, pipelined 5s writes, 60s heartbeat TTLs, native `LPUSH`/`BRPOP` dispatch queue, `ZSET` retries, active-order Set gate, Pub/Sub SSE fan-out, atomic Lua sliding-window rate limiter)
* **AI Support:** Spring AI `2.1.1` (`spring-ai-starter-model-openai`) with read-only `@Tool` callbacks
* **API Docs:** `springdoc-openapi-starter-webmvc-ui:3.3.0` at `/docs`
* **Testing:** Testcontainers 2.x (PostgreSQL 16 + Redis 7) across 7 integration suites + Java 21 G2 city simulator

---

## Key Features Implemented

| Area | Highlights |
| :--- | :--- |
| **M1: Auth, Errors & Docs** | Stateless HS256 JWTs (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`), `@PreAuthorize` guards, unified RFC 9457 `ProblemDetail` across MVC & Security, `/docs` OpenAPI UI, flag-gated `POST /api/eval/actors` with batch Redis GEO pre-seeding. |
| **M2: Order State Machine & Idempotency** | `PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED` (+ cancellation rules), `Idempotency-Key` enforced via `ON CONFLICT DO NOTHING RETURNING`, status audit log (`order_status_events`). |
| **M3: Rider Location Store** | Pipelined Redis `GEOADD` + 60s heartbeat `SETEX` + location hash, throttled Postgres syncs (~20s), automatic offline pruning after 60s silence. |
| **M4: Async Dispatch & Concurrency** | `OrderReadyEvent` (`AFTER_COMMIT`) -> Redis `LPUSH`/`BRPOP` (4 virtual-thread workers), 30s expiry sweeper (`FOR NO KEY UPDATE SKIP LOCKED`), strict `orders -> riders -> dispatch_offers` lock hierarchy, writable CTE acceptance, zero double assignments. |
| **M5: Live SSE Tracking & ETA** | `GET /api/orders/:id/track` (`SseEmitter`), `ReentrantLock` (zero JDK 21 virtual-thread pinning), Redis Pub/Sub fan-out with per-order FIFO ordering, Redis active-order gate (0 DB queries for idle riders), dynamic Haversine ETA, 15s keep-alives, clean EOF on terminal states. |
| **M6: Payment Webhook** | `POST /api/payments/webhook` verifies raw-byte HMAC-SHA256 (`X-Signature: t=...,v1=...`) in constant time, rejects timestamps outside ±300s, deduplicates via `payment_events` PK, gates `PLACED -> ACCEPTED`. |
| **M7: Grounded AI Support** | `POST /api/support/ask` binds `CurrentActor` to request-scoped read-only `@Tool` methods (`getOrderSnapshot`, `getLiveTrackingAndEta`, `diagnoseOrderDelay`), never invents statuses, classifies delay reasons, and logs them to `support_delay_classifications` (`GET /api/support/ops/delays`). |
| **Bonus (+30 pts)** | 1) **Atomic Redis Lua sliding-window rate limiter** (`X-RateLimit-*`, `429 Retry-After`, tuned for 300-order bursts). 2) **2-order route-compatible batching**. 3) **Surge-aware dispatch scoring & radius expansion** (`GET /api/dispatch/metrics`). |

---

## Environment Variables

Copy `.env.example` to `.env` for local runs or configure these in your cloud provider:

| Variable | Default | Description |
| :--- | :--- | :--- |
| `PORT` | `8080` | HTTP server port |
| `DATABASE_URL` | `jdbc:postgresql://localhost:5432/tomato_live` | PostgreSQL JDBC URL |
| `DATABASE_USERNAME` | `tomato` | PostgreSQL username |
| `DATABASE_PASSWORD` | `tomato` | PostgreSQL password |
| `REDIS_HOST` | `localhost` | Redis host |
| `REDIS_PORT` | `6379` | Redis port |
| `JWT_SECRET` | *(32+ byte secret)* | HS256 signing key (min 32 bytes) |
| `EVAL_HOOKS_ENABLED` | `true` | Enables `POST /api/eval/actors` |
| `PAYMENT_WEBHOOK_SECRET` | `whsec_aiopen_r2_test` | HMAC-SHA256 webhook verification secret |
| `OPENAI_API_KEY` | `not-configured` | OpenAI API key for live Spring AI tool calling |
| `RATE_LIMIT_ENABLED` | `true` | Enables Redis Lua sliding-window rate limiter |
| `BATCHING_ENABLED` | `true` | Enables 2-order route batching & surge scoring |

---

## Running Locally

### 1. Start PostgreSQL 16 & Redis 7

```bash
docker compose up -d
```

### 2. Run the Application

```bash
EVAL_HOOKS_ENABLED=true \
PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test \
mvn spring-boot:run
```

Open Swagger UI at `http://localhost:8080/docs`.

### 3. Run Full Integration & Concurrency Test Suite (Testcontainers)

Requires Docker running; executes all 7 integration suites (`ContextLoadsIT` + `Phase1AuthAndEvalIT` through `Phase6BonusIT`):

```bash
mvn clean verify
```

### 4. Run the Full-City Load Simulator (G2)

Drives 200 orders and 100 moving riders end-to-end, samples live SSE tracking and AI support, and asserts zero double assignments and zero capacity violations:

```bash
java scripts/SimulateCity.java --base-url http://localhost:8080 --orders 200 --riders 100 --capacity 2
```

### 5. Run Containerized Stack (Production Image)

```bash
docker compose -f docker-compose.prod.yml up --build -d
```

---

## Live SSE Tracking Channel (`GET /api/orders/:id/track`)

* **Headers:** `Authorization: Bearer <customer|restaurant|rider|admin token>`, `Accept: text/event-stream`
* **Event Types:**
  * `snapshot` — sent immediately on connect with current status, rider coordinates (if assigned), and Haversine ETA.
  * `rider_assigned` — emitted when a rider accepts a dispatch offer.
  * `status_update` — emitted on every legal order state transition.
  * `location_update` — emitted on every 5-second rider GPS ping with updated `distance_meters`, `eta_seconds`, and `eta_minutes`.
  * `:keepalive` — comment heartbeat every 15 seconds.
* **Stream Close:** Automatically completes cleanly after emitting `DELIVERED` or `CANCELLED`.

---

## Quick `curl` Smoke Flow

```bash
# 1. Provision actors (riders pre-seeded online in Redis GEO)
curl -s -X POST http://localhost:8080/api/eval/actors \
  -H "Content-Type: application/json" \
  -d '{"riders":2,"restaurants":1,"customers":1,"near":{"lat":19.0760,"lng":72.8777},"rider_capacity":2}'

# 2. Place an idempotent order (replace <CUSTOMER_TOKEN> and <RESTAURANT_ID>)
curl -s -X POST http://localhost:8080/api/orders \
  -H "Authorization: Bearer <CUSTOMER_TOKEN>" \
  -H "Idempotency-Key: demo-order-1" \
  -H "Content-Type: application/json" \
  -d '{"restaurant_id":"<RESTAURANT_ID>","total":24.50,"delivery_lat":19.0850,"delivery_lng":72.8850}'

# 3. Stream live SSE tracking
curl -N -H "Authorization: Bearer <CUSTOMER_TOKEN>" \
  -H "Accept: text/event-stream" \
  http://localhost:8080/api/orders/<ORDER_ID>/track

# 4. Ask grounded AI support
curl -s -X POST http://localhost:8080/api/support/ask \
  -H "Authorization: Bearer <CUSTOMER_TOKEN>" \
  -H "Content-Type: application/json" \
  -d '{"order_id":"<ORDER_ID>","question":"Where is my order and why is it delayed?"}'
```
