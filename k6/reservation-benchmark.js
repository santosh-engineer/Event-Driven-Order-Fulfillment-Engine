import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

// Compares reservation strategies under high contention on a single SKU.
// Run twice — once with RESERVATION_STRATEGY=pessimistic (FOR UPDATE),
// once with RESERVATION_STRATEGY=conditional (atomic WHERE on_hand - reserved >= qty).
//
// Example (using Docker):
//   docker run --rm -i --network host -v "$PWD/k6:/k6" grafana/k6:latest run \
//     -e BASE_URL=http://localhost:8080 -e SKU=SKU-KB-001 /k6/reservation-benchmark.js

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const SKU = __ENV.SKU || 'SKU-KB-001';

const createdCount = new Counter('orders_created_201');
const oosCount = new Counter('orders_out_of_stock_409');
const lockTimeoutCount = new Counter('orders_lock_timeout_503');
const rateLimitedCount = new Counter('orders_rate_limited_429');
const errorCount = new Counter('orders_unexpected_error');

export const options = {
  scenarios: {
    contention: {
      executor: 'constant-vus',
      vus: Number(__ENV.VUS || 20),
      duration: __ENV.DURATION || '30s',
    },
  },
  thresholds: {
    http_req_duration: ['p(95)<1500'],
  },
};

export default function () {
  const idemKey = `k6-${__VU}-${__ITER}-${Date.now()}`;
  const payload = JSON.stringify({
    customerId: `k6-cust-${__VU}`,
    items: [{ sku: SKU, quantity: 1 }],
  });

  const res = http.post(`${BASE_URL}/api/v1/orders`, payload, {
    headers: {
      'Content-Type': 'application/json',
      'Idempotency-Key': idemKey,
    },
  });

  if (res.status === 201) createdCount.add(1);
  else if (res.status === 409) oosCount.add(1);
  else if (res.status === 503) lockTimeoutCount.add(1);
  else if (res.status === 429) rateLimitedCount.add(1);
  else errorCount.add(1);

  check(res, {
    'valid fulfillment status': (r) => [201, 409, 503, 429].includes(r.status),
  });
}
