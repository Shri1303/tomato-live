# Tomato Live 🍅

**Real-time food delivery order dispatch and live tracking backend**, engineered for 50,000+ daily orders in a single city with strict concurrency guarantees (zero double assignments, zero rider capacity overflows) and sub-second customer tracking.

---

## Tech Stack

* **Runtime & Framework:** Java 21 LTS (Virtual Threads enabled), Spring Boot 4.2.1 (Web MVC, Security, JPA, Validation, Data Redis)
* **Database & Migrations:** PostgreSQL 16 + Flyway
* **Geo, Pub/Sub & Async Queue:** Redis 7 + Redisson 4.9.0 (`RBlockingQueue` / `RDelayedQueue`)
* **AI Support Agent:** Spring AI 2.1.0 (grounded `@Tool` calling)
* **API Documentation:** OpenAPI 3.1 via `springdoc-openapi` 3.3.0 (served at `/docs`)
* **Testing:** JUnit 5, Testcontainers (PostgreSQL + Redis), Awaitility

---

## Setup & Installation

### Prerequisites

* Java 21+
* Docker & Docker Compose
* Maven 3.9+ (or use `./mvnw`)

### 1. Start Local Infrastructure

```bash
docker compose up -d
```

This starts PostgreSQL 16 (`localhost:5432`) and Redis 7 (`localhost:6379`).

### 2. Configure Environment Variables

Create a `.env` file or export the following variables:

| Variable | Default / Example | Description |
| :--- | :--- | :--- |
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://localhost:5432/tomato` | PostgreSQL JDBC URL |
| `SPRING_DATASOURCE_USERNAME` | `tomato` | Database username |
| `SPRING_DATASOURCE_PASSWORD` | `tomato` | Database password |
| `SPRING_DATA_REDIS_HOST` | `localhost` | Redis host |
| `JWT_SECRET` | `change-me-in-prod-min-32-chars` | HMAC secret for JWT signing |
| `WEBHOOK_SECRET` | `whsec_aiopen_r2_test` | HMAC-SHA256 secret for payment webhooks |
| `EVAL_ENABLED` | `true` | Enables `POST /api/eval/actors` test hook |
| `OPENAI_API_KEY` | `sk-...` | LLM API key for M7 AI Support |

### 3. Run the Application

```bash
./mvnw spring-boot:run
```

* **OpenAPI Swagger UI:** `http://localhost:8080/docs`
* **Health Check:** `http://localhost:8080/actuator/health`

---

## API Overview & Usage Examples

### Core Endpoints

| Method | Endpoint | Role | Description |
| :--- | :--- | :--- | :--- |
| `POST` | `/api/orders` | `CUSTOMER` | Create order (requires `Idempotency-Key` header) |
| `GET` | `/api/orders/:id` | Authorized | Fetch order details (`id`, `status`, `total`) |
| `POST` | `/api/orders/:id/status` | `RESTAURANT` / `RIDER` | Transition order state |
| `POST` | `/api/payments/webhook` | Public (Signed) | Verify HMAC-SHA256 webhook & accept order |
| `POST` | `/api/riders/:id/location` | `RIDER` | Ingest 5s GPS ping (60s offline TTL) |
| `GET` | `/api/riders/:id/offers` | `RIDER` | List active pending dispatch offers |
| `POST` | `/api/riders/:id/offers/:offerId/accept` | `RIDER` | Atomically accept an offer |
| `GET` | `/api/orders/:id/track` | `CUSTOMER` | Live SSE stream of status, rider location & ETA |
| `POST` | `/api/support/ask` | `CUSTOMER` / `ADMIN` | Grounded AI support & ops delay classification |
| `POST` | `/api/eval/actors` | Test Hook | Seed riders, restaurants & customers (`EVAL_ENABLED=true`) |

### Quick Example: Live Tracking (SSE)

```bash
curl -N \
  -H "Authorization: Bearer <CUSTOMER_JWT>" \
  -H "Accept: text/event-stream" \
  http://localhost:8080/api/orders/<ORDER_ID>/track
```

Sample SSE event payload:

```json
{
  "order_id": "ord_123",
  "status": "PICKED_UP",
  "rider_location": { "lat": 19.2812, "lng": 72.8685 },
  "eta_seconds": 420,
  "updated_at": "2026-12-24T06:45:00Z"
}
```

---

## Running Tests & Load Simulator

```bash
# Run unit + Testcontainers integration & concurrency race tests
./mvnw verify

# Run the 200-order / 100-rider load simulator
./mvnw test -Dtest=SimulatorRunner
```

---

## Project Documentation

* [SPEC.md](./SPEC.md) — Product requirements, API contracts, and scope boundaries
* [ARCHITECTURE.md](./ARCHITECTURE.md) — System design, concurrency controls, and ADRs
* [IMPLEMENTATION_STEPS.md](./IMPLEMENTATION_STEPS.md) — Phase-wise build plan
* [AGENTS.md](./AGENTS.md) — Coding standards and AI assistant guidelines
* [TODO.md](./TODO.md) — Active task board