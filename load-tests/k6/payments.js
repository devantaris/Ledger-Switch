// k6 load test for POST /v1/payments.
//   k6 run -e BASE_URL=http://localhost:8080 -e RATE=200 -e DURATION=60s load-tests/k6/payments.js
// or with Docker:
//   docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 grafana/k6:0.57.0 run - < load-tests/k6/payments.js
import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const MERCHANT = '00000000-0000-0000-0000-000000000042';
const RATE = parseInt(__ENV.RATE || '100');
const DURATION = __ENV.DURATION || '60s';
// Share of requests that are client retries of an earlier request (same Idempotency-Key).
const RETRY_SHARE = parseFloat(__ENV.RETRY_SHARE || '0.1');

const statuses = new Counter('payment_status');

export const options = {
  scenarios: {
    payments: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: Math.max(50, RATE),
      maxVUs: Math.max(50, RATE) * 4,
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.01'],
    'http_req_duration{expected_response:true}': ['p(99)<2500'],
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

const recentKeys = [];

export default function () {
  let key;
  let amount;
  if (recentKeys.length > 0 && Math.random() < RETRY_SHARE) {
    [key, amount] = recentKeys[Math.floor(Math.random() * recentKeys.length)];
  } else {
    key = `k6-${__VU}-${__ITER}-${Date.now()}`;
    amount = 100 + Math.floor(Math.random() * 500000);
    recentKeys.push([key, amount]);
    if (recentKeys.length > 50) recentKeys.shift();
  }
  const res = http.post(`${BASE_URL}/v1/payments`, JSON.stringify({ amount, currency: 'INR' }), {
    headers: { 'Content-Type': 'application/json', 'X-Merchant-Id': MERCHANT, 'Idempotency-Key': key },
    tags: { name: 'POST /v1/payments' },
  });
  check(res, { 'accepted (201/202/409)': (r) => [201, 202, 409].includes(r.status) });
  if (res.status === 201 || res.status === 202) {
    statuses.add(1, { status: res.json('status') });
  }
}
