# Tomato Live — Active Task Board (TODO)

Track day-to-day progress, bugs, and verification checkpoints here.

---

## Phase 0: Scaffolding & Infra

* \[ \] Create public GitHub repo and initialize Maven project (Java 21, Spring Boot 4.2.1)
* \[ \] Add `docker-compose.yml` (PostgreSQL 16 + Redis 7)
* \[ \] Configure `application.yml` (Virtual Threads, `/docs`, `EVAL_ENABLED`, `WEBHOOK_SECRET`)

## Phase 1: Schema, Auth & Eval Hook (M1)

* \[ \] Write `V1__init_schema.sql` Flyway migration
* \[ \] Implement JWT auth & role guards (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`)
* \[ \] Implement `GlobalExceptionHandler` with unified error JSON
* \[ \] Implement `POST /api/eval/actors` behind `app.eval.enabled` flag

## Phase 2: Orders & Payment Webhook (M2, M6)

* \[ \] Implement `OrderStateMachine` & `POST /api/orders/:id/status`
* \[ \] Implement idempotent `POST /api/orders` & `GET /api/orders/:id`
* \[ \] Implement HMAC-SHA256 verified, idempotent `POST /api/payments/webhook`
* \[ \] Add `OrderLifecycleIT` and `PaymentWebhookIT`

## Phase 3: Location Store (M3)

* \[ \] Implement `POST /api/riders/:id/location` (Redis `GEOADD` + 60s `SETEX`)
* \[ \] Implement `findNearestOnlineRiders` (`GEOSEARCH` + `MGET` filter) & stale-key sweeper

## Phase 4: Async Dispatch & Concurrency (M4, G1)

* \[ \] Wire Redisson `RBlockingQueue` + `RDelayedQueue` (30s timeout)
* \[ \] Implement `DispatchWorker`, `OfferTimeoutWorker`, and `StuckOrderSweeper`
* \[ \] Implement `GET /api/riders/:id/offers` & `POST /api/riders/:id/offers/:offerId/accept` (`SELECT ... FOR UPDATE`)
* \[ \] Add `DispatchConcurrencyIT` (20-thread double-assign race + capacity overflow race + timeout race)

## Phase 5: Live Tracking & ETA (M5)

* \[ \] Implement `EtaCalculator` & Redis Pub/Sub `TrackingBroadcaster`
* \[ \] Implement `GET /api/orders/:id/track` (`SseEmitter`)

## Phase 6: AI Support (M7)

* \[ \] Implement read-only `OrderSupportTools` (`@Tool`) & deterministic delay classifier
* \[ \] Implement `POST /api/support/ask` with Spring AI `ChatClient`

## Phase 7: Simulator & Deployment (G2)

* \[ \] Build 200-order / 100-rider `SimulatorRunner`
* \[ \] Write multi-stage `Dockerfile` (`-XX:MaxRAMPercentage=75.0`)
* \[ \] Deploy live with `EVAL_ENABLED=true` and `WEBHOOK_SECRET=whsec_aiopen_r2_test`

## Phase 8: Bonus (+30 pts)

* \[ \] Redis sliding-window rate limiter
* \[ \] 2-order route batching
* \[ \] Surge-aware assignment