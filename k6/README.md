# k6 Load Test Guide

Compares `RESERVATION_STRATEGY=pessimistic` (`SELECT ... FOR UPDATE` in sorted SKU order)
against `RESERVATION_STRATEGY=conditional` (`UPDATE ... WHERE on_hand - reserved >= qty`).

## Prerequisites
- Running app + PostgreSQL 18 + Redis 8 (`compose.yml`)
- Raise rate limit for load testing: `ORDERS_RATE_LIMIT_PER_MINUTE=100000`
- Give the target SKU enough stock (e.g., 500 units) before each run and reset between runs so both strategies face identical conditions.

## Run with Docker (no local k6 install needed)
```bash
# 1) Pessimistic (FOR UPDATE)
RESERVATION_STRATEGY=pessimistic ORDERS_RATE_LIMIT_PER_MINUTE=100000 ./mvnw spring-boot:run
docker run --rm --network host -v "$PWD/k6:/k6" grafana/k6:latest run \
  -e BASE_URL=http://localhost:8080 -e SKU=SKU-KB-001 -e VUS=20 -e DURATION=30s \
  /k6/reservation-benchmark.js

# 2) Conditional UPDATE (reset stock first)
RESERVATION_STRATEGY=conditional ORDERS_RATE_LIMIT_PER_MINUTE=100000 ./mvnw spring-boot:run
docker run --rm --network host -v "$PWD/k6:/k6" grafana/k6:latest run \
  -e BASE_URL=http://localhost:8080 -e SKU=SKU-KB-001 -e VUS=20 -e DURATION=30s \
  /k6/reservation-benchmark.js
```

Record the real output (`http_reqs`, `p(95)`, `p(99)`, `201`, `409`, `503`, `unexpected_error`) into `README.md`.
