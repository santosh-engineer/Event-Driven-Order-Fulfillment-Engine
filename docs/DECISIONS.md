# Architectural Decision Log

Every significant design decision, the alternative considered, and why we chose it.

---

## ADR-001: Modular Monolith with Spring Boot 4.2.1 & Java 25 LTS
- **Choice:** Single Spring Boot application organized into domain packages (`domain`, `inventory`, `order`, `payment`, `audit`, `outbox`, `worker`, `demo`, `web`).
- **Alternative:** Separate microservices (order, inventory, payment, shipping) communicating over Kafka.
- **Why:** Single-database transactions let us enforce strict invariants (stock lock + order + event log + outbox in one ACID commit) with zero distributed-transaction complexity. Fits inside free-tier compute (Oracle Always Free VM or Render 512 MB) and keeps every flow explainable in an interview.

## ADR-002: Plain SQL via `JdbcClient` Instead of JPA / Hibernate
- **Choice:** Spring `JdbcClient` with explicit SQL queries and row locking.
- **Alternative:** Spring Data JPA / Hibernate.
- **Why:** With JPA, dirty checking, flush ordering, L1 caching, and lazy loading hide when `INSERT`, `UPDATE`, and `SELECT ... FOR UPDATE` actually hit PostgreSQL. Plain SQL keeps lock ordering (`inventory` sorted by SKU, `orders` before `inventory`), `SET LOCAL lock_timeout`, and `ON CONFLICT DO NOTHING` completely visible and predictable.

## ADR-003: PostgreSQL 18 as Source of Truth + Flyway 12
- **Choice:** PostgreSQL 18 with Flyway versioned SQL migrations (`V1__init_schema.sql`), `BIGINT` paise for money, `TIMESTAMPTZ` for all timestamps, `CHECK` constraints, partial indexes, and append-only triggers on `order_event_logs`.
- **Alternative:** ORM auto-DDL, floating-point money, or Redis as primary state store.
- **Why:** Money in floating point causes rounding bugs; `CHECK` constraints and triggers enforce invariants even against ad-hoc SQL or buggy code; versioned migrations guarantee reproducible schemas across local, Testcontainers, and production.

## ADR-004: Redis 8 Streams as Queue Only (No Key-Expiry Events)
- **Choice:** Redis Streams (`appendonly yes`) solely for low-latency job delivery after the transactional outbox relay publishes job IDs.
- **Alternative:** Redis Pub/Sub, Redis keyspace expiry notifications for order reservation timeouts, or Kafka.
- **Why:** Redis Pub/Sub drops messages when consumers are offline. Keyspace expiry events are fire-and-forget and unreliable across restarts/disconnects. Kafka adds heavy JVM/memory overhead incompatible with free-tier hosting. PostgreSQL holds authoritative state and expiry timestamps; Redis Streams only wake workers.

## ADR-005: Compare-and-Set State Transitions + Append-Only Event Log
- **Choice:** `OrderStatus` defines the allowed state transition graph in code; `OrderStateTransitioner` executes `UPDATE orders SET status = :to WHERE id = :id AND status = :from` and inserts an `order_event_logs` row in the same transaction. Database triggers reject `UPDATE`, `DELETE`, and `TRUNCATE` on `order_event_logs`.
- **Alternative:** Blind `UPDATE orders SET status = :to WHERE id = :id` and mutable status history.
- **Why:** Prevents lost updates and illegal transitions when concurrent actors (payment webhook, cancellation, expiry sweeper) race on the same order. Triggers guarantee the audit trail cannot be rewritten.

## ADR-006: Testcontainers 2.0.5 with Real PostgreSQL 18 and Redis 8
- **Choice:** Integration tests (`*IT.java`) run via Maven Failsafe against real Docker containers using `@ServiceConnection` and without `@Transactional` on concurrency tests. Unit tests (`*Test.java`) run via Surefire without Docker.
- **Alternative:** H2 in-memory database or mocked repositories.
- **Why:** H2 does not replicate PostgreSQL row locking (`FOR UPDATE`, `SKIP LOCKED`), `lock_timeout` (`55P03`), `JSONB`, or PL/pgSQL triggers. Separating `*Test` and `*IT` keeps fast feedback while ensuring concurrency invariants are verified against real engines in CI.

