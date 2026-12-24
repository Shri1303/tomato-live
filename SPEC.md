# Tomato Live: Product Requirements & Specification (SPEC)

## 1. Problem Statement

Build a reliable, real-time food delivery dispatch and live tracking backend for a single city processing **50,000 orders/day**. When food is ready, the nearest online rider with available capacity must be offered the order within seconds. The system must guarantee **zero double assignments**, **strict capacity limits**, **idempotent order/payment handling**, and **live customer tracking with updating ETAs**.

---

## 2. Core Features (MVP — Mandatory)

* \[ \] **M1: Auth, Roles & API Hygiene**
  * Stateless JWT authentication with 4 roles: `CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`.
  * Strict input validation and one consistent JSON error format across all endpoints.
  * OpenAPI documentation exposed at `/docs`.
* \[ \] **M2: Order State Machine & Idempotency**
  * Legal transitions only: `PLACED` $\rightarrow$ `ACCEPTED` $\rightarrow$ `READY` $\rightarrow$ `PICKED_UP` $\rightarrow$ `DELIVERED` (with cancellation rules).
  * `POST /api/orders` requires `Idempotency-Key`; duplicate requests return the original response without creating duplicate orders.
  * Order JSON must always include `id`, `status`, and `total`.
* \[ \] **M3: Rider Location Store & Offline Detection**
  * High-frequency pings (`POST /api/riders/:id/location`) every 5 seconds stored in Redis GEO.
  * Riders silent for **60 seconds** automatically go offline and are excluded from dispatch.
* \[ \] **M4: Async Concurrent Dispatch**
  * Triggered asynchronously via queue when an order transitions to `READY` (never inside the HTTP request).
  * Offers the order to the nearest available online rider within an expanding search radius.
  * Rider has **30 seconds** to accept (`POST /api/riders/:id/offers/:offerId/accept`); otherwise the offer expires and moves to the next rider.
  * Safe under heavy concurrency (300 orders / 100 riders in 2 minutes): **never** 2 riders per order, **never** exceeding `rider_capacity`.
* \[ \] **M5: Live Tracking & ETA**
  * `GET /api/orders/:id/track` (SSE) pushes real-time status changes, rider coordinates, and recalculated ETAs.
* \[ \] **M6: Signed Payment Webhooks**
  * `POST /api/payments/webhook` verifies `X-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>` using `whsec_aiopen_r2_test`.
  * Rejects forged/replayed webhooks; processes valid `payment.succeeded` events idempotently to transition `PLACED` $\rightarrow$ `ACCEPTED`.
* \[ \] **M7: Grounded AI Support**
  * `POST /api/support/ask` answers *"where is my order?"* and *"why is it late?"* exclusively via read-only tool calls against live order data (zero hallucinated statuses).
  * Classifies delay reasons for operations (`RESTAURANT_PREP_DELAY`, `RIDER_SHORTAGE`, `TRAFFIC_OR_RIDER_DELAY`, `ON_TIME`).

---

## 3. Required Automated Test Hooks (Exact Contract)

1. **`POST /api/eval/actors`** (gated by `EVAL_ENABLED=true`):
   * Request: `{"riders": n, "restaurants": n, "customers": n, "near": {"lat", "lng"}, "rider_capacity": 2}`
   * Response: `{"riders": [{"id", "token", "capacity"}], "restaurants": [{"id", "token"}], "customers": [{"id", "token"}]}`
2. **`GET /api/riders/:id/offers`**:
   * Response: `{"offers": [{"offer_id", "order_id"}]}`
3. **`POST /api/payments/webhook`**:
   * Body: `{"id", "type": "payment.succeeded", "data": {"order_id", "amount"}}`
   * Secret: `whsec_aiopen_r2_test`

---

## 4. Key User Flows

1. **Order to Delivery:** Customer creates order (`PLACED`) $\rightarrow$ Payment webhook succeeds (`ACCEPTED`) $\rightarrow$ Restaurant marks `READY` $\rightarrow$ Async worker offers nearest rider $\rightarrow$ Rider accepts within 30s $\rightarrow$ Rider marks `PICKED_UP` $\rightarrow$ Rider marks `DELIVERED`.
2. **Offer Timeout & Fallback:** Rider A receives offer $\rightarrow$ Does not accept within 30s $\rightarrow$ Timeout worker marks offer `EXPIRED` $\rightarrow$ Dispatch worker offers next nearest eligible Rider B.
3. **Live Tracking:** Customer subscribes to SSE $\rightarrow$ Receives immediate snapshot $\rightarrow$ Receives live updates as rider pings every 5s and order status changes.

---

## 5. Good-to-Have & Bonus Scope

* **G1:** Integration tests proving zero double assignments and zero capacity overflows under parallel dispatch.
* **G2:** Load simulator script creating 200+ orders and 100 moving riders.
* **Bonus:** Rate limiting (Redis sliding window), 2-order route batching, surge-aware assignment.

---

## 6. Out of Scope (v1.0)

* Frontend UI / mobile apps (API-only evaluation).
* Real payment gateway integration (mock signed webhook only).
* Multi-city sharding, restaurant menu management, or rider payout accounting.