# Interview Walkthrough Guide

Plain-language guide to every flow, invariant, and trade-off in the Event-Driven Order Fulfillment Engine.

---

## 1. Why a Modular Monolith + Plain SQL (`JdbcClient`)?
- **Single ACID database** lets us commit order creation, stock reservation, audit event log, and outbox rows atomically — zero distributed transactions (no 2PC/Saga needed for one database).
- **No JPA/Hibernate** because hidden flush ordering and L1 caching obscure *when* PostgreSQL takes row locks. With `JdbcClient`, every `SELECT ... FOR UPDATE`, `SET LOCAL lock_timeout`, and `ON CONFLICT DO NOTHING` is explicit.

## 2. Order Creation & Oversell Prevention
1. Request arrives at `POST /api/v1/orders` with `Idempotency-Key`.
2. We deduplicate and **sort SKUs ascending** and compute a canonical SHA-256 `request_hash`.
3. Inside one transaction:
   - `SET LOCAL lock_timeout = '2000ms'` → if contention stalls past 2s, PostgreSQL raises SQLState `55P03`, mapped to HTTP **`503`**.
   - Lock `inventory` rows with `SELECT ... FOR UPDATE ORDER BY sku ASC`.
   - **Why lock inventory *before* inserting `order_items`?** Because `order_items` has a foreign key to `inventory(sku)`. Inserting first grabs a `FOR KEY SHARE` lock; upgrading later to `FOR UPDATE` can deadlock across concurrent transactions.
   - Check **all** lines before changing **any** row.
   - If any line lacks stock: insert the order as `FAILED`, write the append-only event log, **commit** (do not throw inside the tx!), and return HTTP **`409 ProblemDetail`**.
   - If all lines pass: insert order (`STOCK_RESERVED`), insert `order_items`, increment `inventory.reserved`, insert `order_reservations` (`ACTIVE`), write event logs, return **`201`**.
4. **Idempotency race:** If two identical requests hit Postgres simultaneously, the unique constraint `(customer_id, idempotency_key)` lets one win; the loser catches `DuplicateKeyException`, re-reads the winner, verifies `request_hash`, and returns **`200`** (replay) or **`422`** (key reused with a different body).

## 3. State Machine & Append-Only Audit Log
- `OrderStatus` encodes the exact directed graph (`SHIPPED`, `FAILED`, `CANCELLED` are terminal).
- Every transition uses a compare-and-set update:
  `UPDATE orders SET status = :to WHERE id = :id AND status = :from`
- An event row is appended to `order_event_logs` in the **same transaction**.
- PostgreSQL triggers block `UPDATE`, `DELETE`, and `TRUNCATE` on `order_event_logs` so history cannot be tampered with.

## 4. Lock Ordering for Existing Orders (Cancel, Expiry, Payment, Fulfillment)
- Any operation mutating an existing order **always locks the `orders` row first**, then locks `inventory` rows in **sorted SKU order**.
- Consistent global lock order (`orders` → sorted `inventory`) eliminates circular waits and deadlocks.

## 5. Payment Webhooks & Late Success After Cancellation
- **HMAC-SHA256** is verified over `timestamp.rawBody` bytes *before* JSON parsing using constant-time `MessageDigest.isEqual`. Timestamps older/newer than 5 minutes are rejected (`401`).
- Inside one transaction:
  1. Look up order by `payment_ref` (`422` if unknown, rolled back).
  2. Lock `orders` row.
  3. `INSERT INTO payment_events ... ON CONFLICT (provider, event_id) DO NOTHING`.
     - If already present with **same** `payload_hash` → `200 DUPLICATE`.
     - If already present with **different** `payload_hash` → `409 Conflict`.
  4. Validate exact `amountPaise` and currency (`INR`). Mismatch throws `422` and **rolls back** the `payment_events` insert.
  5. Apply state change:
     - `payment.failed` → release stock, order `FAILED`.
     - `payment.succeeded` on `PAYMENT_PENDING` → order `PAID`, reservation `CONFIRMED`, insert `CREATE_SHIPPING_LABEL` & `SEND_NOTIFICATION` jobs + `outbox_events`.
     - `payment.succeeded` on `CANCELLED` (**racing expiry!**) → order stays `CANCELLED`, stock stays released, enqueue `REFUND_PAYMENT` job + outbox row.

## 6. Transactional Outbox, Redis Streams & At-Least-Once Worker
- **Business transactions never call Redis.** If Redis crashes during payment confirmation, Postgres still commits `PAID` + `jobs` + `outbox_events`.
- `OutboxRelay` reads due unpublished outbox rows with `FOR UPDATE SKIP LOCKED`, calls Redis `XADD`, and sets `published_at = NOW()`. If Redis is down, it rolls back and retries later.
- `JobWorker` reads via `XREADGROUP`, then **before calling any external system**:
  - Atomically claims the job in Postgres: `UPDATE jobs SET status = 'RUNNING', attempts = attempts + 1, lease_until = ... WHERE id = ? AND status = 'PENDING' AND next_run_at <= NOW()`.
  - Calls `XACK` on the Redis stream entry.
- **External call outside DB transaction:** `FakeCarrierClient` is called with a timeout strictly shorter than `lease_until`, passing `job.id` as its idempotency key.
- **Fencing against stale workers:** Result writes check `WHERE id = ? AND status = 'RUNNING' AND attempts = :claimedAttempt`. If a slow worker wakes up after its lease expired and another worker reclaimed the job, the stale result is discarded.
- **Retries & DLQ:** Backoff is `min(2s * 2^(attempts-1), 5m)` with ±20% jitter. After 5 failed attempts the job becomes `DEAD`. Operators retry via protected `POST /api/v1/jobs/{id}/retry`.
- **Recovery sweeper:** Reclaims `RUNNING` jobs whose `lease_until <= NOW()` and re-enqueues overdue `PENDING` jobs missing an unpublished outbox row.

## 7. Why Not Redis Key-Expiry Events for Reservation Timeouts?
Redis keyspace notifications are fire-and-forget — if the subscriber disconnects or restarts when a key expires, the event is lost forever and stock stays leaked. An authoritative PostgreSQL sweeper using `FOR UPDATE SKIP LOCKED` guarantees every expired reservation is eventually released, even across restarts and multiple app instances.

## 8. Key Trade-Offs
| Trade-off | Choice Made | Cost |
| :--- | :--- | :--- |
| `FOR UPDATE` vs conditional `UPDATE` | Default `FOR UPDATE` (switchable for k6 benchmark) | Serializes hot SKU rows under extreme contention, but simpler multi-line all-or-nothing checks before mutating any row. |
| Outbox polling vs Debezium CDC | Polling with `FOR UPDATE SKIP LOCKED` | Sub-second to 1s extra latency vs far simpler ops and zero Kafka/Connect footprint. |
| In-memory rate limiter vs Redis rate limiter | In-memory token bucket | Per-instance only, but zero Redis command overhead (critical on Upstash 500k/mo free tier). |
| Oracle Always Free vs Render+Neon+Upstash | Oracle primary, Render+Neon+Upstash fallback | Oracle requires manual VM provisioning; fallback sleeps after 15m idle (~50s cold start). |