## ADR-007: Zero-Cost Hosting & Optionality of Non-Core Integrations
- **Choice:** Strict zero-cost open-source stack with internal fakes for payments, carrier, and notifications; no external paid APIs or SaaS.
- **Alternative:** Real Stripe/Razorpay test accounts, real shipping APIs, or external LLM APIs in the fulfillment path.
- **Why:** Keeps deployment unattended and free long-term with zero risk of accidental charges and zero external flakiness during interviews or demos.

## ADR-008: Spring Boot 4.2.1 Modular Starters & Maven Wrapper 3.3.4
- **Choice:** Pin `spring-boot-starter-parent:4.2.1` with modular starters (`webmvc`, `jdbc`, `flyway`, `data-redis`, `security`, `validation`, `actuator`) and commit official `only-script` Maven Wrapper (`3.3.4`) pointing to Apache Maven `3.9.9`.
- **Alternative:** Spring Boot 3.x or requiring globally preinstalled Maven.
- **Why:** Uses current Spring Boot 4.x / Jackson 3 / Testcontainers 2.0.5 baseline verified against Maven Central BOM (`flyway 12.11.0`, `testcontainers 2.0.5`, `postgresql 42.7.15`). Wrapper ensures identical Maven builds locally, in Codespaces, and in GitHub Actions.

## ADR-009: Out-of-Stock Orders Commit as `FAILED` Without Throwing Inside Transaction
- **Choice:** `OrderService.createOrder` validates all lines before mutating inventory, inserts the order as `FAILED` + event logs, commits cleanly, and returns a result record mapped to HTTP `409 ProblemDetail` by the controller.
- **Alternative:** Throwing a runtime exception inside `@Transactional`.
- **Why:** Throwing inside `@Transactional` rolls back the `FAILED` order and its audit trail. Returning a sealed outcome commits the rejection cleanly while guaranteeing zero stock was reserved.

## ADR-010: Global Lock Order & Post-Lock `order_items` Insert
- **Choice:** Lock `inventory` rows in ascending SKU order *before* inserting `order_items` during order creation; lock `orders` *before* sorted `inventory` rows for cancel, expiry, payment failure, and fulfillment.
- **Alternative:** Inserting `order_items` first or locking SKUs in caller-supplied order.
- **Why:** Inserting `order_items` first acquires a foreign-key `FOR KEY SHARE` lock that can deadlock when another transaction upgrades to `FOR UPDATE`. Opposite SKU ordering (`[A,B]` vs `[B,A]`) creates classic circular waits.

## ADR-011: In-Memory Token Bucket Rate Limiter on `POST /orders`
- **Choice:** Per-client token bucket in JVM memory (`app.rate-limit.orders-per-minute`).
- **Alternative:** Redis-backed sliding-window rate limiter.
- **Why:** Zero extra infrastructure and zero Redis commands consumed (important to stay under Upstash's 500k commands/month free tier). Trade-off: per-instance rather than globally coordinated.

## ADR-012: Attempt-Fenced Worker Commits & External Calls Outside Transactions
- **Choice:** Claim jobs via conditional `UPDATE` (`status = 'PENDING' AND next_run_at <= NOW()`), call the fake carrier outside any DB transaction with a timeout strictly shorter than `lease_until`, and guard result writes with `AND attempts = :claimedAttempt`.
- **Alternative:** Holding a DB transaction open while calling the carrier, or blind `UPDATE jobs SET status = 'SUCCEEDED' WHERE id = ?`.
- **Why:** Holding DB connections across slow network calls exhausts Hikari pools; attempt fencing prevents a slow zombie worker from overwriting results after lease recovery reassigned the job.

## ADR-013: Stitch Design System with Zero UI Component Library
- **Choice:** Designed the Operations Console (`DESIGN.md` + 4 desktop screens) in Stitch (`projects/6798504767863943196`) and implemented React 19 + Vite + TypeScript directly against those CSS tokens with zero external UI component library.
- **Alternative:** Heavy component kits (MUI, Ant Design) or generic AI gradients.
- **Why:** Keeps the bundle tiny, crisp, and readable — Stripe/Linear-style operational clarity with hairline borders, `Inter` + `JetBrains Mono` (`tabular-nums`), and exact semantic status tokens.

