# Event-Driven Order Fulfillment Engine

[![CI](https://github.com/santosh-engineer/Event-Driven-Order-Fulfillment-Engine/actions/workflows/ci.yml/badge.svg)](https://github.com/santosh-engineer/Event-Driven-Order-Fulfillment-Engine/actions/workflows/ci.yml)

**Live Demo:** https://event-driven-order-fulfillment-engine.onrender.com  
*(Hosted on zero-cost Render Free + Neon Free Postgres + Upstash Free Redis — may take ~50s to wake up after 15 minutes of inactivity. Switch dashboard polling to **15s** or **Manual** when idle.)*

A backend fulfillment pipeline (not an e-commerce storefront) built to demonstrate production concurrency, idempotency, transactional outbox delivery, retry/dead-letter handling, and zero-cost unattended deployment.

## Architecture

```mermaid
flowchart LR
    UI["React + Vite + TS<br/>Ops Dashboard"] -->|REST / Polling| API["Spring Boot 4.2.1<br/>(Java 25, JdbcClient)"]
    Client["API Clients /<br/>Fake Payment Gateway"] -->|POST /orders, /webhooks/payments| API

    API -->|ACID Tx + FOR UPDATE<br/>+ Outbox + Event Log| PG[("PostgreSQL 18<br/>(Source of Truth)")]
    API -.->|HMAC-SHA256<br/>Verify| API

    Relay["Outbox Relay<br/>(SKIP LOCKED)"] -->|Read due outbox| PG
    Relay -->|XADD jobId| Redis[("Redis 8 Streams<br/>(Queue Only, AOF)")]

    Redis -->|XREADGROUP| Worker["Job Worker<br/>(Claim + Lease + XACK)"]
    Worker -->|Conditional Claim &<br/>Attempt-Fenced Commit| PG
    Worker -->|Outside Tx + Timeout<br/>+ Idempotency Key| Carrier["Fake Carrier /<br/>Notifications / Refunds"]

    Sweeper["Expiry & Recovery<br/>Sweepers (SKIP LOCKED)"] --> PG
```

## Stack
- **Backend:** Java 25 LTS, Spring Boot `4.2.1`, Maven (`./mvnw`), `JdbcClient` (plain SQL, no JPA), Flyway `12.11.0`, Spring Security 7 (Basic Auth on admin endpoints)
- **Data / Queue:** PostgreSQL `18` (source of truth, `BIGINT` paise, `TIMESTAMPTZ`, append-only triggers), Redis `8` Streams (queue only, AOF)
- **Frontend:** React + Vite + TypeScript operations dashboard (UI/UX designed with Stitch), served as static files
- **Testing & Ops:** JUnit 5/6, Testcontainers `2.0.5` (real Postgres + Redis), k6, Docker Compose, Caddy, DuckDNS, GitHub Actions, GHCR

## Core Guarantees
- **No overselling:** `SELECT ... FOR UPDATE` locks SKUs in sorted order *before* inserting `order_items` (prevents FK-upgrade deadlocks). All lines validated before mutating any row.
- **Idempotency everywhere:** `(customer_id, idempotency_key)` + canonical `request_hash` on orders; `(provider, event_id)` + `payload_hash` on HMAC-verified webhooks; `(order_id, job_type)` on jobs; `order_id` unique on shipments.
- **Strict state machine:** Compare-and-set transitions (`WHERE id = ? AND status = ?`) paired with append-only `order_event_logs` (triggers reject `UPDATE`, `DELETE`, `TRUNCATE`).
- **Crash-safe async delivery:** Transactional outbox + Redis Streams + lease recovery + exponential backoff (`min(2s * 2^(attempts-1), 5m)` with jitter) + 5-attempt dead-letter queue with manual retry.
- **Zero-cost:** No paid APIs, gateways, carriers, email/SMS, or domains.

## API Overview (`/api/v1`, errors as `ProblemDetail`)
| Endpoint | Auth | Notes |
| :--- | :--- | :--- |
| `POST /orders` | Public (rate-limited) | Requires `Idempotency-Key`; `201`, `200` replay, `409` OOS (committed `FAILED`), `422` unknown SKU/hash mismatch, `503` lock timeout |
| `POST /orders/{id}/payment` | Public | `200` with `paymentRef`, `404`, `409` |
| `POST /orders/{id}/cancel` | Public | `200`, `404`, `409` |
| `GET /orders`, `/orders/{id}`, `/orders/{id}/events`, `/inventory` | Public | Read views for dashboard & debugging |
| `POST /webhooks/payments` | HMAC-SHA256 | Verifies `timestamp.rawBody` (±5m skew); `200 DUPLICATE`, `409` payload mismatch, `422` unknown ref/wrong amount |
| `GET /jobs?status=DEAD`, `POST /jobs/{id}/retry` | Basic Auth | `202` queued retry, `409` if not `DEAD` |
| `POST /demo/...` | Basic Auth | Fake webhooks (succeed/fail/duplicate), carrier failure toggle, restock |

## Local Development
Requires **JDK 25** and **Docker** (or open directly in **GitHub Codespaces** using `.devcontainer/devcontainer.json`).

```bash
cp .env.example .env
docker compose up -d
./mvnw spring-boot:run
```

Run unit tests (no Docker needed) and full Testcontainers integration tests:
```bash
./mvnw test      # unit tests
./mvnw verify    # unit + integration tests 1–9
```

## Load Test Results (k6: `FOR UPDATE` vs Conditional `UPDATE`)
> **Status:** Not yet measured. Run [`k6/reservation-benchmark.js`](k6/reservation-benchmark.js) against a real Docker/Postgres 18 instance and replace this table with measured numbers only.

| Strategy | VUs / Duration | Requests/sec | p95 Latency | p99 Latency | 201 | 409 | 503 | Unexpected Errors |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `pessimistic` (`FOR UPDATE`) | *pending* | — | — | — | — | — | — | — |
| `conditional` (`UPDATE ... WHERE`) | *pending* | — | — | — | — | — | — | — |

## Documentation
- [docs/DECISIONS.md](docs/DECISIONS.md) — Architectural decision log (choice, alternative, why)
- [docs/DEPLOY.md](docs/DEPLOY.md) — Oracle Cloud Always Free A1 & Render/Neon/Upstash fallback guide
- [docs/INTERVIEW.md](docs/INTERVIEW.md) — Plain-language walkthrough of every flow and trade-off
